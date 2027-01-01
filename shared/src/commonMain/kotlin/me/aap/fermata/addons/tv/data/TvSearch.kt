package me.aap.fermata.addons.tv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.aap.fermata.addons.tv.data.provider.TvChannel
import me.aap.fermata.addons.tv.data.provider.TvGroup
import me.aap.fermata.addons.tv.data.provider.TvProgram
import me.aap.fermata.addons.tv.data.provider.TvSource
import me.aap.fermata.core.util.has
import me.aap.fermata.media.Playable

/** Empty fields match all. Null [from] is now, null [to] is [from]. */
class TvQuery(val group: String, val channel: String, val program: String, val from: Long?, val to: Long?)

/** [program] is null for channels without EPG. */
class TvHit(val channel: TvChannel, val program: TvProgram?)

/** Programs overlapping the query time range. Channels without EPG are emitted if no program is specified. */
fun searchTv(sources: List<TvSource>, q: TvQuery, now: Long): Flow<TvHit> = flow {
	val from = q.from ?: now
	val to = q.to ?: from
	val prog = q.program.ifEmpty { null }
	sources.forEach { src ->
		val cat =
			try {
				TvMediaProvider.catalog(src)
			} catch (
				e: CancellationException
			) {
				throw e
			} catch (_: Exception) {
				return@forEach
			}
		val p = TvMediaProvider.provider(src)
		val shift = src.timeshift * 3_600_000L
		val f = from - shift
		val t = to - shift
		val channels = ArrayList<TvChannel>()

		fun collect(g: TvGroup, matched: Boolean) {
			val m = matched || g.name.has(q.group)
			if (m) channels += g.channels
			g.groups.forEach { collect(it, m) }
		}

		cat.groups.forEach { collect(it, false) }
		if (q.group.isEmpty()) channels += cat.channels
		channels.forEach { ch ->
			if (!ch.name.has(q.channel)) return@forEach
			if (!p.hasEpg(ch)) {
				if (prog == null) emit(TvHit(ch, null))
				return@forEach
			}
			var i = p.epgIndexAt(ch, f, prog)
			pages@ while (true) {
				val page = p.epgPage(ch, i, PAGE, prog)
				for (pr in page) {
					if (pr.start > t) break@pages
					if (pr.stop > f) emit(TvHit(ch, pr))
				}
				if (page.size < PAGE) break
				i += PAGE
			}
		}
	}
}

private const val PAGE = 32

/** A found program; opening it opens its channel. Not [me.aap.fermata.media.Archived], so rows show its channel/time subtitle instead of live EPG. */
class TvProgramMedia(val channel: TvChannel, val program: TvProgram) : Playable by channel {
	override val name get() = program.title
	override val title get() = name
}
