package me.aap.fermata.auto.addons.nav

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Timer
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.navigation3.runtime.EntryProviderScope
import kotlinx.serialization.Serializable
import me.aap.fermata.R
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SliderPreferenceRow
import me.aap.fermata.ui.component.SwitchPreferenceRow

@Serializable
data object NavSettingsRoute : Route

internal fun EntryProviderScope<Route>.navEntries(nav: Navigator, prefs: NavPrefs) {
	entry<NavSettingsRoute> { Settings(nav, prefs) }
}

@Composable
private fun Settings(nav: Navigator, prefs: NavPrefs) = PreferenceScreen(
	stringResource(R.string.navhints_title),
	nav::back
) {
	PreferenceHeader(stringResource(R.string.navhints_position))
	SliderPreferenceRow(
		Icons.Filled.SwapHoriz,
		stringResource(R.string.navhints_x),
		prefs.x,
		0..100,
		{ "$it %" },
		live = true,
		buttons = true
	) { prefs.x = it }
	SliderPreferenceRow(
		Icons.Filled.SwapVert,
		stringResource(R.string.navhints_y),
		prefs.y,
		0..100,
		{ "$it %" },
		live = true,
		buttons = true
	) { prefs.y = it }

	PreferenceHeader(stringResource(R.string.navhints_show))
	SwitchPreferenceRow(Icons.Filled.Fullscreen, stringResource(R.string.navhints_fullscreen), prefs.fullscreen) {
		prefs.fullscreen = it
	}
	val looks =
		listOf(
			NavLook.Card to stringResource(R.string.navhints_far_card),
			NavLook.Chip to stringResource(R.string.navhints_far_chip),
			NavLook.None to stringResource(R.string.navhints_far_none)
		)
	DropdownPreferenceRow(
		Icons.Filled.NearMe,
		stringResource(R.string.navhints_far),
		looks.first { it.first == prefs.far }.second,
		looks,
		{ it.second }
	) { prefs.far = it.first }
	if (prefs.far != NavLook.Card) {
		SliderPreferenceRow(
			Icons.Filled.Straighten,
			stringResource(R.string.navhints_distance),
			prefs.distance / 100,
			1..20,
			{ stringResource(R.string.speedcam_distance, it * 100) }
		) { prefs.distance = it * 100 }
		SliderPreferenceRow(
			Icons.Filled.Timer,
			stringResource(R.string.navhints_time),
			prefs.seconds / 10,
			1..12,
			{ stringResource(R.string.navhints_seconds, it * 10) },
			stringResource(R.string.navhints_time_hint)
		) { prefs.seconds = it * 10 }
	}
}
