package me.aap.fermata.addons.felex.data

import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import me.aap.fermata.addons.felex.data.dict.BatchType
import me.aap.fermata.addons.felex.data.dict.Dict
import me.aap.fermata.addons.felex.data.dict.DictInfo
import me.aap.fermata.addons.felex.data.dict.parseWords
import okio.Buffer

class FelexDictTest {
	private val example = File("src/commonMain/composeResources/files/felex/Example.fxd").readText()

	@Test
	fun parseExample() {
		val info = assertNotNull(DictInfo.parse(example.lineSequence()))
		assertEquals("Example", info.name)
		assertEquals("de-DE", info.sourceLang)
		assertEquals("en-US", info.targetLang)
		assertEquals(listOf("Nächste", "Ich weiß nicht", "Next", "I don't know"), info.skipPhrases)
		assertEquals(BatchType.Mixed, info.batchType)
		assertEquals(DictInfo.BATCH_SIZE, info.batchSize)
		assertEquals("Example (DE-EN)", info.toString())

		val words = parseWords(example.lineSequence())
		assertEquals(listOf("Geld", "Preis", "Sein", "Ware"), words.map { it.word })
		val geld = words[0]
		assertEquals("[das] Geld", geld.raw)
		assertEquals("das Geld", geld.expr)
		assertEquals("Money", geld.translations.single().text)
		val ex =
			geld.translations
				.single()
				.examples
				.single()
		assertEquals("Ich bin Student und habe nicht viel Geld", ex.text)
		assertEquals("I'm a student and don't have much money", ex.translation)
		assertEquals(
			6,
			words[2]
				.translations
				.single()
				.examples.size
		)
		assertEquals("Sein", words[2].expr)
	}

	@Test
	fun matcher() {
		val de = DictInfo("d", "de", "en", ackPhrases = listOf("Ich weiß"), charMap = mapOf('x' to "ks"))
		assertTrue(de.matches("Straße", "strasse"))
		assertTrue(de.matches("strasse", "STRAßE"))
		assertTrue(de.matches("I'm, a (student)!", "im a student"))
		assertTrue(de.matches("Box", "boks"))
		assertFalse(de.matches("Geld", "Gold"))
		assertFalse(de.matches("Geld", "Geldx"))
		assertTrue(de.isAck("ich weiss"))
		val fr = DictInfo("f", "fr-FR", "en", skipPhrases = listOf("Passer"))
		assertTrue(fr.matches("Élève", "eleve"))
		assertTrue(fr.matches("garçon", "garcon"))
		assertTrue(fr.isSkip("passer"))
		assertFalse(fr.matches("ñ", "n"))
	}

	@Test
	fun cacheRoundTripAndCompaction() {
		val words = parseWords(example.lineSequence())
		words[0].dirProgress = 30
		words[0].revProgress = 10
		words[3].revProgress = 100
		val data = Dict.writeCache(words)
		val b = Buffer().write(data)
		assertEquals(4, b.readInt())
		assertEquals(30, b.readInt())
		assertEquals(110, b.readInt())
		assertEquals(36 + "Geld".length + 3 + "Ware".length + 3, data.size)

		val fresh = parseWords(example.lineSequence())
		assertFalse(Dict.readCache(data, fresh))
		assertEquals(listOf(30, 0, 0, 0), fresh.map { it.dirProgress })
		assertEquals(listOf(10, 0, 0, 100), fresh.map { it.revProgress })

		// A removed word and a truncated entry make the cache stale; the rewrite drops them.
		val fewer = parseWords(example.lineSequence()).drop(1)
		assertTrue(Dict.readCache(data + "Lost".encodeToByteArray(), fewer))
		assertEquals(100, fewer.last().revProgress)
		assertEquals(36 + "Ware".length + 3, Dict.writeCache(fewer).size)
		assertTrue(Dict.readCache(ByteArray(10), fewer))
	}

	@Test
	fun batches() {
		val words = parseWords(example.lineSequence())
		words.forEachIndexed { i, w -> w.dirProgress = 40 - i * 10 }
		assertEquals(listOf("Ware", "Sein"), leastProgress(words, 2) { it.dirProgress }.map { it.word })
		assertEquals(words, leastProgress(words, 10) { it.dirProgress })
		val rnd = shuffledLeastProgress(words, 2, { it.dirProgress }, Random(1))
		assertEquals(setOf("Ware", "Sein"), rnd.map { it.word }.toSet())
		assertEquals(words.toSet(), shuffledLeastProgress(words, 10, { it.dirProgress }, Random(1)).toSet())
	}
}
