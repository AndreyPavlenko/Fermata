package me.aap.fermata.player.subtitles

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest
import me.aap.fermata.test.installTestPlatform

class TranslateTest {
	private val zle = mapOf("ru" to ">>rus<<", "uk" to ">>ukr<<")
	private val models =
		listOf("de-en", "de-zle", "en-zle", "fr-en", "fr-de", "ru-en").associateWith {
			TranslationModel(it, "", "", emptyList(), if (it.endsWith("-zle")) zle else emptyMap())
		}

	@BeforeTest
	fun setUp() = installTestPlatform()

	private fun route(src: String, tgt: String) = translationRoute(models, src, tgt).map { "${it.model.pair}${it.prefix}" }

	@Test
	fun directOrPivotThroughEnglish() {
		assertEquals(listOf("fr-de"), route("fr", "de"))
		assertEquals(listOf("de-zle>>rus<<"), route("de", "ru"))
		assertEquals(listOf("fr-en", "en-zle>>rus<<"), route("fr", "ru"))
		assertEquals(listOf("en-zle>>ukr<<"), route("en", "uk"))
		assertEquals(listOf("de-en"), route("de", "en"))
		assertEquals(emptyList(), route("ru", "de"))
		assertEquals(emptyList(), route("en", "be"))
	}

	@Test
	fun llmRejectsUnsupportedTargetWithoutDownload() = runTest {
		// A download reports its progress from 0 on.
		assertFalse(ensureTranslationModels(translatorEngine(), "en", "la") { error("Downloading") })
	}

	@Test
	fun unknownTranslatorMeansDefault() {
		try {
			translator = "unknown"
			assertEquals(DEFAULT_TRANSLATOR, translatorEngine().id)
		} finally {
			translator = DEFAULT_TRANSLATOR
		}
	}
}
