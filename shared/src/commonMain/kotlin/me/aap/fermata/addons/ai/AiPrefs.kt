package me.aap.fermata.addons.ai

import me.aap.fermata.core.model.ModelFile
import me.aap.fermata.core.model.ModelManager
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.prefs.setting
import me.aap.fermata.core.secrets.adopt
import me.aap.fermata.core.secrets.secrets

/** [sha256] verifies the download; [id] is stored in [AiPrefs.model]. */
class LlmModel(val id: String, val name: String, val url: String, val size: String, val sha256: String) {
	val file = ModelFile(url, sha256)
}

val llmModels = ModelManager("llm")

private const val UNSLOTH = "https://huggingface.co/unsloth"

val LLM_MODELS: List<LlmModel> =
	listOf(
		LlmModel(
			"qwen3.5-0.8b-q4_0",
			"Qwen3.5 0.8B Q4_0",
			"$UNSLOTH/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_0.gguf",
			"507 MB",
			"444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c"
		),
		LlmModel(
			"qwen3.5-2b-q4_0",
			"Qwen3.5 2B Q4_0",
			"$UNSLOTH/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_0.gguf",
			"1.21 GB",
			"cd70221bebaee0503e0f6717e174250cd7825aa88438b3aabec9ad55731d9bb1"
		),
		LlmModel(
			"qwen3.5-0.8b-q4_k_m",
			"Qwen3.5 0.8B",
			"$UNSLOTH/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
			"533 MB",
			"bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517"
		),
		LlmModel(
			"lfm2.5-1.2b-q4_k_m",
			"LFM2.5 1.2B",
			"https://huggingface.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF/resolve/main/LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
			"731 MB",
			"b1b3de114215d9507409a662a501a631095a479a419584e8a2ded6304b19b4f5"
		),
		LlmModel(
			"qwen3.5-2b-q4_k_m",
			"Qwen3.5 2B",
			"$UNSLOTH/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
			"1.28 GB",
			"aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"
		),
		LlmModel(
			"qwen3.5-4b-q4_k_m",
			"Qwen3.5 4B",
			"$UNSLOTH/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
			"2.74 GB",
			"00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4"
		),
		LlmModel(
			"qwen3.5-9b-q4_k_m",
			"Qwen3.5 9B",
			"$UNSLOTH/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q4_K_M.gguf",
			"5.68 GB",
			"03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8"
		)
	)

const val PROVIDER_LOCAL = "local"
const val PROVIDER_GEMINI = "gemini"
val AI_PROVIDERS = listOf(PROVIDER_LOCAL, PROVIDER_GEMINI)

val GEMINI_MODELS = listOf("gemini-flash-latest", "gemini-flash-lite-latest", "gemini-pro-latest")

object AiPrefs {
	private val android = getPlatform().isAndroid

	/** The default GGUF model, also used for a [model] id not in [LLM_MODELS]. */
	internal val gguf = if (android) "qwen3.5-2b-q4_0" else "qwen3.5-4b-q4_k_m"
	val provider = setting("ai.provider", PROVIDER_LOCAL, Level.Global)
	val model = setting("ai.model", gguf, Level.Global)
	private const val GEMINI_KEY = "ai.gemini.key"
	var geminiKey: String
		get() = secrets[GEMINI_KEY] ?: ""
		set(value) {
			secrets[GEMINI_KEY] = value
		}
	val geminiModel = setting("ai.gemini.model", GEMINI_MODELS[0], Level.Global)
	val gpu = setting("ai.gpu", !android, Level.Global)
	val contextSize = setting("ai.contextSize", if (android) 8192 else 16384, Level.Global)

	/** Tenths. */
	val temperature = setting("ai.temperature", 7, Level.Global)
	val maxTokens = setting("ai.maxTokens", 1024, Level.Global)
	val thinking = setting("ai.thinking", false, Level.Global)

	/** BCP-47 tag of the voice assistant; empty means the speech recognition language setting, else the system one. */
	val voiceLanguage = setting("ai.voiceLanguage", "", Level.Global)

	/** User instructions appended to the built-in system prompt. */
	val instructions = setting("ai.instructions", "", Level.Global)

	init {
		// Migrates the plaintext key of the older versions.
		appPrefs.get(GEMINI_KEY) { it }?.let { k ->
			if (secrets.adopt(GEMINI_KEY, k)) appPrefs.set<String>(GEMINI_KEY, null) { it }
		}
	}
}

fun llmModel(id: String): LlmModel = LLM_MODELS.find { it.id == id } ?: LLM_MODELS.first { it.id == AiPrefs.gguf }
