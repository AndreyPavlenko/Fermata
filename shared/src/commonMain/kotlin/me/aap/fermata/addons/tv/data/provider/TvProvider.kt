package me.aap.fermata.addons.tv.data.provider

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.ui.graphics.vector.ImageVector
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.download
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.aap.fermata.addons.tv.data.TvMediaProvider
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.setting
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.core.util.formatLocal
import me.aap.fermata.core.util.http
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaMenuHost
import me.aap.fermata.media.MediaMenuItem
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Segment
import me.aap.fermata.media.Span
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

enum class TvSort { Original, Name }

val TvSortBy = Setting("tv.sort", TvSort.Original, Codec.enum(), Level.Media)
val TvSortReverse = setting("tv.sort.reverse", false, Level.Media)

internal fun orderTvChildren(parent: Browsable, groups: List<TvGroup>, channels: List<TvChannel>): List<Media> =
	orderTvChildren(groups, channels, MediaPrefs[parent, TvSortBy], MediaPrefs[parent, TvSortReverse])

internal fun orderTvChildren(
	groups: List<TvGroup>,
	channels: List<TvChannel>,
	sort: TvSort,
	reverse: Boolean
): List<Media> {
	val g = groups.ordered(sort, reverse)
	val c = channels.ordered(sort, reverse)
	return when {
		c.isEmpty() -> g
		g.isEmpty() -> c
		else -> g + c
	}
}

private fun <T : Media> List<T>.ordered(sort: TvSort, reverse: Boolean): List<T> = when (sort) {
	TvSort.Original -> if (reverse) asReversed() else this
	TvSort.Name -> sortedWith { a, b -> compareNatural(a.name, b.name, true) }.let { if (reverse) it.asReversed() else it }
}

/** [uid] is the internal immutable id, used for cache file names. */
sealed interface TvSource : Browsable {
	val uid: String
	override val name: String
	val timeshift: Int
	override val parent: Browsable get() = TvMediaProvider
	override val listIcon get() = Icons.Rounded.SettingsInputAntenna

	override suspend fun children(): List<Media> =
		TvMediaProvider.catalog(this).let { orderTvChildren(this, it.groups, it.channels) }

	val catchup: CatchupConfig

	data class M3u(
		override val uid: String,
		override val name: String,
		val url: String,
		val epg: List<String>,
		override val timeshift: Int = 0,
		override val catchup: CatchupConfig = CatchupConfig()
	) : TvSource

	/** Only [CatchupConfig.enabled] and [CatchupConfig.days] (0 = provider) are used. */
	data class Xtream(
		override val uid: String,
		override val name: String,
		val server: String,
		val user: String,
		val pass: String,
		override val timeshift: Int = 0,
		override val catchup: CatchupConfig = CatchupConfig(days = 0)
	) : TvSource

	fun provider(): TvProvider = when (this) {
		is M3u -> M3uProvider(this)
		is Xtream -> XtreamProvider(this)
	}

