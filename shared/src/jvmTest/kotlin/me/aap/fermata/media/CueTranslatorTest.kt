package me.aap.fermata.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import me.aap.fermata.core.cache.FileCache
import me.aap.fermata.player.subtitles.OPUS_MT
import me.aap.fermata.player.subtitles.TranslatorEngine
import okio.FileSystem

class CueTranslatorTest {
	private val calls = mutableListOf<List<String>>()
	private val befores = mutableListOf<List<Pair<String, String>>>()
	private val upper: TextTranslate = { _, t, _, _, before ->
		calls += t
		befores += before
		t.map { it.uppercase() }
	}

	private fun track(cues: List<Cue>, cache: FileCache? = null, engine: String = OPUS_MT, tr: TextTranslate = upper) =
		TrackTranslation(cues, "en", "de", TranslatorEngine(engine, engine, ""), tr, cache)

	private fun lines(r: IntRange) = r.map { "s$it." }

	private fun pairs(r: IntRange) = r.map { "s$it." to "S$it." }

	private fun texts(t: TrackTranslation) = t.translated.value.map { it?.text }

	@Test
	fun mergesContinuationAndSplitsDashes() = runTest {
		val t =
			track(
				listOf(
					Cue(0, 1000, "I went to\nthe store"),
					Cue(1200, 2000, "and bought milk."),
					Cue(2100, 3000, "- Hi.\n- Hello..."),
					Cue(3100, 4000, "there.")
				)
			)
		assertEquals(listOf("I went to the store and bought milk.", "- Hi.\n- Hello... there."), t.groups.map { it.text })
		assertEquals(listOf(0L to 2000L, 2100L to 4000L), t.groups.map { it.startMs to it.endMs })
		t.run()
		assertEquals(listOf("I WENT TO THE STORE AND BOUGHT MILK.", "- HI.\n- HELLO... THERE."), texts(t))
		assertEquals(listOf(listOf("I went to the store and bought milk.", "Hi.", "Hello... there.")), calls)
		assertTrue(t.translated.value.all { it!!.lang == "de" })
	}

	@Test
	fun respectsLimits() {
		val gap = track(listOf(Cue(0, 1000, "a"), Cue(2001, 3000, "b."), Cue(3100, 3200, "c.")))
		assertEquals(listOf("a", "b.", "c."), gap.groups.map { it.text })
		val many = track((0..3).map { Cue(it * 1000L, it * 1000L + 900, if (it == 3) "d." else "x") } + Cue(5000, 5100, "e."))
		assertEquals(listOf("x x x", "d.", "e."), many.groups.map { it.text })
		val span = track(listOf(Cue(0, 5000, "a"), Cue(5500, 9000, "b."), Cue(9100, 9200, "c.")))
		assertEquals(3, span.groups.size)
		val long = track(listOf(Cue(0, 100, "a".repeat(200)), Cue(200, 300, "b".repeat(60) + "."), Cue(400, 500, "c.")))
		assertEquals(3, long.groups.size)
		val dash = track(listOf(Cue(0, 100, "a"), Cue(200, 300, "- b."), Cue(400, 500, "c.")))
		assertEquals(listOf("a", "- b.", "c."), dash.groups.map { it.text })
	}

	@Test
	fun unpunctuatedTrackNotMerged() {
		val t = track((0..9).map { Cue(it * 1000L, it * 1000L + 900, if (it == 0) "x." else "x") })
		assertEquals(10, t.groups.size)
	}

	@Test
	fun prioritizeWraps() = runTest {
		val t = track((0 until 100).map { Cue(it * 2000L, it * 2000L + 1000, "s$it.") })
		t.prioritize(150_500)
		t.run()
		// A small first batch at the playhead, then full ones.
		assertEquals((75..82).map { "s$it." }, calls[0])
		assertEquals(listOf("s83.", "s99.", "s0."), calls[1].slice(listOf(0, 16, 17)))
		assertEquals("s15.", calls[2].first())
		assertEquals(100, calls.sumOf { it.size })
		assertEquals((0 until 100).map { "S$it." }, texts(t))
		assertEquals(listOf(emptyList(), pairs(77..82), pairs(9..14)), befores.take(3))
	}

