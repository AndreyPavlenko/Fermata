package me.aap.fermata.media

import kotlinx.serialization.Serializable

@Serializable
data class SubtitleFile(val url: String, val lang: String = "", val name: String = "")

class Cue(val startMs: Long, val endMs: Long, val text: String, val lang: String = "")

private val TAGS = Regex("<[^>]*>|\\{\\\\[^}]*\\}")
private val BLANK_LINES = Regex("\n\\s*\n")

// `&amp;` last: `&amp;lt;` is `&lt;`.
private val ENTITIES =
	listOf("&lt;" to "<", "&gt;" to ">", "&nbsp;" to " ", "&lrm;" to "‎", "&rlm;" to "‏", "&amp;" to "&")

/** Tolerant SubRip/WebVTT parser: skips malformed blocks, strips formatting tags, decodes the WebVTT entities. */
internal fun parseCues(text: String): List<Cue> = text.replace("\r", "").split(BLANK_LINES).mapNotNull { block ->
	val lines = block.lines()
	val i = lines.indexOfFirst { "-->" in it }
	if (i < 0) return@mapNotNull null
	// The cue settings follow the end time after any whitespace.
	val (start, end) =
		lines[i].split("-->").map { cueTime(it.trim().takeWhile { c -> !c.isWhitespace() }) ?: return@mapNotNull null }
	lines
		.drop(i + 1)
		.joinToString("\n") { l ->
			val t = l.replace(TAGS, "")
			(if ('&' in t) ENTITIES.fold(t) { s, (e, c) -> s.replace(e, c) } else t).trim()
		}.trim()
		.takeIf { it.isNotEmpty() }
		?.let { Cue(start, end, it) }
}

internal fun List<Cue>.toSrt() = buildString {
	val time = { ms: Long ->
		listOf(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60).joinToString(":") { it.toString().padStart(2, '0') } +
			"," + (ms % 1000).toString().padStart(3, '0')
	}
	this@toSrt.forEachIndexed { i, c ->
		append(i + 1)
			.append('\n')
			.append(time(c.startMs))
			.append(" --> ")
			.append(time(c.endMs))
			.append('\n')
		append(c.text).append("\n\n")
	}
}

/** `[hh:]mm:ss[.,]mmm` to ms. */
private fun cueTime(t: String): Long? {
	val parts = t.replace(',', '.').split(':')
	val sec = parts.last()
	// Integer ms: a double drops 1 ms, e.g. 1.001 * 1000 = 1000.999...
	val ms =
		sec
			.substringAfter('.', "")
			.take(3)
			.padEnd(3, '0')
			.takeIf { it.all(Char::isDigit) }
			?.toLong() ?: return null
	val min = parts.dropLast(1).fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: return null) }
	return min * 60_000 + (sec.substringBefore('.').toLongOrNull() ?: return null) * 1000 + ms
}