	companion object {
		fun encode(sources: List<TvSource>) = JsonArray(
			sources.map {
				val c = it.catchup
				val m =
					mutableMapOf(
						"id" to it.uid,
						"name" to it.name,
						"timeshift" to it.timeshift.toString(),
						"catchup" to c.enabled.toString(),
						"catchupMode" to c.mode.name,
						"catchupOverride" to c.override.toString(),
						"catchupQuery" to c.query,
						"catchupDays" to c.days.toString(),
						"catchupCorrection" to c.correction.toString(),
						"catchupFinished" to c.finishedOnly.toString()
					)
				when (it) {
					is M3u -> {
						m += listOf("type" to "m3u", "url" to it.url, "epg" to it.epg.joinToString("\n"))
					}

					is Xtream -> {
						m += listOf("type" to "xtream", "server" to it.server, "user" to it.user)
						if (it.pass.isNotEmpty()) m["pass"] = it.pass
					}
				}
				JsonObject(m.mapValues { (_, v) -> JsonPrimitive(v) })
			}
		).toString()

		fun decode(s: String): List<TvSource> = runCatching {
			Json.parseToJsonElement(s).jsonArray.map { e ->
				val o = e.jsonObject

				fun f(k: String) = o[k]?.jsonPrimitive?.content ?: ""
				val shift = f("timeshift").toIntOrNull() ?: 0
				val xtream = f("type") == "xtream"
				val d = CatchupConfig(days = if (xtream) 0 else 5)
				val c =
					CatchupConfig(
						f("catchup") == "true",
						CatchupMode.entries.firstOrNull { it.name == f("catchupMode") } ?: d.mode,
						f("catchupOverride") == "true",
						f("catchupQuery"),
						f("catchupDays").toIntOrNull() ?: d.days,
						f("catchupCorrection").toFloatOrNull() ?: d.correction,
						f("catchupFinished") == "true"
					)
				if (xtream) {
					Xtream(f("id"), f("name"), f("server"), f("user"), f("pass"), shift, c)
				} else {
					M3u(f("id"), f("name"), f("url"), f("epg").split('\n').filter(String::isNotBlank), shift, c)
				}
			}.unique()
		}.getOrDefault(emptyList())
	}
}

/** The ids are built from the names, so a repeated name gets a numeric suffix. The first source keeps its name. */
internal fun List<TvSource>.unique(): List<TvSource> {
	val names = mapTo(HashSet()) { it.name }
	if (names.size == size) return this
	val seen = HashSet<String>()
	return map { s ->
		if (seen.add(s.name)) return@map s
		val name = generateSequence(2) { it + 1 }.map { "${s.name} ($it)" }.first(names::add)
		when (s) {
			is TvSource.M3u -> s.copy(name = name)
			is TvSource.Xtream -> s.copy(name = name)
		}
	}
}

/** [mode] applies to channels without their own mode, or to all if [override]. [correction] is in hours. */
data class CatchupConfig(
	val enabled: Boolean = false,
	val mode: CatchupMode = CatchupMode.Disabled,
	val override: Boolean = false,
	val query: String = "",
	val days: Int = 5,
	val correction: Float = 0f,
	val finishedOnly: Boolean = false
)

open class TvGroup(
	override val name: String,
	parent: Browsable,
	override val listIcon: ImageVector = Icons.Rounded.Tv,
	val icon: String? = null
) : Browsable {
	override var parent: Browsable = parent
		internal set
	val source: TvSource get() = (parent as? TvGroup)?.source ?: parent as TvSource
	val groups = ArrayList<TvGroup>()
	val channels = ArrayList<TvChannel>()

	override suspend fun children(): List<Media> = orderTvChildren(this, groups, channels)
}

/** Kept minimal, there could be thousands of channels in memory. [parent] is a [TvGroup] or a [TvSource]. */
abstract class TvChannel(override val name: String, parent: Browsable) :
	Archived,
	Browsable {
	override var parent: Browsable = parent
		internal set
	val source: TvSource get() = (parent as? TvGroup)?.source ?: parent as TvSource
	private val tv get() = TvMediaProvider.provider(source)
	private val shift get() = source.timeshift * 3_600_000L
	override val live: Boolean get() = true

	override suspend fun url() = tv.info(this).url

	override suspend fun children(): List<Media> = emptyList()

	override fun menu(host: MediaMenuHost) = super<Browsable>.menu(host).toMutableList().apply {
		add(1, MediaMenuItem(Res.string.download) { host.download(this@TvChannel) })
	}

	override suspend fun archiveWindow() = tv.catchup(this)?.let { it.days * 86_400_000L } ?: 0L

	override suspend fun program(time: Long) =
		tv.program(this, time - shift)?.let { Span(it.start + shift, it.stop + shift, it.title) }

	override suspend fun archive(start: Long): Segment {
		val c = checkNotNull(tv.catchup(this)) { "No archive: $name" }
		val now = Clock.System.now().toEpochMilliseconds()
		return c.url(start, program(start)?.end?.coerceAtMost(now) ?: now, now, ::formatLocal)
	}
}

