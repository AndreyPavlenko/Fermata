package me.aap.fermata.addons.tv.data.provider

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VideoLibrary
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.aap.fermata.core.util.http
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media

private class XtreamChannel(
	name: String,
	parent: Browsable,
	val streamId: String,
	val icon: String?,
	val epgId: String?,
	val archiveDays: Int
) : TvChannel(name, parent)

private class XtreamVod(
	name: String,
	parent: Browsable,
	val streamId: String,
	val ext: String,
	val icon: String?,
	val isSeries: Boolean = false
) : TvChannel(name, parent) {
	override val live: Boolean get() = false
}

private class XtreamSeries(
	name: String,
	parent: Browsable,
	val seriesId: String,
	icon: String?,
	private val xtream: XtreamProvider
) : TvGroup(name, parent, Icons.Rounded.VideoLibrary, icon) {
	private var loaded: List<Media>? = null

	override suspend fun children(): List<Media> = loaded ?: xtream.episodes(this, seriesId).also { loaded = it }
}

private class ShortEpg(val time: Long, val programs: List<TvProgram>)

class XtreamProvider(override val source: TvSource.Xtream) : TvProvider {
	private val base = source.server.trimEnd('/').let { if (it.isUrl()) it else "http://$it" }
	private val epgMutex = Mutex()
	private val epgCache = LinkedHashMap<String, ShortEpg>()

	override suspend fun load(refresh: Boolean): TvCatalog = withContext(Dispatchers.IO) {
		val liveRoot = TvGroup("Live TV", source, Icons.Rounded.Tv)
		val liveGroups =
			apiArray("get_live_categories").associate { c ->
				val o = c.jsonObject
				o.str("category_id") to TvGroup(o.str("category_name") ?: "", liveRoot, Icons.Rounded.Tv)
			}
		apiArray("get_live_streams").forEach { s ->
			val o = s.jsonObject
			val id = o.str("stream_id") ?: return@forEach
			val g = liveGroups[o.str("category_id")]
			(g?.channels ?: liveRoot.channels) +=
				XtreamChannel(
					o.str("name") ?: id,
					g ?: liveRoot,
					id,
					o.str("stream_icon")?.ifBlank { null },
					o.str("epg_channel_id")?.ifBlank { null },
					if (o.str("tv_archive") == "1") o.str("tv_archive_duration")?.toIntOrNull() ?: 0 else 0
				)
		}
		liveRoot.groups += liveGroups.values.filter { it.channels.isNotEmpty() }

		val moviesRoot =
			runCatching {
				val root = TvGroup("Movies", source, Icons.Rounded.Movie)
				val groups =
					apiArray("get_vod_categories").associate { c ->
						val o = c.jsonObject
						o.str("category_id") to TvGroup(o.str("category_name") ?: "", root, Icons.Rounded.Movie)
					}
				apiArray("get_vod_streams").forEach { s ->
					val o = s.jsonObject
					val id = o.str("stream_id") ?: return@forEach
					val g = groups[o.str("category_id")]
					val ext = o.str("container_extension")?.trimStart('.')?.ifBlank { null } ?: "mp4"
					(g?.channels ?: root.channels) +=
						XtreamVod(
							o.str("name") ?: id,
							g ?: root,
							id,
							ext,
							o.str("stream_icon")?.ifBlank { null }
						)
				}
				root.groups += groups.values.filter { it.channels.isNotEmpty() }
				root.takeIf { it.groups.isNotEmpty() || it.channels.isNotEmpty() }
			}.onFailure { if (it is CancellationException) throw it }
				.getOrNull()

		val seriesRoot =
			runCatching {
				val root = TvGroup("Series", source, Icons.Rounded.VideoLibrary)
				val groups =
					apiArray("get_series_categories").associate { c ->
						val o = c.jsonObject
						o.str("category_id") to TvGroup(o.str("category_name") ?: "", root, Icons.Rounded.VideoLibrary)
					}
				apiArray("get_series").forEach { s ->
					val o = s.jsonObject
					val id = o.str("series_id") ?: return@forEach
					val g = groups[o.str("category_id")]
					(g?.groups ?: root.groups) +=
						XtreamSeries(
							o.str("name") ?: id,
							g ?: root,
							id,
							o.str("cover")?.ifBlank { null },
							this@XtreamProvider
						)
				}
				val populated = groups.values.filter { it.groups.isNotEmpty() }
				if (populated.isNotEmpty()) root.groups.addAll(0, populated)
				root.takeIf { it.groups.isNotEmpty() }
			}.onFailure { if (it is CancellationException) throw it }
				.getOrNull()

		if (moviesRoot == null && seriesRoot == null) {
			liveRoot.groups.forEach { it.parent = source }
			liveRoot.channels.forEach { it.parent = source }
			TvCatalog(liveRoot.groups, liveRoot.channels)
		} else {
			val sections =
				listOfNotNull(
					liveRoot.takeIf { it.groups.isNotEmpty() || it.channels.isNotEmpty() },
					moviesRoot,
					seriesRoot
				)
			TvCatalog(sections, emptyList())
		}
	}

