package me.aap.fermata.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.withContext
import me.aap.fermata.core.cache.FileCache
import me.aap.fermata.core.util.Log
import me.aap.fermata.player.subtitles.OPUS_MT
import me.aap.fermata.player.subtitles.TranslatorEngine
import okio.ByteString.Companion.encodeUtf8
import okio.Path

/**
 * Translates [texts] from [src] to [tgt] (ISO 639-1), one result per text; throws on failure. [before]: up to
 * [CONTEXT_LINES] directly preceding (source, translation) pairs, oldest first.
 */
typealias TextTranslate = suspend (
	engine: TranslatorEngine,
	texts: List<String>,
	src: String,
	tgt: String,
	before: List<Pair<String, String>>
) -> List<String>

internal const val CONTEXT_LINES = 6

// Segments per batch: small at the playhead to show it soon, and always for an LLM.
private const val FIRST_BATCH = 8
private const val BATCH = 32
private val DASH = Regex("^[-–—]\\s*")
private val TERMINAL = Regex("(?<![.…])[.!?;:♪][\"'»”’)\\]]*$")

/** A sentence part: a line or wrapped lines, [dash] if it starts a dialogue turn. */
private class Seg(var text: String, val dash: Boolean)

private fun segments(text: String): List<Seg> {
	val segs = ArrayList<Seg>()
	text.lineSequence().forEach { l ->
		val t = l.trim()
		if (t.isEmpty()) return@forEach
		val d = DASH.find(t)
		if (d == null && segs.isNotEmpty()) {
			segs.last().text += " $t"
		} else {
			segs += Seg(if (d == null) t else t.substring(d.range.last + 1), d != null)
		}
	}
	segs.removeAll { it.text.isBlank() }
	return segs
}

private fun List<Seg>.join(texts: Iterator<String>) =
	joinToString("\n") { if (it.dash) "- ${texts.next()}" else texts.next() }

private fun List<Seg>.terminal() = isNotEmpty() && TERMINAL.containsMatchIn(last().text)

/**
 * Translation of a whole subtitle track [cues] (sorted by start) from [src] to [tgt]: the cues of one sentence are
 * merged into one of [groups], translated as one and shown over their combined time. [run] translates in batches from
 * the [prioritize]d position onward, then the rest; translations already in [cache] are reused and new ones stored.
 */