/** [channels] are the channels without a group. */
class TvCatalog(val groups: List<TvGroup>, val channels: List<TvChannel>)

class TvInfo(val url: String, val icon: String?)

class TvProgram(val start: Long, val stop: Long, val title: String, val desc: String?)

/** Common interface of TV providers. All functions are main-safe. */
interface TvProvider : AutoCloseable {
	val source: TvSource

	suspend fun load(refresh: Boolean = false): TvCatalog

	suspend fun updateEpg(refresh: Boolean = false) {}

	suspend fun info(ch: TvChannel): TvInfo

	suspend fun epg(ch: TvChannel, limit: Int = 2): List<TvProgram>

	/** Cheap check, used per list row. */
	suspend fun hasEpg(ch: TvChannel): Boolean

	/** [filter] is a case-insensitive title substring, null means no filter. */
	suspend fun epgCount(ch: TvChannel, filter: String?): Int

	suspend fun epgPage(ch: TvChannel, offset: Int, limit: Int, filter: String?): List<TvProgram>

	/** Index of the last program started at or before [time] (in the EPG timeline), or 0. */
	suspend fun epgIndexAt(ch: TvChannel, time: Long, filter: String?): Int

	/** Null if the archive is unsupported or disabled. */
	suspend fun catchup(ch: TvChannel): Catchup? = null

	/** The program containing [epgTime]. */
	suspend fun program(ch: TvChannel, epgTime: Long): TvProgram? = epgPage(ch, epgIndexAt(ch, epgTime, null), 1, null)
		.firstOrNull()
		?.takeIf { epgTime >= it.start && epgTime < it.stop }

	override fun close() {}

	/** Waits until the resources released asynchronously by [close] are freed. */
	suspend fun awaitClosed() {}
}

internal val tvCacheDir: Path
	get() = (getPlatform().cacheDirPath / "tv").also { getPlatform().fileSystem.createDirectories(it) }

internal fun String.isUrl() = contains("://")

/** Downloads [url], or copies it if it's a local path, to [dst]. */
internal suspend fun fetch(url: String, dst: Path) = withContext(Dispatchers.IO) {
	val fs = getPlatform().fileSystem
	val tmp = "$dst.tmp".toPath()
	val remote = url.isUrl()
	for (attempt in 0..2) {
		try {
			fs.delete(tmp, mustExist = false)
			if (remote) {
				http
					.prepareGet(url) {
						timeout {
							requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
							socketTimeoutMillis = 60_000
						}
					}.execute { resp ->
						if (resp.status.value !in 200..299) {
							val message = "HTTP ${resp.status}: $url"
							if (resp.status.value in 400..499 && resp.status.value != 429) throw IllegalStateException(message)
							throw IOException(message)
						}
						val length = resp.headers[HttpHeaders.ContentLength]?.toLongOrNull()
						val ch = resp.bodyAsChannel()
						val buf = ByteArray(65536)
						var size = 0L
						fs.sink(tmp).buffer().use { out ->
							while (true) {
								val n = ch.readAvailable(buf)
								if (n < 0) break
								out.write(buf, 0, n)
								size += n
							}
						}
						if (length != null && size != length) throw IOException("Incomplete download: $size of $length bytes from $url")
					}
			} else {
				fs.copy(url.toPath(), tmp)
			}
			fs.atomicMove(tmp, dst)
			return@withContext
		} catch (e: Exception) {
			try {
				fs.delete(tmp, mustExist = false)
			} catch (cleanup: Exception) {
				e.addSuppressed(cleanup)
			}
			if (!remote || e is IllegalStateException || e is kotlinx.coroutines.CancellationException || attempt == 2) throw e
			delay((attempt + 1) * 1000L)
		}
	}
}
