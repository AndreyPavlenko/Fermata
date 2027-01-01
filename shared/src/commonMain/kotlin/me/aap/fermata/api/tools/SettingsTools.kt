package me.aap.fermata.api.tools

import kotlinx.serialization.Serializable
import me.aap.fermata.BuildConfig
import me.aap.fermata.api.ApiException
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.notFound
import me.aap.fermata.api.tool
import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.core.service.PiperPrefs
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.player.AudioLang
import me.aap.fermata.player.AudioSelector
import me.aap.fermata.player.CastMaxHeight
import me.aap.fermata.player.CastMaxHeights
import me.aap.fermata.player.CastPass4k
import me.aap.fermata.player.CastPassHevc
import me.aap.fermata.player.CastSubtitleScale
import me.aap.fermata.player.CastSubtitleScales
import me.aap.fermata.player.SubLang
import me.aap.fermata.player.SubSelector
import me.aap.fermata.player.SubtitleScale
import me.aap.fermata.player.SubtitleScales
import me.aap.fermata.player.subtitles.ASR_ENGINES
import me.aap.fermata.player.subtitles.AutoSubtitles
import me.aap.fermata.player.subtitles.AutoTranslate
import me.aap.fermata.player.subtitles.MAX_LOOKAHEAD
import me.aap.fermata.player.subtitles.MIN_LOOKAHEAD
import me.aap.fermata.player.subtitles.SubtitleEngine
import me.aap.fermata.player.subtitles.SubtitlesLookahead
import me.aap.fermata.player.subtitles.TranslateLang

private data class Exposed(
	val setting: Setting<*>,
	val description: String,
	/** The allowed values of a [setting] offered by a dropdown. */
	val values: List<Any>? = null,
	/** The allowed values of an Int [setting]; a function: [MAX_LOOKAHEAD] is native. */
	val range: (() -> IntRange)? = null
)

private val exposed =
	listOfNotNull(
		Exposed(
			AudioSelector,
			"Automatic audio track selector: one case-insensitive regex per line, first matching line wins, matched against \"<lang> <title> (<codec>)\"."
		),
		Exposed(AudioLang, "Preferred audio track language."),
		Exposed(
			SubSelector,
			"Automatic subtitle track selector: one case-insensitive regex per line, first matching line wins, matched against \"<lang> <title>\"."
		),
		Exposed(SubLang, "Preferred subtitles language."),
		Exposed(SubtitleScale, "Subtitle size, percent of the default.", values = SubtitleScales),
		Exposed(AutoSubtitles, "Generate subtitles automatically on playback start; per media, inherited by children."),
		Exposed(
			AutoTranslate,
			"Translate generated subtitles automatically on playback start; per media, inherited by children."
		),
		Exposed(TranslateLang, "Automatic translation target language, empty for the default."),
		Exposed(SubtitleEngine, "Subtitle recognition engine.", values = ASR_ENGINES).takeIf { ASR_ENGINES.size > 1 },
		Exposed(SubtitlesLookahead, "Seconds of audio transcribed ahead of playback.") { MIN_LOOKAHEAD..MAX_LOOKAHEAD },
		Exposed(SpeechToText.language, "Speech recognition language, empty for the system one."),
		Exposed(PiperPrefs.speed, "Speech speed in percent.") { 50..200 }.takeIf { BuildConfig.PIPER },
		Exposed(CastPassHevc, "Cast: pass HEVC video through instead of transcoding."),
		Exposed(CastPass4k, "Cast: pass 4K video through instead of transcoding."),
		Exposed(CastMaxHeight, "Cast: transcoding downscales video to this height.", values = CastMaxHeights),
		Exposed(CastSubtitleScale, "Cast: subtitle size, percent of the default.", values = CastSubtitleScales)
	).associateBy { it.setting.key }

@Serializable
private class SettingInfo(
	val name: String,
	val description: String,
	val value: String,
	val default: String,
	val perMedia: Boolean
)

@Serializable
private class SettingValue(val value: String, val inherited: Boolean? = null)

@Serializable
private class TargetArgs(
	@Doc("Setting name from settings_list.") val name: String,
	@Doc("Media id to read or change its own value; omit for the global value.") val mediaId: String? = null
)

@Serializable
private class SetArgs(
	@Doc("Setting name from settings_list.") val name: String,
	@Doc("New value as text in the format of the default shown by settings_list, e.g. true, 80 or en.") val value: String,
	@Doc("Media id to set its own value; omit for the global value.") val mediaId: String? = null
)

fun settingsTools(): List<Tool<*, *>> = listOf(
	tool<Unit, List<SettingInfo>>(
		"settings_list",
		"List the app settings with their values and defaults.",
		readOnly = true
	) {
		exposed.values.map { (s, d, v, r) ->
			val desc = (r?.invoke()?.let { "${it.first}-${it.last}" } ?: v?.joinToString(", "))?.let { "$d $it." } ?: d
			SettingInfo(s.key, desc, s.valueText(null), s.defaultText(), s.level != Level.Global)
		}
	},
	tool<TargetArgs, SettingValue>(
		"settings_get",
		"Get an app setting value, effective for a media if mediaId is given.",
		readOnly = true
	) { a ->
		val s = find(a.name).setting
		val m = target(s, a.mediaId)
		SettingValue(s.valueText(m), m?.let { MediaPrefs.own(it, s) == null })
	},
	tool<SetArgs, Unit>("settings_set", "Set an app setting, for a media if mediaId is given.") { a ->
		val (s, _, v, r) = find(a.name)
		s.write(target(s, a.mediaId), a.value, r?.invoke(), v)
	},
	tool<TargetArgs, Unit>(
		"settings_reset",
		"Reset an app setting to its default; for a media, drop its own value so it inherits again."
	) { a ->
		val s = find(a.name).setting
		MediaPrefs.reset(target(s, a.mediaId), s)
	}
)

private fun find(name: String) = exposed[name] ?: notFound("setting $name")

private suspend fun target(s: Setting<*>, mediaId: String?): Media? {
	if (mediaId == null) {
		if (s.level == Level.Media) throw ApiException(ApiException.Code.BadArgs, "${s.key} is per media, mediaId required")
		return null
	}
	if (s.level == Level.Global) throw ApiException(ApiException.Code.BadArgs, "${s.key} is global, mediaId not allowed")
	return MediaLib.get(mediaId) ?: notFound("media $mediaId")
}

private fun <T> Setting<T>.valueText(m: Media?) = codec.encode(MediaPrefs[m, this])

private fun <T> Setting<T>.defaultText() = codec.encode(default)

private fun <T> Setting<T>.write(m: Media?, text: String, range: IntRange?, values: List<Any>?) {
	// Codec.bool reads anything but "true" as false: an LLM typo must not silently disable a setting.
	val v =
		runCatching { codec.decode(text) }
			.getOrNull()
			?.takeIf {
				(range == null || it as Int in range) && (values == null || it in values) &&
					(it !is Boolean || text.lowercase().toBooleanStrictOrNull() != null)
			} ?: run {
			val expected =
				range?.let { "${it.first}-${it.last}" } ?: values?.joinToString(", ", "one of ")
					?: "like ${codec.encode(default)}"
			throw ApiException(ApiException.Code.BadArgs, "Invalid value for $key, expected $expected")
		}
	MediaPrefs.set(m, this, v)
}
