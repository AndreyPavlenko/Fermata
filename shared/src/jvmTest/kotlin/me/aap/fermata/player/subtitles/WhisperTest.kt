package me.aap.fermata.player.subtitles

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.BuildConfig
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.test.installTestPlatform

class WhisperTest {
	@Test
	fun parakeetManifestAndLanguages() {
		installTestPlatform()
		assertEquals(ENGINE_WHISPER, SubtitleEngine.default)
		assertEquals(ENGINE_WHISPER, subtitleEngine("invalid"))
		assertEquals(if (BuildConfig.PARAKEET) ENGINE_PARAKEET else ENGINE_WHISPER, subtitleEngine(ENGINE_PARAKEET))
		assertEquals(26, PARAKEET_LANGUAGES.distinct().size)
		assertEquals("auto", PARAKEET_LANGUAGES.first())
		assertEquals(listOf("de", "mt"), listOf("ja", "de", "mt").activeSubtitlePrefs(ENGINE_PARAKEET))
		assertEquals("auto", subtitleLanguage("zh", ENGINE_PARAKEET))
		assertEquals("zh", subtitleLanguage("zh", ENGINE_WHISPER))
		assertEquals(666_664_971L, PARAKEET_FILES.sumOf { it.size })
		assertEquals(
			listOf("nemo128.onnx", "encoder-model.int8.onnx", "decoder_joint-model.int8.onnx", "vocab.txt"),
			PARAKEET_FILES.map { it.name }
		)
		assertTrue(PARAKEET_FILES.all { it.sha256.matches(Regex("[0-9a-f]{64}")) && "/resolve/main/" !in it.url })
	}

	@Test
	fun unusedModelsRespectBothConsumers() {
		val sub = WHISPER_MODELS.first()
		val mic = WHISPER_MODELS.last()
		for (engine in ASR_ENGINES) {
			for (provider in listOf(ENGINE_WHISPER, ENGINE_PARAKEET, "android", null)) {
				val (whisper, parakeet) = usedAsrModelFiles(engine, provider, sub, mic)
				assertEquals(engine == ENGINE_WHISPER, sub.file in whisper)
				assertEquals(provider == ENGINE_WHISPER, mic.file in whisper)
				val used = ENGINE_PARAKEET in listOf(engine, provider)
				assertEquals(if (used) PARAKEET_FILES else emptyList(), parakeet)
			}
		}
	}

	@Test
	fun languageResolutionOrder() {
		assertEquals("fr", resolveWhisperLang("fr", listOf("de")))
		assertEquals("auto", resolveWhisperLang("auto", listOf("de")))
		assertEquals("de", resolveWhisperLang("", listOf("de")))
		assertEquals("auto", resolveWhisperLang("", listOf("de", "fr")))
		assertEquals("auto", resolveWhisperLang("", emptyList()))
	}

	@Test
	fun modelsDefaultAndUrls() {
		assertEquals(WHISPER_MODELS.map { it.name }.toSet().size, WHISPER_MODELS.size)
		assertTrue(WHISPER_MODELS.any { it.name == "medium.en" && it.url.endsWith("/ggml-medium.en.bin") })
		assertTrue(WHISPER_MODELS.any { it.name == DEFAULT_WHISPER_MODEL })
	}

	@Test
	fun modelFallsBackToDefault() {
		installTestPlatform()
		try {
			appPrefs.set(SttWhisperModel.key, "medium.en") { it }
			assertEquals("medium.en", whisperModel(SttWhisperModel).name)
			appPrefs.set(SttWhisperModel.key, "unknown") { it }
			assertEquals(DEFAULT_WHISPER_MODEL, whisperModel(SttWhisperModel).name)
		} finally {
			appPrefs.set<String>(SttWhisperModel.key, null) { it }
		}
	}
}