	internal suspend fun episodes(series: TvGroup, seriesId: String): List<Media> = withContext(Dispatchers.IO) {
		val root = api("get_series_info", "series_id" to seriesId) as? JsonObject ?: return@withContext emptyList()
		val entries =
			when (val eps = root["episodes"]) {
				is JsonObject -> {
					eps.entries.mapNotNull { (k, v) ->
						(v as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { k to it }
					}
				}

				is JsonArray -> {
					eps.mapIndexedNotNull { i, v ->
						(v as? JsonArray)?.takeIf { it.isNotEmpty() }?.let {
							"${i + 1}" to
								it
						}
					}
				}

				else -> {
					emptyList()
				}
			}.sortedWith(compareBy({ it.first.toIntOrNull() ?: Int.MAX_VALUE }, { it.first }))
		if (entries.isEmpty()) return@withContext emptyList()

		fun parse(arr: JsonArray, parent: Browsable): List<XtreamVod> = arr.mapNotNull { e ->
			val o = e as? JsonObject ?: return@mapNotNull null
			val id = o.str("id") ?: return@mapNotNull null
			val title = o.str("title")?.ifBlank { null } ?: "Episode ${o.str("episode_num") ?: id}"
			val ext = o.str("container_extension")?.trimStart('.')?.ifBlank { null } ?: "mp4"
			val icon = (o["info"] as? JsonObject)?.str("movie_image")?.ifBlank { null } ?: series.icon
			XtreamVod(title, parent, id, ext, icon, isSeries = true)
		}

		if (entries.size == 1) {
			parse(entries[0].second, series)
		} else {
			entries.map { (k, arr) ->
				TvGroup("Season $k", series, Icons.Rounded.VideoLibrary, series.icon).apply {
					channels += parse(arr, this)
				}
			}
		}
	}

	override suspend fun info(ch: TvChannel) = when (ch) {
		is XtreamChannel -> TvInfo(liveUrl(ch), ch.icon)
		is XtreamVod -> TvInfo(vodUrl(ch), ch.icon)
		else -> error("Unexpected channel: ${ch.name}")
	}

	override suspend fun catchup(ch: TvChannel): Catchup? {
		if (ch !is XtreamChannel) return null
		val c = source.catchup
		val days = ch.archiveDays
		if (!c.enabled || days <= 0) return null
		return catchupTemplate(CatchupMode.Xtream, liveUrl(ch), null, "")?.let { t ->
			Catchup(
				t,
				c.days.takeIf { it > 0 } ?: days,
				0
			)
		}
	}

	private fun liveUrl(ch: XtreamChannel) =
		"$base/live/${source.user.encodeURLPathPart()}/${source.pass.encodeURLPathPart()}/${ch.streamId}.ts"

	private fun vodUrl(ch: XtreamVod) =
		"$base/${if (ch.isSeries) "series" else "movie"}/${source.user.encodeURLPathPart()}/${source.pass.encodeURLPathPart()}/${ch.streamId}.${ch.ext.encodeURLPathPart()}"

	private fun archived(ch: XtreamChannel) = source.catchup.enabled && ch.archiveDays > 0

	override suspend fun epg(ch: TvChannel, limit: Int): List<TvProgram> {
		val x = ch as? XtreamChannel ?: return emptyList()
		val now = Clock.System.now().toEpochMilliseconds() - source.timeshift * 3_600_000L
		return shortEpgCached(x).filter { it.stop > now }.take(limit)
	}

	override suspend fun hasEpg(ch: TvChannel) = (ch as? XtreamChannel)?.epgId != null

	// shortcut: the API returns a short bounded listing, so the EPG page is paged in memory. Cached for [EPG_TTL] per channel.
	private suspend fun shortEpgCached(ch: XtreamChannel): List<TvProgram> {
		val now = Clock.System.now().toEpochMilliseconds()
		epgMutex.withLock {
			epgCache.remove(ch.streamId)?.takeIf { now - it.time < EPG_TTL }?.also { epgCache[ch.streamId] = it }
		}?.let { return it.programs }
		return shortEpg(ch, EPG_LIMIT).also { programs ->
			epgMutex.withLock {
				epgCache[ch.streamId] = ShortEpg(now, programs)
				if (epgCache.size > EPG_CACHE_SIZE) epgCache.remove(epgCache.keys.first())
			}
		}
	}

	override suspend fun epgCount(ch: TvChannel, filter: String?) =
		(ch as? XtreamChannel)?.let { epgFiltered(it, filter).size } ?: 0

	override suspend fun epgPage(ch: TvChannel, offset: Int, limit: Int, filter: String?) =
		(ch as? XtreamChannel)?.let { epgFiltered(it, filter).drop(offset).take(limit) } ?: emptyList()

	override suspend fun epgIndexAt(ch: TvChannel, time: Long, filter: String?) =
		(ch as? XtreamChannel)?.let { (epgFiltered(it, filter).count { p -> p.start <= time } - 1).coerceAtLeast(0) } ?: 0

	private suspend fun epgFiltered(ch: XtreamChannel, filter: String?) =
		shortEpgCached(ch).filter { filter == null || it.title.contains(filter, true) }

	private suspend fun shortEpg(ch: XtreamChannel, limit: Int): List<TvProgram> = withContext(Dispatchers.IO) {
		val list =
			(
				if (archived(ch)) {
					api("get_simple_data_table", "stream_id" to ch.streamId)
				} else {
					api("get_short_epg", "stream_id" to ch.streamId, "limit" to limit.toString())
				}
				).jsonObject["epg_listings"]
				?.jsonArray ?: return@withContext emptyList()
		list
			.mapNotNull { e ->
				val o = e.jsonObject
				TvProgram(
					(o.str("start_timestamp")?.toLongOrNull() ?: return@mapNotNull null) * 1000,
					(o.str("stop_timestamp")?.toLongOrNull() ?: return@mapNotNull null) * 1000,
					o.b64("title") ?: "",
					o.b64("description")
				)
			}.sortedBy { it.start }
	}

	private suspend fun apiArray(action: String): List<JsonElement> = (api(action) as? JsonArray).orEmpty()

	private suspend fun api(action: String, vararg params: Pair<String, String>): JsonElement {
		val r =
			http.get("$base/player_api.php") {
				timeout {
					requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
					socketTimeoutMillis = 60_000
				}
				parameter("username", source.user)
				parameter("password", source.pass)
				parameter("action", action)
				params.forEach { (k, v) -> parameter(k, v) }
			}
		check(r.status.isSuccess()) { "Xtream $action failed: ${r.status}" }
		return Json.parseToJsonElement(r.bodyAsText()).also { j ->
			// Invalid credentials are reported as user info instead of the requested data.
			val auth = ((j as? JsonObject)?.get("user_info") as? JsonObject)?.str("auth")
			check(auth != "0") { "Xtream authentication failed" }
		}
	}

	private fun JsonObject.str(k: String) = get(k)?.jsonPrimitive?.contentOrNull

	private companion object {
		const val EPG_LIMIT = 100
		const val EPG_TTL = 60_000L
		const val EPG_CACHE_SIZE = 64
	}

	private fun JsonObject.b64(k: String) = str(k)
		?.let {
			runCatching { Base64.decode(it).decodeToString() }.getOrDefault(it)
		}?.ifBlank { null }
}
