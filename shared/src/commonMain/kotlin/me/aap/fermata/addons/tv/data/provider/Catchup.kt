package me.aap.fermata.addons.tv.data.provider

import me.aap.fermata.media.Segment

enum class CatchupMode { Disabled, Default, Append, Shift, Flussonic, FlussonicTs, Xtream }

/** Parses the M3U `catchup` attribute; null if unsupported. */
fun catchupMode(attr: String?): CatchupMode? = when (attr?.trim()?.lowercase()) {
	"default" -> CatchupMode.Default
	"append" -> CatchupMode.Append
	"shift", "timeshift" -> CatchupMode.Shift
	"flussonic", "flussonic-hls" -> CatchupMode.Flussonic
	"flussonic-ts", "fs" -> CatchupMode.FlussonicTs
	"xc" -> CatchupMode.Xtream
	else -> null
}

private val xtreamUrl = Regex("""^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/(\d+)(\.[^/.?]+)?$""")

/** Builds the URL template for [mode], following the Kodi pvr.iptvsimple rules. */
fun catchupTemplate(mode: CatchupMode, liveUrl: String, source: String?, query: String): String? {
	val src = source?.ifBlank { null }
	val q = query.ifBlank { null }
	return when (mode) {
		CatchupMode.Disabled -> {
			null
		}

		CatchupMode.Default -> {
			src ?: q?.let { liveUrl + it }
		}

		CatchupMode.Append -> {
			(src ?: q)?.let { liveUrl + it }
		}

		CatchupMode.Shift -> {
			liveUrl + (if ('?' in liveUrl) '&' else '?') + "utc={utc}&lutc={lutc}"
		}

		CatchupMode.Flussonic, CatchupMode.FlussonicTs -> {
			val qs = liveUrl.indexOf('?').let { if (it < 0) "" else liveUrl.substring(it) }
			val path = liveUrl.removeSuffix(qs)
			val base = path.substringBeforeLast('/')
			val seg = path.substringAfterLast('/')
			base +
				when {
					seg == "mpegts" -> "/timeshift_abs-\${start}.ts"
					seg == "index.m3u8" -> "/timeshift_rel-{offset:1}.m3u8"
					seg.endsWith(".m3u8") -> "/${seg.removeSuffix(".m3u8")}-timeshift_rel-{offset:1}.m3u8"
					mode == CatchupMode.FlussonicTs -> "/timeshift_abs-\${start}.ts"
					else -> "/index-\${start}-\${duration}.m3u8"
				} + qs
		}

		CatchupMode.Xtream -> {
			xtreamUrl.find(liveUrl)?.destructured?.let { (host, user, pass, id, ext) ->
				"$host/timeshift/$user/$pass/{duration:60}/{Y}-{m}-{d}:{H}-{M}/$id${ext.ifEmpty { ".ts" }}"
			}
		}
	}?.ifEmpty { null }
}

class Catchup(val template: String, val days: Int, val correctionMs: Long)

private val token = Regex("""\$?\{(\w+)(?::([^}]*))?\}""")
private val calendar = mapOf('Y' to "yyyy", 'm' to "MM", 'd' to "dd", 'H' to "HH", 'M' to "mm", 'S' to "ss")

/** Kodi `Y-m-d H:M:S` style format to a `DateTimeFormatter` pattern, other characters are quoted. */
internal fun javaPattern(fmt: String) = buildString {
	var quoted = false
	fmt.forEach { c ->
		val p = calendar[c]
		if (p != null) {
			if (quoted) append('\'')
			quoted = false
			append(p)
		} else {
			if (!quoted) append('\'')
			quoted = true
			if (c == '\'') append("''") else append(c)
		}
	}
	if (quoted) append('\'')
}

/**
 * Expands the template for the real time range [start]..[end]. [local] formats epoch ms with a `DateTimeFormatter` pattern
 * in the device zone. If the template has no second precision, the start is floored to the minute.
 */
fun Catchup.url(start: Long, end: Long, now: Long, local: (Long, String) -> String): Segment {
	val matches = token.findAll(template).toList()
	val seconds =
		matches.any { m ->
			val (name, fmt) = m.destructured
			when (name) {
				"S" -> true
				"utc", "start", "utcend", "end", "lutc", "now", "timestamp" -> fmt.isEmpty() || 'S' in fmt
				"offset" -> (fmt.toLongOrNull() ?: 1) < 60
				else -> false
			}
		}
	val s = if (seconds) start else start - start.mod(60_000L)
	val sb = StringBuilder(template.length + 32)
	var last = 0
	matches.forEach { m ->
		val (name, fmt) = m.destructured

		fun time(t: Long) = (t + correctionMs).let {
			if (fmt.isEmpty()) (it / 1000).toString() else local(it, javaPattern(fmt))
		}

		fun div() = fmt.toLongOrNull()?.takeIf { it > 0 } ?: 1
		val v =
			when (name) {
				"utc", "start" -> time(s)
				"utcend", "end" -> time(end)
				"lutc", "now", "timestamp" -> time(now)
				"duration" -> ((end - s) / 1000 / div()).toString()
				"offset" -> ((now - s).coerceAtLeast(0) / 1000 / div()).toString()
				else -> name.singleOrNull()?.let(calendar::get)?.let { local(s + correctionMs, it) }
			}
		if (v != null) {
			sb.append(template, last, m.range.first).append(v)
			last = m.range.last + 1
		}
	}
	return Segment(sb.append(template, last, template.length).toString(), s, end)
}
