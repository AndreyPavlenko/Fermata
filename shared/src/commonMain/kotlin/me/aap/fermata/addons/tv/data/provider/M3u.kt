package me.aap.fermata.addons.tv.data.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.media.Browsable
import okio.BufferedSource
import okio.ByteString
import okio.FileHandle
import okio.buffer
import okio.use

/** Playlist-level attributes. */
class M3uHeader {
	var name: String? = null
	var album: String? = null
	var artist: String? = null
	var genre: String? = null
	var cover: String? = null
	var logoBase: String? = null
	var type: String? = null
	var catchup: String? = null
	var catchupDays: String? = null
	var catchupSource: String? = null
	var catchupCorrection: String? = null
	val epgUrls = LinkedHashSet<String>()

	/** Applies the tag line [l] to this header or to [e]. [first] is true before the first #EXTINF. */
	fun tag(l: String, e: M3uEntry, first: Boolean) {
		fun v(off: Int) = l.substring(off).trim().ifEmpty { null }
		when {
			l.startsWith("#EXTINF:") -> {
				e.extinf(l)
			}

			l.startsWith("#EXTM3U") -> {
				var alias: String? = null
				attrs(l, 7) { k, v ->
					when (k) {
						"logo-url", "url-logo" -> {
							logoBase = v
						}

						"url-epg", "url-tvg", "tvg-url", "x-tvg-url" -> {
							v?.split(',')?.mapNotNullTo(epgUrls) { it.trim().ifEmpty { null } }
						}

						"catchup" -> {
							catchup = v
						}

						"catchup-type" -> {
							alias = v
						}

						"catchup-days" -> {
							catchupDays = v
						}

						"catchup-source" -> {
							catchupSource = v
						}

						"catchup-correction" -> {
							catchupCorrection = v
						}
					}
				}
				if (catchup == null) catchup = alias
			}

			l.startsWith("#EXTGRP:") -> {
				e.group = v(8)
			}

			l.startsWith("#PLAYLIST:") -> {
				name = v(10)
			}

			l.startsWith("#EXTALB:") -> {
				if (first) album = v(8) else e.album = v(8)
			}

			l.startsWith("#EXTART:") -> {
				if (first) artist = v(8) else e.artist = v(8)
			}

			l.startsWith("#EXTGENRE:") -> {
				if (first) genre = v(10) else e.genre = v(10)
			}

			l.startsWith("#EXTIMG:") -> {
				if (first) cover = v(8) else e.logo = v(8)
			}

			l.startsWith("#EXT-X-MEDIA:") -> {
				when {
					l.contains("TYPE=AUDIO") -> "audio"
					l.contains("TYPE=VIDEO") -> "video"
					else -> null
				}?.let { if (first) type = it else e.type = it }
			}
		}
	}
}

class M3uEntry {
	var name: String? = null
	var duration = 0L
	var url: String? = null
	var logo: String? = null
	var tvgId: String? = null
	var tvgName: String? = null
	var group: String? = null
	var album: String? = null
	var artist: String? = null
	var genre: String? = null
	var type: String? = null
	var catchup: String? = null
	var catchupDays: String? = null
	var catchupSource: String? = null
	var catchupCorrection: String? = null

	fun reset(h: M3uHeader) {
		name = null
		duration = 0
		url = null
		logo = null
		tvgId = null
		tvgName = null
		group = null
		album = h.album
		artist = h.artist
		genre = h.genre
		type = h.type
		catchup = h.catchup
		catchupDays = h.catchupDays
		catchupSource = h.catchupSource
		catchupCorrection = h.catchupCorrection
	}

