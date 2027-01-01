package me.aap.fermata.addons.tv.data

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.media_count
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.isSuccess
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.addons.tv.data.provider.TvCatalog
import me.aap.fermata.addons.tv.data.provider.TvChannel
import me.aap.fermata.addons.tv.data.provider.TvGroup
import me.aap.fermata.addons.tv.data.provider.TvProvider
import me.aap.fermata.addons.tv.data.provider.TvSource
import me.aap.fermata.addons.tv.data.provider.tvCacheDir
import me.aap.fermata.addons.tv.data.provider.unique
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.secrets.adopt
import me.aap.fermata.core.secrets.secrets
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.service.MediaProgram
import me.aap.fermata.core.util.formatDateTime
import me.aap.fermata.core.util.http
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.idSegments
import org.jetbrains.compose.resources.getPluralString

/** `tv://<Source>/<Group>/<Channel>`; ungrouped channels: `tv://<Source>/<Channel>`. */
object TvMediaProvider : MediaProvider {
	override val scheme = "tv"
	override val name = "TV"
	private val scope = MainScope()
	private var saved by MediaLib.prefs({ emptyList<TvSource>() }, TvSource::decode, TvSource::encode)

	/** The plaintext passwords of an older version could not be moved to [secrets], so they are kept in the prefs. */
	private var legacy = false
	private val _sources =
		MutableStateFlow(
			saved.let { l ->
				var migrate = false
				l
					.map {
						if (it !is TvSource.Xtream) return@map it
						val k = passId(it.uid)
						if (it.pass.isNotEmpty()) migrate = true
						if (!secrets.adopt(k, it.pass)) legacy = true
						it.copy(pass = secrets[k] ?: "")
					}.also { if (migrate && !legacy) saved = it.strip() }
			}
		)
	val sources: StateFlow<List<TvSource>> = _sources.asStateFlow()
	private val _epgLoads = MutableStateFlow(0)

	/** Incremented when a catalog EPG finishes (re)loading, the catalog itself is loaded before it. */
	val epgLoads: StateFlow<Int> = _epgLoads.asStateFlow()
	private val providers = HashMap<String, TvProvider>()
	private val loads = HashMap<String, Deferred<TvCatalog>>()
	private val changed = HashSet<String>()
	private val epgRefreshAt = HashMap<String, Long>()
	private val icons = LinkedHashMap<String, ByteArray?>()

	/** The id of the first of the last added sources, until the source list shows it. */
	var added: String? = null

	fun source(uid: String?) = _sources.value.firstOrNull { it.uid == uid }

	/** [src] may be stale (captured by an old channel), the provider is always created for the current source. */
	fun provider(src: TvSource) = providers.getOrPut(src.uid) { (source(src.uid) ?: src).provider() }

	override suspend fun children(): List<Media> = _sources.value

	suspend fun catalog(src: TvSource, refresh: Boolean = false): TvCatalog {
		val reload = changed.remove(src.uid) || refresh
		if (reload) loads.remove(src.uid)
		val d =
			loads.getOrPut(src.uid) {
				scope.async {
					val p = provider(src)
					p.load(reload).also {
						epgRefreshAt[src.uid] = Clock.System.now().toEpochMilliseconds()
						MediaLib.changed()
						MediaLib.cleanup(scope, src.id + "/")
						scope.launch {
							val _ = runCatching { p.updateEpg(reload) }
							MediaLib.changed()
							_epgLoads.update { it + 1 }
						}
					}
				}
			}
		return try {
			d.await()
		} catch (e: Exception) {
			if (d.isCompleted && loads[src.uid] === d) loads.remove(src.uid)
			throw e
		}
	}

	fun reload(src: TvSource) = scope.launch {
		val _ = runCatching { catalog(src, true) }
		MediaLib.changed()
	}

	override suspend fun get(id: String): Media? {
		val segs = idSegments(id)
		var cur: Media = _sources.value.firstOrNull { it.name == segs.firstOrNull() } ?: return null
		for (i in 1 until segs.size) {
			val seg = segs[i]
			cur =
				when (cur) {
					is TvSource -> catalog(cur).let { c ->
						c.groups.firstOrNull { it.name == seg }
							?: c.channels.firstOrNull { it.name == seg }
					}

					is TvGroup -> cur.groups.firstOrNull { it.name == seg } ?: cur.channels.firstOrNull { it.name == seg }

					else -> null
				} ?: return null
		}
		return cur
	}

	override suspend fun meta(m: Media): MediaMeta? = when (m) {
		is TvSource -> {
			MediaMeta(m.name, null, null, 0L, null, false, if (m is TvSource.M3u) "M3U" else "Xtream")
		}

		is TvGroup -> {
			val n = m.groups.size + m.channels.size
			MediaMeta(
				m.name,
				null,
				null,
				0L,
				m.icon?.let { icon(it) },
				false,
				if (n > 0) getPluralString(Res.plurals.media_count, n, n) else null,
				coverUrl = m.icon
			)
		}

		is TvChannel -> {
			channelMeta(m)
		}

		is TvProgramMedia -> {
			programMeta(m)
		}

		else -> {
			null
		}
	}

