package me.aap.fermata.addons.tv.data

import kotlin.time.Clock
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.aap.fermata.addons.tv.data.provider.TvGroup
import me.aap.fermata.api.Doc
import me.aap.fermata.api.SearchArgs
import me.aap.fermata.api.Tool
import me.aap.fermata.api.searchTool
import me.aap.fermata.core.util.formatLocal
import me.aap.fermata.core.util.has
import me.aap.fermata.core.util.utcOffsetMs

@Serializable
private class TvArgs(
	@Doc("Program title substring; empty finds channels and what is on air.") val text: String = "",
	@Doc("TV source name substring.") val source: String = "",
	@Doc("Channel group substring.") val group: String = "",
	@Doc("Channel name substring.") val channel: String = "",
	@Doc("Local yyyy-MM-ddTHH:mm, default now.") val from: String? = null,
	@Doc("Local yyyy-MM-ddTHH:mm, default from.") val to: String? = null,
	@Doc("Max hits, default 20.") override val limit: Int = 20
) : SearchArgs

@Serializable
private class TvHitInfo(
	val id: String,
	val channel: String,
	val group: String?,
	val source: String,
	val title: String?,
	val start: String?,
	val end: String?,
	val description: String?
)

internal val tvSearchTool: Tool<*, *> =
	searchTool<TvArgs, TvHitInfo>(
		"tv",
		"Search TV channels and EPG programs overlapping the from-to range. Hit: channel id (media_play plays it live), channel, group, source; for programs title, local start/end, description."
	) { a ->
		searchTv(
			TvMediaProvider.sources.value.filter { it.name.has(a.source.trim()) },
			TvQuery(a.group.trim(), a.channel.trim(), a.text.trim(), a.from?.let(::parseLocal), a.to?.let(::parseLocal)),
			Clock.System.now().toEpochMilliseconds()
		).map { h ->
			val ch = h.channel
			val p = h.program
			val shift = ch.source.timeshift * 3_600_000L
			TvHitInfo(
				ch.id,
				ch.name,
				(ch.parent as? TvGroup)?.name,
				ch.source.name,
				p?.title,
				p?.let { formatLocal(it.start + shift, FORMAT) },
				p?.let { formatLocal(it.stop + shift, FORMAT) },
				p?.desc?.take(200)
			)
		}
	}

private const val FORMAT = "yyyy-MM-dd HH:mm"
private val localRegex = Regex("""(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})""")

/** Local `yyyy-MM-ddTHH:mm` to epoch ms. */
private fun parseLocal(s: String): Long {
	val (y, mo, d, h, mi) =
		requireNotNull(localRegex.matchEntire(s.trim())) {
			"Bad date-time: $s"
		}.destructured.toList().map(String::toInt)
	require(mo in 1..12 && d in 1..31 && h in 0..23 && mi in 0..59) { "Bad date-time: $s" }
	// Days from civil (proleptic Gregorian).
	val yy = if (mo <= 2) y - 1 else y
	val era = yy.floorDiv(400)
	val yoe = yy - era * 400
	val doy = (153 * (mo + if (mo > 2) -3 else 9) + 2) / 5 + d - 1
	val days = era * 146_097L + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468
	val l = (days * 24 + h) * 3_600_000L + mi * 60_000L
	return l - utcOffsetMs(l)
}
