package me.aap.fermata.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Hd
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled._4k
import androidx.compose.runtime.Composable
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.settings_chromecast
import fermata.shared.generated.resources.settings_chromecast_4k
import fermata.shared.generated.resources.settings_chromecast_hevc
import fermata.shared.generated.resources.settings_chromecast_max_res
import fermata.shared.generated.resources.settings_chromecast_sub_size
import me.aap.fermata.player.CastMaxHeight
import me.aap.fermata.player.CastMaxHeights
import me.aap.fermata.player.CastPass4k
import me.aap.fermata.player.CastPassHevc
import me.aap.fermata.player.CastSubtitleScale
import me.aap.fermata.player.CastSubtitleScales
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingDropdown
import me.aap.fermata.ui.component.SettingSwitch
import org.jetbrains.compose.resources.stringResource

@Composable
fun ChromecastScreen(onNavigateBack: () -> Unit) {
	PreferenceScreen(stringResource(Res.string.settings_chromecast), onNavigateBack) {
		SettingSwitch(CastPassHevc, null, Icons.Filled.HighQuality, stringResource(Res.string.settings_chromecast_hevc))
		SettingSwitch(CastPass4k, null, Icons.Filled._4k, stringResource(Res.string.settings_chromecast_4k))
		SettingDropdown(
			CastMaxHeight,
			null,
			Icons.Filled.Hd,
			stringResource(Res.string.settings_chromecast_max_res),
			CastMaxHeights
		) { "${it}p" }
		SettingDropdown(
			CastSubtitleScale,
			null,
			Icons.Filled.Subtitles,
			stringResource(Res.string.settings_chromecast_sub_size),
			CastSubtitleScales
		) { "$it%" }
	}
}