class TrackTranslation(
	private val cues: List<Cue>,
	private val src: String,
	private val tgt: String,
	private val engine: TranslatorEngine, // its id is part of the cache key
	private val translate: TextTranslate,
	private val cache: FileCache?
) {
	// Computed on first use; run() does it off the caller thread.
	private val parts: List<Pair<Cue, List<Seg>>> by lazy {
		val cs = cues.mapNotNull { c -> segments(c.text).takeIf { it.isNotEmpty() }?.let { c to it } }
		val merge = cs.count { it.second.terminal() } * 5 >= cs.size
		val out = ArrayList<Pair<Cue, List<Seg>>>()
		var segs = ArrayList<Seg>()
		var start = 0L
		var end = 0L
		var n = 0
		var len = 0
		val flush = {
			if (n != 0) out += Cue(start, end, segs.join(segs.map { it.text }.iterator())) to segs
		}
		cs.forEach { (c, s) ->
			val l = s.sumOf { it.text.length + 1 }
			if (merge && n in 1..2 && !segs.terminal() && !s.first().dash && c.startMs - end <= 1000 &&
				c.endMs - start <= 8000 && len + l <= 250
			) {
				segs.last().text += " ${s.first().text}"
				for (i in 1 until s.size) segs += s[i]
				end = maxOf(end, c.endMs)
				n++
				len += l
			} else {
				flush()
				segs = ArrayList(s)
				start = c.startMs
				end = c.endMs
				n = 1
				len = l
			}
		}
		flush()
		out
	}

	/** The merged source cues, sorted by start. */
	val groups: List<Cue> by lazy { parts.map { it.first } }

	private val state by lazy { MutableStateFlow(List<Cue?>(parts.size) { null }) }

	/** Translation of each of [groups] (index-aligned, same times, lang = tgt), null while pending. */
	val translated: StateFlow<List<Cue?>> get() = state

	private val from = MutableStateFlow<Long?>(null)

	/** Translates from the group at or after [fromMs] next. Thread-safe, callable while [run] runs. */
	fun prioritize(fromMs: Long) {
		from.value = fromMs
	}

	private val key by lazy {
		"${engine.id}|$src|$tgt|" +
			buildString {
				cues.forEach {
					append(it.startMs)
						.append(',')
						.append(it.endMs)
						.append(',')
						.append(it.text)
						.append('\u0000')
				}
			}.encodeUtf8().sha256().hex()
	}

	private val completeKey get() = "complete|$key"

	/** The complete translation SRT in [cache], if any; blocking. */
	fun cachedCompletePath(): Path? = try {
		cache?.path(completeKey)
	} catch (e: Exception) {
		Log.w(e) { "Translation cache read failed" }
		null
	}

	/**
	 * Translates until all are done, passing each batch of new translations (first the cached ones) to [onBatch];
	 * cancellable, the done ones are kept in [cache]. Returns the complete SRT in [cache], null if not stored.
	 * Rethrows translate failures.
	 */
	suspend fun run(onBatch: (List<Cue>) -> Unit = {}): Path? {
		withContext(Dispatchers.Default) {
			parts
			key
		}
		val n = parts.size
		val res = state.value.toTypedArray()
		cache?.let { c ->
			withContext(Dispatchers.IO) {
				val data =
					try {
						c[key]
					} catch (e: Exception) {
						Log.w(e) { "Translation cache read failed" }
						null
					}
				val cached =
					data?.decodeToString()?.let(::parseCues)?.associateBy { it.startMs to it.endMs }
						?: return@withContext
				parts.forEachIndexed { i, (g) ->
					if (res[i] == null) cached[g.startMs to g.endMs]?.let { res[i] = Cue(g.startMs, g.endMs, it.text, tgt) }
				}
			}
			state.value = res.toList()
			res.filterNotNull().takeIf { it.isNotEmpty() }?.let(onBatch)
		}
		var dirty = false
		// Best effort: a failed write only costs a translation again.
		val store = {
			dirty = false
			try {
				cache?.set(key, res.filterNotNull().toSrt().encodeToByteArray())
			} catch (e: Exception) {
				Log.w(e) { "Translation cache write failed" }
			}
		}
		var pos = 0
		var batches = 0
		var limit = FIRST_BATCH
		val llm = engine.id != OPUS_MT
		try {
			while (true) {
				from.getAndUpdate { null }?.let { ms ->
					pos = parts.indexOfFirst { it.first.endMs > ms }.coerceAtLeast(0)
					limit = FIRST_BATCH
				}
				val batch = ArrayList<Int>()
				var segN = 0
				var k = 0
				while (k < n && segN < limit) {
					val g = (pos + k) % n
					val size = parts[g].second.size
					// An LLM sees the batch as one dialogue: only adjacent groups.
					if (llm && segN != 0 && (g == 0 || res[g] != null || segN + size > FIRST_BATCH)) break
					k++
					if (res[g] == null) {
						batch += g
						segN += size
					}
				}
				if (batch.isEmpty()) break
				limit = BATCH
				pos = (pos + k) % n
				val inputs = batch.flatMap { g -> parts[g].second.map { it.text } }
				val first = batch[0]
				var b = first
				while (b > 0 && first - b < CONTEXT_LINES && res[b - 1] != null) b--
				val before =
					(b until first).map { parts[it].first.text.replace('\n', ' ') to res[it]!!.text.replace('\n', ' ') }
				val out = translate(engine, inputs, src, tgt, before)
				check(out.size == inputs.size) { "Expected ${inputs.size} translations, got ${out.size}" }
				val tr = out.iterator()
				onBatch(
					batch.map { g ->
						val (c, s) = parts[g]
						Cue(c.startMs, c.endMs, s.join(tr), tgt).also { res[g] = it }
					}
				)
				state.value = res.toList()
				dirty = true
				if (++batches % 8 == 0) withContext(Dispatchers.IO) { store() }
			}
		} finally {
			// Also when cancelled or failed.
			if (dirty) withContext(NonCancellable + Dispatchers.IO) { store() }
		}
		val c = cache ?: return null
		return withContext(Dispatchers.IO) {
			try {
				c.put(completeKey, res.filterNotNull().toSrt().encodeToByteArray())
			} catch (e: Exception) {
				Log.w(e) { "Translation cache write failed" }
				null
			}
		}
	}
}
