package me.aap.fermata.addons.web.data

import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.http
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Segment
import me.aap.fermata.media.Span
import me.aap.fermata.media.decodeId

/**
 * All the media of an addon, by the flat ids [mediaId], so that their positions, the recent and the last played media resolve
 * after a restart: the queue of the last [play], kept in [prefs]; the [page] media of the screen page, played by [player]; and
 * the media of the background handlers of `media.provide` and `search.provide`, called by [call] (`ns`, `method`, `args`).
 * A `folder` is a [Browsable], an `archived` media an [Archived], any other one a [WebPlayable].
 *
 * The JS handlers (`Media` partial: any of its fields, `id` and `title` default to the item's):
 * - `children(parentId | null)`: `Media[]`; `item(id)`: `Media | null`, with the id of its folder as `parent`, if any, so that a
 *   media found by its id plays its siblings next; `search(query)`: `Media[]`. Each handler gets the options `{ signal }` last.
 * - `resolve(id)`: `{ url, headers?, subtitles?, skip? }` (a partial `Media`), called on play if the media has no `url`.
 * - `epg(id, timeMs)`: `{ window?, start?, end?, title? } | null`: `window` is the archive length in ms, 0 or absent = none;
 *   `start`, `end` (epoch ms) and `title` are the programme at `timeMs`, if any. The window is of `epg(id, now)`.
 * - `archive(id, startMs)`: `{ url, start, end }`: the archive stream starting at `start` (epoch ms) <= `startMs`, ending at `end`.
 */