	fun extinf(l: String) {
		var i = 8
		while (i < l.length && l[i] != ',' && !l[i].isWhitespace()) i++
		duration = l.substring(8, i).trim().toLongOrNull() ?: 0
		var mode: String? = null
		var alias: String? = null
		i =
			attrs(l, i) { k, v ->
				when (k) {
					"logo", "tvg-logo" -> logo = v
					"tvg-id" -> tvgId = v
					"tvg-name" -> tvgName = v
					"group-title" -> group = v
					"catchup" -> mode = v
					"catchup-type" -> alias = v
					"tvg-rec", "catchup-days" -> catchupDays = v
					"catchup-source" -> catchupSource = v
					"catchup-correction" -> catchupCorrection = v
				}
			}
		(mode ?: alias)?.let { catchup = it }
		name = if (i < l.length) l.substring(i + 1).trim() else null
	}
}

/** Calls [f] for each `key=value` or `key="value"` starting at [from]. Returns the index of the terminating ','. */
private inline fun attrs(l: String, from: Int, f: (String, String?) -> Unit): Int {
	val n = l.length
	var i = from
	while (i < n) {
		val c = l[i]
		if (c == ',') return i
		if (c.isWhitespace()) {
			i++
			continue
		}
		var j = i
		while (j < n && l[j] != '=' && l[j] != ',' && !l[j].isWhitespace()) j++
		if (j == n || l[j] != '=') {
			i = j
			continue
		}
		val key = l.substring(i, j)
		var s = j + 1
		val e: Int
		if (s < n && l[s] == '"') {
			s++
			e = l.indexOf('"', s).let { if (it < 0) n else it }
			i = e + 1
		} else {
			e = (s until n).firstOrNull { l[it] == ',' || l[it].isWhitespace() } ?: n
			i = e
		}
		f(key, l.substring(s, e).trim().ifEmpty { null })
	}
	return n
}

private const val LF = '\n'.code.toByte()

private fun BufferedSource.line(): ByteString? {
	if (exhausted()) return null
	val i = indexOf(LF)
	return if (i < 0) readByteString() else readByteString(i + 1)
}

private fun ByteString.text() = utf8().removePrefix("\uFEFF").trim()

/** The playlist snapshot of a catalog: [handle] stays on the parsed file, which a reload atomically replaces. */
private class M3uFile(val header: M3uHeader, val handle: FileHandle)

/** Only the name, group and file offset of the entry are kept in memory. Details are re-read on demand. */
private class M3uChannel(
	name: String,
	parent: Browsable,
	val file: M3uFile,
	val start: Long,
	val tvgId: String?,
	val tvgName: String?
) : TvChannel(name, parent) {
	val epgNames get() = listOfNotNull(tvgName, name)
}

class M3uProvider(override val source: TvSource.M3u) : TvProvider {
	private val file = tvCacheDir / "${source.uid}.m3u"
	private val epg = XmlTv(tvCacheDir / "${source.uid}.db")
	private var current: M3uFile? = null
	private var cachedCatchup: Pair<TvChannel, Catchup?>? = null

	override suspend fun load(refresh: Boolean): TvCatalog = withContext(Dispatchers.IO) {
		val fs = getPlatform().fileSystem
		if (refresh || !fs.exists(file)) fetch(source.url, file)
		val h = M3uHeader()
		val m = M3uFile(h, fs.openReadOnly(file))
		val e = M3uEntry().apply { reset(h) }
		val groups = LinkedHashMap<String, TvGroup>()
		val channels = ArrayList<TvChannel>()
		try {
			m.handle.source().buffer().use { src ->
				var pos = 0L
				var start = -1L
				var first = true
				while (true) {
					val lineStart = pos
					val bytes = src.line() ?: break
					pos += bytes.size
					val l = bytes.text()
					if (l.isEmpty()) continue
					if (l[0] == '#') {
						if (l.startsWith("#EXTINF:")) first = false
						if (start < 0 && !first) start = lineStart
						h.tag(l, e, first)
					} else {
						// A plain playlist has no #EXTINF names.
						val name =
							e.name ?: l
								.substringBefore('?')
								.trimEnd('/')
								.substringAfterLast('/')
								.ifEmpty { l }
						val g = e.group?.let { groups.getOrPut(it) { TvGroup(it, source) } }
						(g?.channels ?: channels) +=
							M3uChannel(name, g ?: source, m, if (start < 0) lineStart else start, e.tvgId, e.tvgName)
						e.reset(h)
						start = -1
					}
				}
			}
		} catch (ex: Throwable) {
			m.handle.close()
			throw ex
		}
		// Reads in progress finish, later reads of the previous catalog channels fail instead of reading this file.
		current?.handle?.close()
		current = m
		cachedCatchup = null
		TvCatalog(groups.values.toList(), channels)
	}