	private fun programMeta(m: TvProgramMedia): MediaMeta {
		val ch = m.channel
		val shift = ch.source.timeshift * 3_600_000L
		val path = listOfNotNull(ch.source.name, (ch.parent as? TvGroup)?.name, ch.name).joinToString(" / ")
		val time = "${formatDateTime(m.program.start + shift)} - ${getPlatform().formatLocalTime(m.program.stop + shift)}"
		return MediaMeta(m.program.title, null, null, 0L, null, true, "$path · $time")
	}

	private suspend fun channelMeta(ch: TvChannel): MediaMeta {
		val src = ch.source
		val p = provider(src)
		val url = runCatching { p.info(ch).icon }.getOrNull()
		if (!ch.live) return MediaMeta(ch.name, null, null, 0L, url?.let { icon(it) }, true, null, 0L, url)
		refreshEpg(src)
		val shift = src.timeshift * 3_600_000L
		val now = Clock.System.now().toEpochMilliseconds() - shift
		val programs = runCatching { p.epg(ch, 8) }.getOrDefault(emptyList())
		val prog = programs.firstOrNull { it.start <= now && it.stop > now }
		val hasEpg = programs.isNotEmpty() || runCatching { p.hasEpg(ch) }.getOrDefault(false)
		val next =
			listOfNotNull(prog?.stop, programs.filter { it.start > now }.minOfOrNull { it.start }).minOrNull()
				?: (now + 300_000L)
		val span = prog?.let { MediaProgram(it.start + shift, it.stop + shift, it.title) }
		val subtitle =
			prog?.let {
				"${
					getPlatform().formatLocalTime(
						it.start + shift
					)
				} - ${getPlatform().formatLocalTime(it.stop + shift)}  ${it.title}"
			}
		return MediaMeta(ch.name, null, null, 0L, url?.let { icon(it) }, true, subtitle, next + shift, url, span, hasEpg)
	}

	private suspend fun icon(url: String): ByteArray? {
		if (url in icons) return icons[url]
		// Failures are cached too, so dead logos are not re-fetched on every recomposition.
		val bytes =
			runCatching {
				withContext(Dispatchers.IO) { http.get(url).takeIf { it.status.isSuccess() }?.readRawBytes() }
			}.onFailure { if (it is CancellationException) throw it }
				.getOrNull()
		if (icons.size >= ICONS) icons.remove(icons.keys.first())
		icons[url] = bytes
		return bytes
	}

	private fun refreshEpg(src: TvSource) {
		val now = Clock.System.now().toEpochMilliseconds()
		if (now - (epgRefreshAt[src.uid] ?: return) < 12 * 60 * 60_000L) return
		epgRefreshAt[src.uid] = now
		val p = provider(src)
		// A failed refresh is retried with the next period.
		scope.launch {
			val _ = runCatching { p.updateEpg(refresh = true) }
			_epgLoads.update { it + 1 }
		}
	}

	fun add(vararg src: TvSource) {
		val list = (_sources.value + src).unique()
		added = list.getOrNull(_sources.value.size)?.id
		save(list)
	}

	fun move(src: TvSource, before: TvSource) {
		val list = _sources.value.toMutableList()
		val from = list.indexOfFirst { it.uid == src.uid }
		val to = list.indexOfFirst { it.uid == before.uid }
		if (from < 0 || to < 0 || from == to) return
		list.add(to, list.removeAt(from))
		save(list)
	}

	fun update(src: TvSource) {
		// The updated source is the last one, so it is renamed on a conflict, not the others.
		val new = (_sources.value.filter { it.uid != src.uid } + src).unique().last()
		source(src.uid)
			?.takeIf { it.name != new.name }
			?.let { MediaLib.remove(it.id) }
		drop(src)
		changed += src.uid
		save(_sources.value.map { if (it.uid == src.uid) new else it })
	}

	fun remove(src: TvSource) {
		val p = drop(src)
		changed -= src.uid
		MediaLib.remove(src.id)
		save(_sources.value.filter { it.uid != src.uid })
		scope.launch(Dispatchers.IO) {
			p?.awaitClosed()
			val fs = getPlatform().fileSystem
			fs.list(tvCacheDir).filter { it.name.startsWith("${src.uid}.") }.forEach(fs::delete)
		}
	}

	fun newId() = Clock.System
		.now()
		.toEpochMilliseconds()
		.toString(36)

	private fun drop(src: TvSource): TvProvider? {
		loads.remove(src.uid)
		return providers.remove(src.uid)?.apply { close() }
	}

	private fun passId(uid: String) = "tv.xtream.pass/$uid"

	private fun List<TvSource>.strip() = map { if (it is TvSource.Xtream) it.copy(pass = "") else it }

	private fun save(list: List<TvSource>) {
		val old = _sources.value.filterIsInstance<TvSource.Xtream>().associate { it.uid to it.pass }
		val new = list.filterIsInstance<TvSource.Xtream>().associate { it.uid to it.pass }
		new.forEach { (uid, pass) -> if (old[uid] != pass) secrets[passId(uid)] = pass }
		old.keys.forEach { if (it !in new) secrets[passId(it)] = null }
		saved = if (legacy) list else list.strip()
		_sources.value = list
		MediaLib.changed()
	}

	private const val ICONS = 256
}
