package me.aap.fermata.core.service

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.test.installTestPlatform

class SpeechToTextTest {
	private val key = SpeechToText.language.key

	@BeforeTest
	fun setUp() = installTestPlatform()

	@AfterTest
	fun tearDown() = appPrefs.set<String>(key, null) { it }

	@Test
	fun localePrecedence() {
		assertNull(sttLocale(null))
		appPrefs.set(key, "de") { it }
		assertEquals("de", sttLocale(null))
		assertEquals("fr", sttLocale("fr"))
	}

	@Test
	fun endpointedPreservesReady() = runBlocking {
		val results = listOf(SpeechToText.Result.Ready, SpeechToText.Result.Final(listOf("word")))
		assertEquals(results, results.asFlow().endpointed(1.seconds, 1.seconds, 1.seconds).toList())
	}
}