	override suspend fun updateEpg(refresh: Boolean) = epg.update(source.epg + current?.header?.epgUrls.orEmpty(), refresh)

	override suspend fun info(ch: TvChannel) = entry(ch as M3uChannel).let { TvInfo(it.url!!, it.logo) }

	override suspend fun epg(ch: TvChannel, limit: Int): List<TvProgram> {
		val m = ch as M3uChannel
		return epg.programs(m.tvgId, m.epgNames, limit, now())
	}

	override suspend fun hasEpg(ch: TvChannel) = (ch as M3uChannel).let { epg.hasChannel(it.tvgId, it.epgNames) }

	override suspend fun epgCount(ch: TvChannel, filter: String?) = (ch as M3uChannel).let {
		epg.programCount(it.tvgId, it.epgNames, filter)
	}

	override suspend fun epgPage(ch: TvChannel, offset: Int, limit: Int, filter: String?) =
		(ch as M3uChannel).let { epg.programPage(it.tvgId, it.epgNames, offset, limit, filter) }

	override suspend fun epgIndexAt(ch: TvChannel, time: Long, filter: String?) =
		(ch as M3uChannel).let { epg.programIndexAt(it.tvgId, it.epgNames, time, filter) }

	override suspend fun catchup(ch: TvChannel): Catchup? {
		val c = source.catchup
		if (!c.enabled) return null
		cachedCatchup?.takeIf { it.first === ch }?.let { return it.second }
		val e = entry(ch as M3uChannel)
		val mode = (if (c.override) null else catchupMode(e.catchup)) ?: c.mode
		val days = e.catchupDays?.toIntOrNull() ?: c.days
		val correction = e.catchupCorrection?.toFloatOrNull() ?: c.correction
		val res =
			catchupTemplate(mode, e.url!!, e.catchupSource, c.query)
				?.takeIf { days > 0 }
				?.let { Catchup(it, days, (correction * 3_600_000).toLong()) }
		cachedCatchup = ch to res
		return res
	}

	private fun now() = kotlin.time.Clock.System
		.now()
		.toEpochMilliseconds() - source.timeshift * 3_600_000L

	override fun close() {
		current?.handle?.close()
		epg.close()
	}

	override suspend fun awaitClosed() = epg.close().join()

	/** Re-parses the entry lines from the cached playlist. */
	private suspend fun entry(ch: M3uChannel): M3uEntry = withContext(Dispatchers.IO) {
		val h = ch.file.header
		val e = M3uEntry().apply { reset(h) }
		ch.file.handle.source(ch.start).buffer().use { src ->
			while (true) {
				val l = src.line()?.text() ?: break
				if (l.isEmpty()) continue
				if (l[0] == '#') {
					h.tag(l, e, false)
				} else {
					e.url = resolve(l)
					break
				}
			}
		}
		e.logo = e.logo?.let { if (it.isUrl() || h.logoBase == null) it else "${h.logoBase}/$it" } ?: h.cover
		e
	}

	private fun resolve(u: String): String {
		val base = source.url
		return when {
			u.isUrl() -> u
			!u.startsWith('/') -> "${base.substringBeforeLast('/')}/$u"
			!base.isUrl() -> u
			else -> base.indexOf('/', base.indexOf("://") + 3).let { if (it < 0) base + u else base.substring(0, it) + u }
		}
	}
}
