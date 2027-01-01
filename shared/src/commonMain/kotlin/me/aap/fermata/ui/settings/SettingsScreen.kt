package me.aap.fermata.ui.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.AdsClick
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Coffee
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MiscellaneousServices
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.donate
import fermata.shared.generated.resources.donate_summary
import fermata.shared.generated.resources.downloads
import fermata.shared.generated.resources.player_collapsed
import fermata.shared.generated.resources.player_expanded
import fermata.shared.generated.resources.settings_addons
import fermata.shared.generated.resources.settings_audio
import fermata.shared.generated.resources.settings_chromecast
import fermata.shared.generated.resources.settings_group_about
import fermata.shared.generated.resources.settings_group_appearance
import fermata.shared.generated.resources.settings_group_playback
import fermata.shared.generated.resources.settings_group_services
import fermata.shared.generated.resources.settings_key_bindings
import fermata.shared.generated.resources.settings_key_click
import fermata.shared.generated.resources.settings_key_double
import fermata.shared.generated.resources.settings_key_long
import fermata.shared.generated.resources.settings_licenses
import fermata.shared.generated.resources.settings_log
import fermata.shared.generated.resources.settings_network
import fermata.shared.generated.resources.settings_proxy_direct
import fermata.shared.generated.resources.settings_services
import fermata.shared.generated.resources.settings_stt_language
import fermata.shared.generated.resources.settings_stt_language_system
import fermata.shared.generated.resources.settings_subtitles
import fermata.shared.generated.resources.settings_theme
import fermata.shared.generated.resources.settings_title
import me.aap.fermata.BuildConfig
import me.aap.fermata.core.platform.APP_LANGUAGES
import me.aap.fermata.core.platform.appLanguageName
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.ProxyEnabled
import me.aap.fermata.core.util.ProxyHost
import me.aap.fermata.core.util.ProxyPort
import me.aap.fermata.download.ui.DownloadsRoute
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.nav.AddonsRoute
import me.aap.fermata.nav.AudioRoute
import me.aap.fermata.nav.ChromecastRoute
import me.aap.fermata.nav.KeyBindingsRoute
import me.aap.fermata.nav.LicensesRoute
import me.aap.fermata.nav.LogRoute
import me.aap.fermata.nav.ProxyRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.ServicesRoute
import me.aap.fermata.nav.SubtitlesRoute
import me.aap.fermata.nav.ThemeRoute
import me.aap.fermata.nav.UpdatesRoute
import me.aap.fermata.ui.KeyAction
import me.aap.fermata.ui.KeyBinding
import me.aap.fermata.ui.KeyBindings
import me.aap.fermata.ui.KeyGesture
import me.aap.fermata.ui.component.DonateDialog
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.PreferenceGroup
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.theme.ThemeSpec
import me.aap.fermata.ui.theme.colorScheme
import org.jetbrains.compose.resources.stringResource