class WebAddonMediaProvider(
	private val manifest: WebAddonManifest,
	private val prefs: PrefStore,
	private val player: WebPlayer,
	private val call: suspend (ns: String, method: String, args: JsonArray) -> JsonElement
) : MediaProvider {
	override val scheme = manifest.mediaScheme
	override val name = manifest.media?.title ?: manifest.name

	/** Whether the background has the media handlers: it finds the ids and resolves the media without url. */
	val resolves = manifest.media != null || manifest.search != null

	/** Null without `manifest.search`. */
	val search: SearchProvider? =
		manifest.search?.let { s ->
			object : SearchProvider {
				override val id = scheme
				override val title = s.title ?: manifest.name

				override fun search(text: String) = flow {
					list(
						call("search", "query", JsonArray(listOf(JsonPrimitive(text)))),
						this@WebAddonMediaProvider
					).forEach { emit(it) }
				}
			}
		}

	/** The queue of the last [play] of this run, else the kept one. Replaced, not mutated: read by the car browser threads. */
	private var played: Queue? = null
	private val kept by lazy {
		prefs.get(QUEUE) { runCatching { Json.decodeFromString<List<WebMedia>>(it) }.getOrNull() }?.let { Queue(it) }
	}
	private var page: PageMedia? = null

	/** The downloaded artworks by url, failures included. */
	private val covers = LinkedHashMap<String, ByteArray?>()
	private val coversLock = Mutex()
	private var coverBytes = 0L

	/** Replaces the queue by [items], kept unless over [MAX_QUEUE] chars, and returns the item at [index]. */
	fun play(items: List<WebMedia>, index: Int): Playable {
		require(items.size in 1..MAX_PLAYLIST) { "Invalid number of media: ${items.size}" }
		require(items.none { it.kind == "folder" }) { "A folder is not playable" }
		val q = Queue(items)
		val i = q.items.getOrNull(index) ?: error("Invalid index")
		played = q
		val text = Json.encodeToString(items).takeIf { it.length <= MAX_QUEUE }
		if (text == null) Log.w { "${manifest.id}: the queue of ${items.size} media is over $MAX_QUEUE chars, not kept" }
		prefs.set(QUEUE, text) { it }
		return i
	}

	/** The media [key] of the screen page, named [title] if new: the same one while the page reports it. */
	fun page(key: String, title: String): Playable =
		page?.takeIf { it.key == key } ?: PageMedia(key, title).also { page = it }

	override suspend fun children() = if (manifest.media != null) list(bg("children", null), this) else emptyList()

	override suspend fun get(id: String): Media? {
		if (!id.startsWith("$scheme://")) return null
		val q = played ?: kept
		if (id == q?.id) return q
		return q?.items?.firstOrNull { it.id == id } ?: page?.takeIf { it.id == id }
			?: if (resolves) find(decodeId(id.substringAfter("://")), 0) else null
	}

	override suspend fun meta(m: Media) = when (m) {
		is Item -> {
			m.media.let { i ->
				MediaMeta(
					i.title,
					i.subtitle,
					null,
					i.durationMs,
					i.artwork?.let { cover(it) },
					i.kind != "audio",
					i.subtitle,
					coverUrl = i.artwork
				)
			}
		}

		is PageMedia -> {
			player.page.takeIf { it.key == m.key }.let { p ->
				val duration = if (p == null) 0L else player.state.value.durationMs
				MediaMeta(
					p?.title?.ifEmpty {
						null
					} ?: m.name,
					p?.artist,
					null,
					duration,
					null,
					true,
					p?.artist,
					coverUrl = p?.artworkUrl
				)
			}
		}

		else -> {
			null
		}
	}

	/** The background media [id], with its ancestors by their `parent`, [MAX_DEPTH] at most. */
	private suspend fun find(id: String, depth: Int): Media? {
		val r = bg("item", id).takeUnless { it is JsonNull } ?: return null
		val parent =
			(r as? JsonObject)
				?.str(
					"parent"
				)?.takeIf { depth < MAX_DEPTH }
				?.let { find(it, depth + 1) as? Browsable }
		return item(webMedia(r), parent ?: this)
	}

	/** A null [id] is passed as `null`: the handler options always follow the declared arguments. */
	private suspend fun bg(method: String, id: String?, time: Long? = null) =
		call("media", method, JsonArray(listOfNotNull(JsonPrimitive(id), time?.let(::JsonPrimitive))))

	/** The valid media of [r], the invalid ones skipped. */
	private fun list(r: JsonElement, parent: Browsable) =
		(r as? JsonArray).orEmpty().mapNotNull { e -> runCatching { item(webMedia(e), parent) }.getOrNull() }

	private fun item(m: WebMedia, parent: Browsable): Media = when {
		m.kind == "folder" -> Folder(m, parent)
		m.archived -> ArchivedItem(m, parent)
		else -> Item(m, parent)
	}

	/** The artwork of [url], null above [MAX_COVER]; downloaded once, failures included, capped by [MAX_COVERS] and [MAX_COVER_BYTES]. */
	private suspend fun cover(url: String): ByteArray? {
		coversLock.withLock { if (url in covers) return covers[url] }
		val b =
			runCatching {
				http.prepareGet(url).execute { r ->
					if (r.status.isSuccess()) {
						r
							.bodyAsChannel()
							.readBuffer(MAX_COVER + 1)
							.takeIf {
								it.size <= MAX_COVER
							}?.readByteArray()
					} else {
						null
					}
				}
			}.onFailure { if (it is CancellationException) throw it }
				.getOrNull()
		coversLock.withLock {
			if (url in covers) return covers[url]
			val size = b?.size?.toLong() ?: 0L
			while (covers.isNotEmpty() && (covers.size >= MAX_COVERS || coverBytes + size > MAX_COVER_BYTES)) {
				coverBytes -= covers.remove(covers.keys.first())?.size ?: 0
			}
			covers[url] = b
			coverBytes += size
		}
		return b
	}

	private inner class Folder(val media: WebMedia, override val parent: Browsable) : Browsable {
		override val name get() = media.title
		override val id = manifest.mediaId(media.id)

		override suspend fun children() = list(bg("children", media.id), this)
	}

	/** The items of a `player.play`, the siblings of each other. */
	private inner class Queue(items: List<WebMedia>) : Browsable {
		override val name get() = this@WebAddonMediaProvider.name
		override val parent: Browsable get() = this@WebAddonMediaProvider

		// Not a media id: those encode '/'.
		override val id = "$scheme:///queue"
		val items = items.map { Item(it, this) }

		override suspend fun children(): List<Media> = items
	}

	/** The parent of the page media: the page has its own next, no media of the background is its sibling. */
	private val pageParent =
		object : Browsable {
			override val name get() = this@WebAddonMediaProvider.name
			override val parent: Browsable get() = this@WebAddonMediaProvider

			// Not a media id: those encode '/'.
			override val id = "$scheme:///page"

			override suspend fun children() = emptyList<Media>()
		}

	/** The media of the screen page, played by the page through [player]. */
	private inner class PageMedia(val key: String, override val name: String) : Playable {
		override val parent: Browsable get() = pageParent
		override val id = manifest.mediaId(key)
		override val player get() = this@WebAddonMediaProvider.player
		override val ownUi get() = true

		override suspend fun url() = id
	}

	private open inner class Item(override val media: WebMedia, override val parent: Browsable) : WebPlayable {
		override val name get() = media.title
		override val id = manifest.mediaId(media.id)
		override val live get() = media.live
		private val lock = Mutex()
		private var resolved: Pair<WebMedia, TimeMark>? = null

		/** [media] if it has a url, else its `resolve`, reused for [RESOLVE_TTL] so that one play resolves once. */
		private suspend fun resolve(): WebMedia = if (media.url != null) {
			media
		} else {
			lock.withLock {
				resolved?.takeIf { it.second.elapsedNow() < RESOLVE_TTL }?.first
					?: (bg("resolve", media.id) as? JsonObject ?: error("No media of ${media.id}"))
						.let { r ->
							webMedia(JsonObject(mapOf("id" to JsonPrimitive(media.id), "title" to JsonPrimitive(media.title)) + r))
						}.also { requireNotNull(it.url) { "No url of ${media.id}" } }
						.also { resolved = it to TimeSource.Monotonic.markNow() }
			}
		}

		override suspend fun url() = resolve().url!!

		override suspend fun headers() = resolve().headers

		override suspend fun subtitles() = resolve().subtitleFiles

		override suspend fun skips(): List<LongRange> {
			if (live || media.archived) return emptyList()
			val m = resolve()
			if (m.live || m.archived) return emptyList()
			return m.skip.map { it.startMs..it.endMs }.sortedBy { it.first }
		}
	}

	private inner class ArchivedItem(media: WebMedia, parent: Browsable) :
		Item(media, parent),
		Archived {
		private val epgLock = Mutex()

		/** The minute and the result of the last `epg`. */
		private var lastEpg: Pair<Long, JsonObject?>? = null

		/** Reused within its minute while it covers [time]: the timeline asks for the window and the programme together. */
		private suspend fun epg(time: Long): JsonObject? = epgLock.withLock {
			val min = time / MINUTE
			lastEpg?.let { (m, e) ->
				val start = e?.long("start")
				val end = e?.long("end")
				if (m == min && (start == null || end == null || time in start until end)) return e
			}
			(bg("epg", media.id, time) as? JsonObject).also { lastEpg = min to it }
		}

		override suspend fun archiveWindow() =
			epg(Clock.System.now().toEpochMilliseconds())?.long("window")?.coerceAtLeast(0) ?: 0

		override suspend fun program(time: Long): Span? {
			val p = epg(time) ?: return null
			val start = p.long("start") ?: return null
			val end = p.long("end") ?: return null
			if (time !in start until end) return null
			return Span(start, end, p.str("title")?.take(MAX_TITLE).orEmpty())
		}

		override suspend fun archive(start: Long): Segment {
			val s = bg("archive", media.id, start) as? JsonObject ?: error("No archive of ${media.id}")
			val url =
				s.str("url")?.takeIf(::isMediaUrl) ?: throw IllegalArgumentException("Unsupported archive url: ${s.str("url")}")
			return Segment(url, s.long("start") ?: start, s.long("end") ?: error("No archive end of ${media.id}"))
		}
	}
}

private fun JsonObject.str(k: String) = (get(k) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

// JS numbers: a fractional ms value is truncated.
private fun JsonObject.long(k: String) = (get(k) as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.toLong()

private val RESOLVE_TTL = 1.minutes
private const val MINUTE = 60_000L
private const val QUEUE = "queue"

// The whole addon prefs file is written on each change.
private const val MAX_QUEUE = 256 * 1024
private const val MAX_PLAYLIST = 1000
private const val MAX_DEPTH = 8
private const val MAX_COVER = 2L * 1024 * 1024
private const val MAX_COVER_BYTES = 8L * 1024 * 1024
private const val MAX_COVERS = 64
