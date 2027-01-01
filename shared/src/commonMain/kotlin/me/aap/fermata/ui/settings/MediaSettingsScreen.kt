package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_sub_off
import fermata.shared.generated.resources.player_sub_translate
import fermata.shared.generated.resources.settings_audio
import fermata.shared.generated.resources.settings_audio_lang
import fermata.shared.generated.resources.settings_audio_selector
import fermata.shared.generated.resources.settings_audio_selector_note
import fermata.shared.generated.resources.settings_none
import fermata.shared.generated.resources.settings_saved_audio
import fermata.shared.generated.resources.settings_scope_item
import fermata.shared.generated.resources.settings_scope_tree
import fermata.shared.generated.resources.settings_shuffle
import fermata.shared.generated.resources.settings_subtitles
import fermata.shared.generated.resources.settings_track_generated
import fermata.shared.generated.resources.settings_video_scale
import me.aap.fermata.core.prefs.Setting
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Shuffle
import me.aap.fermata.nav.MediaSettingsPage
import me.aap.fermata.nav.MediaSettingsRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.player.AudioLang
import me.aap.fermata.player.AudioSelector
import me.aap.fermata.player.AudioTrackPref
import me.aap.fermata.player.TrackRef
import me.aap.fermata.player.VideoScale
import me.aap.fermata.player.VideoScalePref
import me.aap.fermata.player.selectorPatterns
import me.aap.fermata.player.subtitles.WHISPER_LANGUAGES
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.Scoped
import me.aap.fermata.ui.component.SettingDropdown
import me.aap.fermata.ui.component.SettingSwitch
import me.aap.fermata.ui.component.SettingText
import me.aap.fermata.ui.component.ValueText
import me.aap.fermata.ui.component.rememberMedia
import me.aap.fermata.ui.player.label
import org.jetbrains.compose.resources.stringResource

/** The settings [page] of media [id]; the pages are the global screens with the media-only rows. */
@Composable
fun MediaSettingsScreen(id: String, page: MediaSettingsPage, onOpen: (Route) -> Unit, onNavigateBack: () -> Unit) {
	val m = rememberMedia(id) ?: return PreferenceScreen("", onNavigateBack) {}
	val open = { p: MediaSettingsPage -> onOpen(MediaSettingsRoute(id, p)) }
	when (page) {
		MediaSettingsPage.Main -> {
			PreferenceScreen(m.name, onNavigateBack) {
				ScopeNote(m)
				// A TV channel is both.
				if (m is Browsable && m !is Playable) {
					SettingSwitch(Shuffle, m, Icons.Filled.Shuffle, stringResource(Res.string.settings_shuffle))
				}
				AudioTrackSettings(m)
				VideoScaleDropdown(m)
				if (m is Playable) {
					SavedTrack(AudioTrackPref, m, Icons.Filled.Audiotrack, stringResource(Res.string.settings_saved_audio))
				}
				LinkPreferenceRow(Icons.Filled.Subtitles, stringResource(Res.string.settings_subtitles)) {
					open(MediaSettingsPage.Subtitles)
				}
			}
		}

		MediaSettingsPage.Subtitles -> {
			SubtitlesScreen(
				m,
				{ open(MediaSettingsPage.Generator) },
				{ open(MediaSettingsPage.Translator) },
				onNavigateBack
			)
		}

		MediaSettingsPage.Generator -> {
			GeneratorScreen(m, onNavigateBack)
		}

		MediaSettingsPage.Translator -> {
			TranslatorScreen(m, onNavigateBack)
		}
	}
}

@Composable
internal fun ScopeNote(m: Media) = PreferenceNote(
	stringResource(if (m is Browsable) Res.string.settings_scope_tree else Res.string.settings_scope_item, m.name)
)

@Composable
internal fun AudioScreen(onNavigateBack: () -> Unit) =
	PreferenceScreen(stringResource(Res.string.settings_audio), onNavigateBack) { AudioTrackSettings(null) }

@Composable
private fun AudioTrackSettings(m: Media?) {
	SettingText(
		AudioSelector,
		m,
		Icons.Filled.Audiotrack,
		stringResource(Res.string.settings_audio_selector),
		minLines = 3,
		isError = { selectorPatterns(it).any { p -> p == null } }
	)
	PreferenceNote(stringResource(Res.string.settings_audio_selector_note))
	LanguageDropdown(AudioLang, m, Icons.Filled.Hearing, stringResource(Res.string.settings_audio_lang))
}

/** A language choice of [s], "" = none. */
@Composable
internal fun LanguageDropdown(s: Setting<String>, m: Media?, icon: ImageVector, title: String) {
	val none = stringResource(Res.string.settings_none)
	SettingDropdown(s, m, icon, title, listOf("") + WHISPER_LANGUAGES.drop(1)) {
		if (it.isEmpty()) none else languageDisplayName(it)
	}
}

@Composable
internal fun VideoScaleDropdown(m: Media?) {
	val labels = VideoScale.entries.associateWith { stringResource(it.label()) }
	SettingDropdown(
		VideoScalePref,
		m,
		Icons.Filled.AspectRatio,
		stringResource(Res.string.settings_video_scale),
		VideoScale.entries
	) { labels.getValue(it) }
}

/** The remembered track [s] of [m], hidden if none. */
@Composable
internal fun SavedTrack(s: Setting<TrackRef?>, m: Media, icon: ImageVector, title: String) {
	val ref = MediaPrefs.own(m, s) ?: return
	val id = ref.id
	val value =
		when {
			id == null -> stringResource(Res.string.player_sub_off)
			id.isGenerated -> stringResource(Res.string.settings_track_generated)
			id.isTranslated -> "${stringResource(Res.string.player_sub_translate)} ${id.lang}"
			else -> listOfNotNull(id.value.removePrefix("emb:").toIntOrNull()?.let { "#${it + 1}" }, ref.sig).joinToString(" ")
		}
	Scoped(s, m) { summary ->
		PreferenceRow(icon, title, summary = summary) { ValueText(value) }
	}
}