@Composable
fun SettingsScreen(
	onOpen: (Route) -> Unit,
	onNavigateBack: () -> Unit,
	theme: ThemeSpec = ThemeSpec.Presets[0],
	onSelectTheme: (String) -> Unit = {},
	language: String = "",
	onSelectLanguage: (String) -> Unit = {}
) {
	val systemLang = stringResource(Res.string.settings_stt_language_system)
	val languageOptions = remember { listOf("") + APP_LANGUAGES }
	PreferenceScreen(stringResource(Res.string.settings_title), onNavigateBack) {
		PreferenceGroup(stringResource(Res.string.settings_group_appearance)) {
			Row(
				Modifier.horizontalScroll(rememberScrollState()).padding(12.dp).selectableGroup(),
				Arrangement.spacedBy(12.dp)
			) {
				ThemeSpec.Presets.forEach { t ->
					val dark = t.isDark()
					val c = remember(t, dark) { t.colorScheme(dark) }
					Swatch(c.surface, t.id == theme.id, t.name, c.primary) { onSelectTheme(t.id) }
				}
			}
			LinkPreferenceRow(Icons.Filled.Palette, stringResource(Res.string.settings_theme), value = theme.name) {
				onOpen(ThemeRoute)
			}
			DropdownPreferenceRow(
				Icons.Filled.Language,
				stringResource(Res.string.settings_stt_language),
				if (language.isEmpty()) systemLang else appLanguageName(language),
				languageOptions,
				{ if (it.isEmpty()) systemLang else appLanguageName(it) },
				onSelect = onSelectLanguage
			)
		}
		PreferenceGroup(stringResource(Res.string.settings_group_playback)) {
			VideoScaleDropdown(null)
			LinkPreferenceRow(Icons.Filled.Audiotrack, stringResource(Res.string.settings_audio)) { onOpen(AudioRoute) }
			LinkPreferenceRow(Icons.Filled.Subtitles, stringResource(Res.string.settings_subtitles)) { onOpen(SubtitlesRoute) }
			LinkPreferenceRow(Icons.Filled.Cast, stringResource(Res.string.settings_chromecast)) { onOpen(ChromecastRoute) }
			LinkPreferenceRow(Icons.Filled.Download, stringResource(Res.string.downloads)) { onOpen(DownloadsRoute) }
			LinkPreferenceRow(Icons.Filled.Keyboard, stringResource(Res.string.settings_key_bindings)) {
				onOpen(KeyBindingsRoute)
			}
		}
		PreferenceGroup(stringResource(Res.string.settings_group_services)) {
			LinkPreferenceRow(Icons.Filled.Extension, stringResource(Res.string.settings_addons)) { onOpen(AddonsRoute) }
			if (rememberHasServices()) {
				LinkPreferenceRow(Icons.Filled.MiscellaneousServices, stringResource(Res.string.settings_services)) {
					onOpen(ServicesRoute)
				}
			}
			if (!getPlatform().isAndroid) {
				LinkPreferenceRow(
					Icons.Filled.Lan,
					stringResource(Res.string.settings_network),
					value =
						if (MediaPrefs[null, ProxyEnabled]) {
							"${MediaPrefs[null, ProxyHost]}:${MediaPrefs[null, ProxyPort]}"
						} else {
							stringResource(Res.string.settings_proxy_direct)
						}
				) { onOpen(ProxyRoute) }
			}
		}
		PreferenceGroup(stringResource(Res.string.settings_group_about)) {
			if (LocalCarKeyboard.current == null) getPlatform().updater?.SettingsRow { onOpen(UpdatesRoute) }
			LinkPreferenceRow(Icons.AutoMirrored.Filled.Subject, stringResource(Res.string.settings_log)) { onOpen(LogRoute) }
			LinkPreferenceRow(Icons.Filled.Gavel, stringResource(Res.string.settings_licenses)) { onOpen(LicensesRoute) }
			if (BuildConfig.DONATE) {
				var donate by remember { mutableStateOf(false) }
				LinkPreferenceRow(
					Icons.Filled.Coffee,
					stringResource(Res.string.donate),
					stringResource(Res.string.donate_summary)
				) {
					donate = true
				}
				if (donate) DonateDialog { donate = false }
			}
		}
	}
}

@Composable
fun KeyBindingsScreen(bindings: KeyBindings, onNavigateBack: () -> Unit) {
	val gestures =
		listOf(
			Triple(KeyGesture.Click, Icons.Filled.TouchApp, stringResource(Res.string.settings_key_click)),
			Triple(KeyGesture.Double, Icons.Filled.AdsClick, stringResource(Res.string.settings_key_double)),
			Triple(KeyGesture.Long, Icons.Filled.Timer, stringResource(Res.string.settings_key_long))
		)
	PreferenceScreen(stringResource(Res.string.settings_key_bindings), onNavigateBack) {
		KeyBinding.entries.forEach { key ->
			var expanded by remember(key) { mutableStateOf(false) }
			val state = stringResource(if (expanded) Res.string.player_expanded else Res.string.player_collapsed)
			PreferenceRow(
				Icons.Filled.Keyboard,
				key.label,
				Modifier.semantics { stateDescription = state },
				onClick = { expanded = !expanded },
				trailing = { Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null) }
			)
			if (expanded) {
				gestures.forEach { (gesture, icon, title) -> BindingRow(key, gesture, icon, title, bindings) }
			}
		}
	}
}

@Composable
private fun BindingRow(key: KeyBinding, gesture: KeyGesture, icon: ImageVector, title: String, bindings: KeyBindings) {
	var action by remember(key, gesture) { mutableStateOf(bindings.get(key, gesture)) }
	DropdownPreferenceRow(icon, title, action.label, KeyAction.entries, { it.label }) {
		bindings.set(key, gesture, it)
		action = it
	}
}
