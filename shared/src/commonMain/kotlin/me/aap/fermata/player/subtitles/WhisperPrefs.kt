package me.aap.fermata.player.subtitles

import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.prefs.setting

val AutoSubtitles = setting("autoSubtitles", false, Level.Media)
val AutoTranslate = setting("autoTranslate", false, Level.Media)

/** The automatic translation target; empty = [defaultTranslateLang]. */
val TranslateLang = setting("translateLang", "", Level.Media)

/** The translation source language picked as unknown, empty = none. */
val TranslateSrcLang = setting("translateSrcLang", "", Level.Item)

/** The recognition language picked by Generate, empty = default. */
val GenerateLang = setting("generateLang", "", Level.Item)

/** Recognition languages offered by Generate; empty = the audio track language or auto-detect. */
val SubtitlesLangs =
	Setting(
		"subtitlesLangs",
		listOfNotNull(appPrefs.get("subtitlesLang") { it }?.takeIf { it != "auto" }),
		Codec.stringList
	)

/** Seconds of audio the transcription runs ahead of playback; a sentence longer than about this minus 4 s is split. */
val SubtitlesLookahead = setting("subtitlesLookahead", 20)
val SubtitleEngine = setting("subtitleEngine", ENGINE_WHISPER, Level.Global)
val WhisperModelName = setting("whisperModel", DEFAULT_WHISPER_MODEL, Level.Global)
val SttWhisperModel = setting("sttWhisperModel", DEFAULT_WHISPER_MODEL, Level.Global)
val WhisperGpu = setting("whisperGpu", !getPlatform().isAndroid, Level.Global)
val TranslatorGpu = setting("translatorGpu", !getPlatform().isAndroid, Level.Global)

/** Translation languages offered by Translate; empty = the system language. */
var translateLangs by appPrefs(emptyList(), Codec.stringList)
var translator by appPrefs(DEFAULT_TRANSLATOR)

fun defaultTranslateLang() = translateLangs.firstOrNull() ?: systemLanguage()
