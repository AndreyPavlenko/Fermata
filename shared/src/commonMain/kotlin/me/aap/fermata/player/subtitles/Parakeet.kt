package me.aap.fermata.player.subtitles

import me.aap.fermata.BuildConfig
import me.aap.fermata.core.model.ModelFile
import me.aap.fermata.core.model.ModelManager
import me.aap.fermata.core.prefs.global

const val ENGINE_WHISPER = "whisper"
const val ENGINE_PARAKEET = "parakeet"
val ASR_ENGINES = listOfNotNull(ENGINE_WHISPER, ENGINE_PARAKEET.takeIf { BuildConfig.PARAKEET })

fun asrEngineName(id: String) = if (id == ENGINE_PARAKEET) "Parakeet" else "Whisper"

val PARAKEET_LANGUAGES =
	listOf(
		"auto", "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hr", "hu",
		"it", "lt", "lv", "mt", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "uk"
	)

fun activeSubtitleLanguages(engine: String): List<String> =
	if (engine == ENGINE_PARAKEET) PARAKEET_LANGUAGES else WHISPER_LANGUAGES

internal fun List<String>.activeSubtitlePrefs(engine: String = subtitleEngine(SubtitleEngine.global)): List<String> =
	if (engine == ENGINE_PARAKEET) filter { it != "auto" && it in activeSubtitleLanguages(engine) } else this

internal fun subtitleEngine(id: String) = if (id in ASR_ENGINES) id else ENGINE_WHISPER

internal fun subtitleLanguage(lang: String, engine: String): String =
	if (engine == ENGINE_PARAKEET && lang !in PARAKEET_LANGUAGES) "auto" else lang

val parakeetModels = ModelManager("parakeet")

// NVIDIA parakeet-tdt-0.6b-v3 (CC BY 4.0), int8 ONNX export by istupakov (Apache-2.0).
private const val REPO =
	"https://huggingface.co/istupakov/parakeet-tdt-0.6b-v3-onnx/resolve/12905fe4f1766394867ef901b8ef4673a1f4fe2b"

val PARAKEET_FILES =
	listOf(
		ModelFile("$REPO/nemo128.onnx", "52a876971ab68a567d3654ae5790234601146ca2808381204e00fdc5b99a3c07", 138778),
		ModelFile(
			"$REPO/encoder-model.int8.onnx",
			"e8d4ad9e39f32d3fa75d7b688bd125fb9e4e471f84ef633254d8407982c80642",
			636386400
		),
		ModelFile(
			"$REPO/decoder_joint-model.int8.onnx",
			"f47653b884df8e3ff8fb8153140398c2e3cbc76ef90d1265e2051041e6822c2c",
			30045854
		),
		ModelFile("$REPO/vocab.txt", "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d", 93939)
	)

suspend fun ensureParakeetModel(onProgress: (Int) -> Unit = {}): String {
	parakeetModels.ensure(PARAKEET_FILES, onProgress)
	return parakeetModels.dir.toString()
}

internal suspend fun ensureSubtitleModel(engine: String, onProgress: (Int) -> Unit) = when (engine) {
	ENGINE_PARAKEET -> ensureParakeetModel(onProgress)
	else -> ensureWhisperModel(selectedWhisperModel, onProgress)
}

internal fun usedAsrModelFiles(
	subtitleEngine: String,
	sttProviderId: String?,
	whisperSubModel: WhisperModel,
	whisperSttModel: WhisperModel
): Pair<List<ModelFile>, List<ModelFile>> {
	val whisper = buildList {
		if (subtitleEngine != ENGINE_PARAKEET) add(whisperSubModel.file)
		if (sttProviderId == ENGINE_WHISPER && whisperSttModel.file !in this) add(whisperSttModel.file)
	}
	return whisper to
		if (subtitleEngine == ENGINE_PARAKEET || sttProviderId == ENGINE_PARAKEET) PARAKEET_FILES else emptyList()
}
