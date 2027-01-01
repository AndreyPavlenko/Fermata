package me.aap.fermata.mirror

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Brightness4
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Timer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SliderPreferenceRow
import me.aap.fermata.ui.component.SwitchPreferenceRow
import me.aap.fermata.ui.component.TextPreferenceRow

/** The settings content for a [PreferenceScreen], used by the car launcher and the phone settings page. */
@Composable
fun MirrorSettings() {
	val p = MirrorPrefs
	val ctx = LocalContext.current.applicationContext
	// Granted via adb, so rechecked on return.
	var sizeAvailable by remember { mutableStateOf(true) }
	LifecycleResumeEffect(Unit) {
		sizeAvailable = DisplaySize.isAvailable(ctx)
		onPauseOrDispose {}
	}

	PreferenceHeader(stringResource(R.string.mirror_settings_screen))
	SwitchPreferenceRow(Icons.Filled.Brightness4, stringResource(R.string.mirror_settings_dim), p.dim) { p.dim = it }
	if (p.dim) {
		SliderPreferenceRow(
			Icons.Filled.BrightnessMedium,
			stringResource(R.string.mirror_settings_dim_level),
			p.dimLevel / 5,
			0..20,
			{ stringResource(R.string.mirror_settings_percent, it * 5) }
		) { p.dimLevel = it * 5 }
		val wake =
			listOf(0, 10, 30, 60, 120, 300).associateWith {
				when {
					it == 0 -> stringResource(R.string.mirror_settings_never)
					it < 60 -> stringResource(R.string.mirror_settings_sec, it)
					else -> stringResource(R.string.mirror_settings_min, it / 60)
				}
			}
		DropdownPreferenceRow(
			Icons.Filled.Timer,
			stringResource(R.string.mirror_settings_wake),
			wake[p.wakeTimeout] ?: stringResource(R.string.mirror_settings_sec, p.wakeTimeout),
			wake.keys.toList(),
			wake::getValue
		) { p.wakeTimeout = it }
	}
	SwitchPreferenceRow(Icons.Filled.LightMode, stringResource(R.string.mirror_settings_keep_on), p.keepScreenOn) {
		p.keepScreenOn = it
	}

	val rotation =
		Rotation.entries.associateWith {
			stringResource(
				when (it) {
					Rotation.Auto -> R.string.mirror_settings_rotation_auto
					Rotation.Landscape -> R.string.mirror_settings_rotation_landscape
					Rotation.Portrait -> R.string.mirror_settings_rotation_portrait
					Rotation.Off -> R.string.mirror_settings_off
				}
			)
		}
	DropdownPreferenceRow(
		Icons.Filled.ScreenRotation,
		stringResource(R.string.mirror_settings_rotation),
		rotation.getValue(p.rotation),
		Rotation.entries,
		rotation::getValue
	) { p.rotation = it }

	val resolution =
		Resolution.entries.associateWith {
			stringResource(
				when (it) {
					Resolution.Off -> R.string.mirror_settings_off
					Resolution.Auto -> R.string.mirror_settings_resolution_auto
					Resolution.Manual -> R.string.mirror_settings_resolution_manual
				}
			)
		}
	if (sizeAvailable) {
		DropdownPreferenceRow(
			Icons.Filled.AspectRatio,
			stringResource(R.string.mirror_settings_resolution),
			resolution.getValue(p.resolution),
			Resolution.entries,
			resolution::getValue
		) { p.resolution = it }
		if (p.resolution == Resolution.Manual) {
			val valid = remember { 320..DisplaySize.natural(ctx).let { maxOf(it.width, it.height) * 2 } }
			Size(Icons.Filled.SwapHoriz, R.string.mirror_settings_width, p.width, valid) { p.width = it }
			Size(Icons.Filled.SwapVert, R.string.mirror_settings_height, p.height, valid) { p.height = it }
		}
	} else {
		// Disabled: the change needs WRITE_SECURE_SETTINGS.
		PreferenceRow(
			Icons.Filled.AspectRatio,
			stringResource(R.string.mirror_settings_resolution),
			summary = resolution.getValue(Resolution.Off),
			enabled = false
		)
		PreferenceNote(stringResource(R.string.mirror_settings_resolution_note, ctx.packageName))
	}

	PreferenceHeader(stringResource(R.string.mirror_settings_setup))
	val accessibility = MirrorAccessibilityService.instance.collectAsState().value != null
	PreferenceNote(
		stringResource(
			if (accessibility) R.string.mirror_settings_accessibility_on else R.string.mirror_settings_accessibility_off
		),
		!accessibility
	)
	if (LocalCarKeyboard.current == null) {
		// Opens by itself; null: the service is enabled, but not connected yet, or stopped by the system.
		var setup by rememberSaveable { mutableStateOf(if (MirrorAccessibilityService.isEnabled(ctx)) null else true) }
		LaunchedEffect(Unit) {
			if (setup ==
				null
			) {
				setup = withTimeoutOrNull(3000) { MirrorAccessibilityService.instance.first { it != null } } == null
			}
		}
		if (!accessibility) {
			LinkPreferenceRow(Icons.Filled.Accessibility, stringResource(R.string.mirror_setup_title)) { setup = true }
		}
		if (setup == true) SetupWizard { setup = false }
	}
	SelectionContainer { PreferenceNote(stringResource(R.string.mirror_settings_adb, ctx.packageName)) }
}

/** Edited against local state, stored on Done or focus loss if in [valid]: each stored change resizes the mirrored display. */
@Composable
private fun Size(icon: ImageVector, label: Int, init: Int, valid: IntRange, set: (Int) -> Unit) {
	var value by remember { mutableStateOf(if (init > 0) init.toString() else "") }
	val v = value.toIntOrNull()?.takeIf { it in valid }
	val focus = LocalFocusManager.current
	TextPreferenceRow(
		icon,
		stringResource(label),
		value,
		{ value = it },
		Modifier.onFocusChanged { if (!it.isFocused && v != null && v != init) set(v) },
		isError = value.isNotEmpty() && v == null,
		keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
		keyboardActions = KeyboardActions(onDone = { focus.clearFocus() })
	)
}
