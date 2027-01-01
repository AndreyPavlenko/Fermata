package me.aap.fermata.player.subtitles

import fermata.shared.generated.resources.Res
import me.aap.fermata.core.model.ModelFile
import me.aap.fermata.core.model.ModelManager
import me.aap.fermata.core.model.writeAtomically
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.global
import me.aap.fermata.player.Player

const val MIN_LOOKAHEAD = 3

/** Upper bound of the lookahead, seconds; owned by the native player. */
expect val MAX_LOOKAHEAD: Int

const val VAD_FILE_NAME = "ggml-silero-v6.2.0.bin"

const val DEFAULT_WHISPER_MODEL = "base-q6_k"

/** [sha256] verifies the download. */
data class WhisperModel(val name: String, val url: String, val size: String, val sha256: String) {
	val file = ModelFile(url, sha256)
}

val whisperModels = ModelManager("whisper")

private const val GG_MODELS = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main"
private const val AP_MODELS = "https://huggingface.co/AndreyPavlenko/whisper.cpp/resolve/main"

val WHISPER_MODELS: List<WhisperModel> =
	listOf(
		WhisperModel(
			"tiny-q5_1",
			"$GG_MODELS/ggml-tiny-q5_1.bin",
			"32.2 MB",
			"818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7"
		),
		WhisperModel(
			"tiny-q8_0",
			"$GG_MODELS/ggml-tiny-q8_0.bin",
			"43.5 MB",
			"c2085835d3f50733e2ff6e4b41ae8a2b8d8110461e18821b09a15c40c42d1cca"
		),
		WhisperModel(
			"tiny",
			"$GG_MODELS/ggml-tiny.bin",
			"77.7 MB",
			"be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21"
		),
		WhisperModel(
			"tiny.en-q5_1",
			"$GG_MODELS/ggml-tiny.en-q5_1.bin",
			"32.2 MB",
			"c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b"
		),
		WhisperModel(
			"tiny.en-q8_0",
			"$GG_MODELS/ggml-tiny.en-q8_0.bin",
			"43.6 MB",
			"5bc2b3860aa151a4c6e7bb095e1fcce7cf12c7b020ca08dcec0c6d018bb7dd94"
		),
		WhisperModel(
			"tiny.en",
			"$GG_MODELS/ggml-tiny.en.bin",
			"77.7 MB",
			"921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f"
		),
		WhisperModel(
			"base-q4_k",
			"$AP_MODELS/ggml-base-q4_k.bin",
			"46.5 MB",
			"9fd03d225ccbd11803addde7178063b57c6fd90a7f8b5b542ed5e12b40667cfc"
		),
		WhisperModel(
			"base-q5_k",
			"$AP_MODELS/ggml-base-q5_k.bin",
			"55.3 MB",
			"2db285f08d61a274b8cdce946b43e921be8180fad96ee40aa43edcc2ccc05d2b"
		),
		WhisperModel(
			"base-q5_1",
			"$GG_MODELS/ggml-base-q5_1.bin",
			"59.7 MB",
			"422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"
		),
		WhisperModel(
			"base-q6_k",
			"$AP_MODELS/ggml-base-q6_k.bin",
			"64.7 MB",
			"2b2ea725733a619dc390d28b71f602dabb1ab09b0cdef4e411626fac8bb4e685"
		),
		WhisperModel(
			"base-q8_0",
			"$GG_MODELS/ggml-base-q8_0.bin",
			"81.8 MB",
			"c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9"
		),
		WhisperModel(
			"base",
			"$GG_MODELS/ggml-base.bin",
			"148 MB",
			"60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe"
		),
		WhisperModel(
			"base.en-q5_1",
			"$GG_MODELS/ggml-base.en-q5_1.bin",
			"59.7 MB",
			"4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f"
		),
		WhisperModel(
			"base.en-q8_0",
			"$GG_MODELS/ggml-base.en-q8_0.bin",
			"81.8 MB",
			"a4d4a0768075e13cfd7e19df3ae2dbc4a68d37d36a7dad45e8410c9a34f8c87e"
		),
		WhisperModel(
			"base.en",
			"$GG_MODELS/ggml-base.en.bin",
			"148 MB",
			"a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002"
		),
		WhisperModel(
			"small-q4_k",
			"$AP_MODELS/ggml-small-q4_k.bin",
			"145 MB",
			"72f958dd68ec1b048d10f18ed10a365fc2322d4fd23a98a5bebedb41611d45c0"
		),
		WhisperModel(
			"small-q5_1",
			"$GG_MODELS/ggml-small-q5_1.bin",
			"190 MB",
			"ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
		),
		WhisperModel(
			"small-q8_0",
			"$GG_MODELS/ggml-small-q8_0.bin",
			"264 MB",
			"49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f"
		),
		WhisperModel(
			"small",
			"$GG_MODELS/ggml-small.bin",
			"488 MB",
			"1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b"
		),
		WhisperModel(
			"small.en-q5_1",
			"$GG_MODELS/ggml-small.en-q5_1.bin",
			"190 MB",
			"bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30"
		),
		WhisperModel(
			"small.en-q8_0",
			"$GG_MODELS/ggml-small.en-q8_0.bin",
			"264 MB",
			"67a179f608ea6114bd3fdb9060e762b588a3fb3bd00c4387971be4d177958067"
		),
		WhisperModel(
			"small.en",
			"$GG_MODELS/ggml-small.en.bin",
			"488 MB",
			"c6138d6d58ecc8322097e0f987c32f1be8bb0a18532a3f88f734d1bbf9c41e5d"
		),
		WhisperModel(
			"medium-q5_0",
			"$GG_MODELS/ggml-medium-q5_0.bin",
			"539 MB",
			"19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f"
		),
		WhisperModel(
			"medium-q8_0",
			"$GG_MODELS/ggml-medium-q8_0.bin",
			"823 MB",
			"42a1ffcbe4167d224232443396968db4d02d4e8e87e213d3ee2e03095dea6502"
		),
		WhisperModel(
			"medium",
			"$GG_MODELS/ggml-medium.bin",
			"1.53 GB",
			"6c14d5adee5f86394037b4e4e8b59f1673b6cee10e3cf0b11bbdbee79c156208"
		),
		WhisperModel(
			"medium.en-q5_0",
			"$GG_MODELS/ggml-medium.en-q5_0.bin",
			"539 MB",
			"76733e26ad8fe1c7a5bf7531a9d41917b2adc0f20f2e4f5531688a8c6cd88eb0"
		),
		WhisperModel(
			"medium.en-q8_0",
			"$GG_MODELS/ggml-medium.en-q8_0.bin",
			"823 MB",
			"43fa2cd084de5a04399a896a9a7a786064e221365c01700cea4666005218f11c"
		),
		WhisperModel(
			"medium.en",
			"$GG_MODELS/ggml-medium.en.bin",
			"1.53 GB",
			"cc37e93478338ec7700281a7ac30a10128929eb8f427dda2e865faa8f6da4356"
		),
		WhisperModel(
			"large-v3-turbo-q5_0",
			"$GG_MODELS/ggml-large-v3-turbo-q5_0.bin",
			"574 MB",
			"394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2"
		),
		WhisperModel(
			"large-v3-turbo-q8_0",
			"$GG_MODELS/ggml-large-v3-turbo-q8_0.bin",
			"874 MB",
			"317eb69c11673c9de1e1f0d459b253999804ec71ac4c23c17ecf5fbe24e259a1"
		),
		WhisperModel(
			"large-v3-turbo",
			"$GG_MODELS/ggml-large-v3-turbo.bin",
			"1.62 GB",
			"1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69"
		)
	)

