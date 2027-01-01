package me.aap.fermata.player.subtitles

import java.util.Locale
import me.aap.fermata.player.GstPlayer

actual val WHISPER_LANGUAGES: List<String> by lazy {
	try {
		GstPlayer.nativeWhisperLanguages().asList()
	} catch (_: LinkageError) {
		emptyList()
	}
}

actual val MAX_LOOKAHEAD: Int by lazy {
	try {
		GstPlayer.nativeMaxLookahead()
	} catch (_: LinkageError) {
		MIN_LOOKAHEAD
	}
}

actual fun languageDisplayName(code: String): String =
	Locale.forLanguageTag(if (code == "jw") "jv" else code).displayLanguage.ifEmpty { code }

internal actual fun iso639Alias(code: String): String = try {
	GstPlayer.nativeIso639Alias(code)
} catch (_: LinkageError) {
	""
}
