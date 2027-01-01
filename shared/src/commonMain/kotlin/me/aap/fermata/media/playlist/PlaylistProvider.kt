package me.aap.fermata.media.playlist

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.media_count
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.decodeId
import me.aap.fermata.media.idSegments
import me.aap.fermata.media.mediaKind
import okio.Path
import org.jetbrains.compose.resources.getPluralString

class Playlist(override val name: String) : Browsable {
	override val parent: Browsable get() = PlaylistProvider
	override val listIcon get() = Icons.AutoMirrored.Rounded.PlaylistPlay
	internal var items: List<PlaylistItem>? = null

	override suspend fun children(): List<Media> = PlaylistProvider.items(this)
}

/** [name] is the id of the referenced media, or its [location] if the entry has no id. */
class PlaylistItem(
	override val name: String,
	override val title: String,
	val location: String,
	override val live: Boolean,
	override val parent: Playlist
) : Archived {
	private var target: Playable? = null

	/** The referenced media; null if not resolvable now. */
	suspend fun target(): Playable? = target ?: (MediaLib.get(name) as? Playable)?.also { target = it }

	override suspend fun url() = target()?.url() ?: location

	override suspend fun archiveWindow() = (target() as? Archived)?.archiveWindow() ?: 0L

	override suspend fun program(time: Long) = (target() as? Archived)?.program(time)

	override suspend fun archive(start: Long) = (target() as Archived).archive(start)
}

/**
 * `playlist://<Name>/<Ref>`, Ref is the id of the referenced media. Each playlist is `<config>/playlists/<Name>.m3u`,
 * the Ref of an entry is stored in the [REF] line preceding its URL.
 */
object PlaylistProvider : MediaProvider {
	override val scheme = "playlist"
	override val name = "Playlists"
	private val scope = MainScope()
	private val lock = Mutex()
	private val fs get() = getPlatform().fileSystem
	private val dir get() = getPlatform().configDirPath / "playlists"
	private var cache: List<Playlist>? = null

	override suspend fun children(): List<Media> = playlists()

	override suspend fun get(id: String): Media? {
		val segs = idSegments(id)
		val p = playlists().firstOrNull { it.name == segs.firstOrNull() } ?: return null
		return if (segs.size == 1) p else items(p).firstOrNull { it.name == segs[1] }
	}

	override suspend fun meta(m: Media): MediaMeta? = when (m) {
		is Playlist -> {
			val n = items(m).size
			MediaMeta(m.name, null, null, 0L, null, false, getPluralString(Res.plurals.media_count, n, n))
		}

		is PlaylistItem -> {
			m.target()?.let { MediaLib.meta(it) }
				?: MediaMeta(m.title, null, null, 0L, null, !m.live && mediaKind(m.location) == MediaKind.Video, m.location)
		}

		else -> {
			null
		}
	}

	/** Throws if the file is not readable, so that it's never overwritten with a partial list. */
	suspend fun items(p: Playlist): List<PlaylistItem> = p.items ?: withContext(Dispatchers.IO) {
		val f = file(p.name)
		if (fs.exists(f)) parse(p, fs.read(f) { readUtf8() }) else emptyList()
	}.also { p.items = it }

	/** Appends the playables of [media], folders recursively, skipping the already added ones. Creates the playlist if missing. */
	fun add(name: String, media: List<Media>) = edit {
		val p =
			playlists().firstOrNull { it.name == name } ?: Playlist(name).also {
				it.items = emptyList()
				cache = (playlists() + it).sortedWith { a, b -> compareNatural(a.name.lowercase(), b.name.lowercase()) }
			}
		val list = items(p).toMutableList()
		val refs = list.mapTo(HashSet()) { it.name }

		suspend fun collect(m: Media) {
			when (m) {
				is PlaylistItem -> {
					if (refs.add(m.name)) list += PlaylistItem(m.name, m.title, m.location, m.live, p)
				}

				is Playable -> {
					if (refs.add(m.id)) {
						list +=
							PlaylistItem(m.id, m.name, runCatching { m.url() }.getOrDefault(m.id), m.live, p)
					}
				}

				is Browsable -> {
					runCatching { m.children() }.getOrNull()?.forEach { collect(it) }
				}
			}
		}
		media.forEach { collect(it) }
		save(p, list)
	}