/** The model named by [s]; unknown names fall back to [DEFAULT_WHISPER_MODEL]. */
fun whisperModel(s: Setting<String>): WhisperModel =
	WHISPER_MODELS.firstOrNull { it.name == s.global } ?: WHISPER_MODELS.first { it.name == DEFAULT_WHISPER_MODEL }

val selectedWhisperModel: WhisperModel get() = whisperModel(WhisperModelName)

/** Whisper language codes for the picker, `auto` first. */
expect val WHISPER_LANGUAGES: List<String>

/** Explicit call arg > the only pref; `auto` lets the player follow the audio track language. */
internal fun resolveWhisperLang(explicit: String, prefs: List<String>): String = when {
	explicit.isNotBlank() -> explicit
	prefs.size == 1 -> prefs[0]
	else -> "auto"
}

/** Platform display name for a whisper language [code]. */
expect fun languageDisplayName(code: String): String

/** ISO 639-1 equivalent of a three-letter alias, or empty if unknown. */
internal expect fun iso639Alias(code: String): String

/** ISO 639-1 language of a BCP 47 or ISO 639-2 [tag], or empty if unknown. */
internal fun iso639(tag: String): String = tag
	.substringBefore('-')
	.substringBefore('_')
	.lowercase()
	.takeIf { it.length in 2..3 && it.all { c -> c in 'a'..'z' } }
	?.let { if (it.length == 2) it else iso639Alias(it) }
	.orEmpty()

suspend fun ensureWhisperModel(model: WhisperModel, onProgress: (Int) -> Unit): String =
	whisperModels.ensure(model.file, onProgress).toString()

/** Extracts the bundled Silero VAD model to the [whisperModels] dir on first use, returns its path. */
suspend fun ensureVadModel(): String {
	val dest = whisperModels.dir / VAD_FILE_NAME
	val fs = getPlatform().fileSystem
	if (!fs.exists(dest)) {
		fs.createDirectories(whisperModels.dir)
		val bytes = Res.readBytes("files/$VAD_FILE_NAME")
		writeAtomically(dest) { it.write(bytes) }
	}
	return dest.toString()
}

/** [lang] empty means the only one of [langs]; [lookahead] is in seconds. */
suspend fun Player.generateWhisperSubtitles(
	lang: String,
	langs: List<String>,
	lookahead: Int,
	onProgress: (Int) -> Unit = {}
) {
	val engine = subtitleEngine(SubtitleEngine.global)
	val language = subtitleLanguage(resolveWhisperLang(lang, langs.activeSubtitlePrefs(engine)), engine)
	generateSubtitles(
		ensureSubtitleModel(engine, onProgress),
		ensureVadModel(),
		language,
		engine == ENGINE_WHISPER && WhisperGpu.global,
		lookahead.coerceAtLeast(MIN_LOOKAHEAD) * 1000
	)
}