	@Test
	fun llmBatchesAreAdjacentWithContext() = runTest {
		val t = track((0 until 20).map { Cue(it * 2000L, it * 2000L + 1000, "s$it.") }, engine = "llm")
		t.prioritize(20_500)
		t.run()
		// Split at the track end and at the translated s10.
		assertEquals(listOf(lines(10..17), lines(18..19), lines(0..7), lines(8..9)), calls)
		assertEquals(listOf(emptyList(), pairs(12..17), emptyList(), pairs(2..7)), befores)
		assertEquals((0 until 20).map { "S$it." }, texts(t))
	}

	@Test
	fun llmBatchLimitCheckedBeforeAdding() = runTest {
		val long = (0..8).joinToString("\n") { "- d$it." }
		val cues = (lines(0..6) + "- a.\n- b." + long + "c.").mapIndexed { i, s -> Cue(i * 2000L, i * 2000L + 1000, s) }
		track(cues, engine = "llm").run()
		assertEquals(listOf(lines(0..6), listOf("a.", "b."), (0..8).map { "d$it." }, listOf("c.")), calls)
		assertEquals(pairs(1..6), befores[1])
		assertEquals(pairs(2..6) + ("- a. - b." to "- A. - B."), befores[2])
	}

	@Test
	fun countMismatchFails() = runTest {
		assertFailsWith<IllegalStateException> { track(listOf(Cue(0, 1, "a."))) { _, _, _, _, _ -> emptyList() }.run() }
	}

	@Test
	fun cacheRoundTrip() = runTest {
		val dir = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "CueTranslatorTest-${System.nanoTime()}"
		FileSystem.SYSTEM.createDirectories(dir)
		try {
			val cache = FileCache("t", 1 shl 20, FileSystem.SYSTEM, dir)
			val cues = listOf(Cue(0, 1000, "- Hi."), Cue(2000, 3000, "one\ntwo."))
			track(cues, cache).run()
			calls.clear()
			val t = track(cues, cache)
			t.run()
			assertEquals(emptyList<List<String>>(), calls)
			assertEquals(listOf("- HI.", "ONE TWO."), texts(t))
		} finally {
			FileSystem.SYSTEM.deleteRecursively(dir)
		}
	}

	@Test
	fun cacheFailureIsBestEffort() = runTest {
		val file = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "CueTranslatorTest-${System.nanoTime()}"
		FileSystem.SYSTEM.write(file) {}
		try {
			// Under a regular file: every cache access fails.
			val cache = FileCache("t", 1 shl 20, FileSystem.SYSTEM, file / "c")
			val cues = listOf(Cue(0, 1000, "a."), Cue(2000, 3000, "b."))
			val t = track(cues, cache)
			t.run()
			assertEquals(listOf("A.", "B."), texts(t))
			// The failed store after a done batch keeps the failure of the next one.
			var n = 0
			val many = (0 until 40).map { Cue(it * 2000L, it * 2000L + 1000, "s$it.") }
			val e =
				assertFailsWith<IllegalStateException> {
					track(many, cache) { _, t, _, _, _ -> if (n++ == 0) t else error("boom") }.run()
				}
			assertEquals("boom", e.message)
		} finally {
			FileSystem.SYSTEM.delete(file)
		}
	}

	@Test
	fun completeSrtCached() = runTest {
		val dir = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "CueTranslatorTest-${System.nanoTime()}"
		FileSystem.SYSTEM.createDirectories(dir)
		try {
			val cache = FileCache("t", 1 shl 20, FileSystem.SYSTEM, dir, ".srt")
			val cues = listOf(Cue(0, 1000, "a."), Cue(2000, 3000, "b."))
			val first = track(cues, cache)
			assertNull(first.cachedCompletePath())
			val batches = mutableListOf<List<Cue>>()
			val p = first.run { batches += it }!!
			assertTrue(p.name.endsWith(".srt"))
			assertEquals(listOf("A.", "B."), batches.flatten().map { it.text })
			val srt = FileSystem.SYSTEM.read(p) { readUtf8() }
			assertTrue("A." in srt && "B." in srt && "-->" in srt, srt)
			calls.clear()
			val next = track(cues, cache)
			assertEquals(p, next.cachedCompletePath())
			assertEquals(p, next.run())
			assertEquals(emptyList<List<String>>(), calls)
		} finally {
			FileSystem.SYSTEM.deleteRecursively(dir)
		}
	}

	@Test
	fun noCacheNoPath() = runTest {
		val t = track(listOf(Cue(0, 1000, "a.")))
		assertNull(t.cachedCompletePath())
		assertNull(t.run())
	}
}