	/** Removes a [Playlist] or a [PlaylistItem]. */
	fun remove(m: Media) = edit {
		when (m) {
			is Playlist -> {
				withContext(Dispatchers.IO) { fs.delete(file(m.name)) }
				cache = playlists() - m
				MediaLib.remove(m.id)
				MediaLib.changed()
			}

			is PlaylistItem -> {
				save(m.parent, items(m.parent).filter { it.name != m.name })
				MediaLib.remove(m.id)
			}
		}
	}

	/** Moves [from] to the position of [to]. */
	fun move(from: PlaylistItem, to: PlaylistItem) = edit {
		val list = items(from.parent).toMutableList()
		val i = list.indexOfFirst { it.name == from.name }
		val j = list.indexOfFirst { it.name == to.name }
		if (i >= 0 && j >= 0 && i != j) {
			list.add(j, list.removeAt(i))
			save(from.parent, list)
		}
	}

	private suspend fun playlists(): List<Playlist> = cache ?: withContext(Dispatchers.IO) {
		fs
			.listOrNull(dir)
			.orEmpty()
			.filter { it.name.endsWith(EXT) }
			.map { Playlist(decodeId(it.name.removeSuffix(EXT))) }
	}.sortedWith { a, b -> compareNatural(a.name.lowercase(), b.name.lowercase()) }.also { cache = it }

	/** Mutations are serialized, a failed one is logged and leaves the playlist unchanged. */
	private fun edit(block: suspend () -> Unit) = scope.launch {
		lock.withLock { runCatching { block() }.onFailure { Log.e(it) { "Playlist update failed" } } }
	}

	/** Writes to a temporary file first, the playlist is not lost if the write fails. */
	private suspend fun save(p: Playlist, items: List<PlaylistItem>) {
		val f = file(p.name)
		withContext(Dispatchers.IO) {
			fs.createDirectories(dir)
			val tmp = f.parent!! / (f.name + ".tmp")
			fs.write(tmp) { writeUtf8(format(items)) }
			fs.atomicMove(tmp, f)
		}
		p.items = items
		MediaLib.changed()
	}

	private fun file(name: String): Path = dir / (fileName(name) + EXT)

	private const val EXT = ".m3u"
	internal const val REF = "#EXTFERMATA:"
}

/** Escapes the characters not allowed in file names, reversible with [decodeId]. */
internal fun fileName(name: String) = buildString {
	name.forEach { c ->
		if (c < ' ' ||
			c in "%/\\:*?\"<>|"
		) {
			append('%').append(
				c.code
					.toString(16)
					.uppercase()
					.padStart(2, '0')
			)
		} else {
			append(c)
		}
	}
}

internal fun format(items: List<PlaylistItem>) = buildString {
	append("#EXTM3U\n")
	items.forEach {
		append("#EXTINF:")
			.append(if (it.live) -1 else 0)
			.append(',')
			.append(it.title.replace('\n', ' '))
			.append('\n')
		append(PlaylistProvider.REF)
			.append(it.name)
			.append('\n')
			.append(it.location)
			.append('\n')
	}
}

/** Entries without [PlaylistProvider.REF] are referenced by their URL. Duplicates are dropped. */
internal fun parse(p: Playlist, text: String): List<PlaylistItem> {
	val items = LinkedHashMap<String, PlaylistItem>()
	var title: String? = null
	var ref: String? = null
	var live = false
	text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { l ->
		when {
			l.startsWith("#EXTINF:") -> {
				val v = l.removePrefix("#EXTINF:")
				live = (v.substringBefore(',').substringBefore(' ').toLongOrNull() ?: 0L) < 0L
				title = v.substringAfter(',', "").trim().ifEmpty { null }
			}

			l.startsWith(PlaylistProvider.REF) -> {
				ref = l.removePrefix(PlaylistProvider.REF).ifEmpty { null }
			}

			l.startsWith('#') -> {}

			else -> {
				val r = ref ?: l
				val _ = items.getOrPut(r) { PlaylistItem(r, title ?: l.trimEnd('/').substringAfterLast('/'), l, live, p) }
				title = null
				ref = null
				live = false
			}
		}
	}
	return items.values.toList()
}
