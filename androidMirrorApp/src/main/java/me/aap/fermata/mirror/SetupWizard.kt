package me.aap.fermata.mirror

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_SETTINGS
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import me.aap.fermata.ui.component.AlertDialog

private enum class Step(@param:StringRes val label: Int, @param:StringRes val text: Int) {
	Enable(R.string.mirror_setup_step_enable, R.string.mirror_setup_enable),
	Allow(R.string.mirror_setup_step_allow, R.string.mirror_setup_allow),
	Retry(R.string.mirror_setup_step_retry, R.string.mirror_setup_retry),
	Adb(R.string.mirror_setup_step_adb, R.string.mirror_setup_adb),
	Ready(R.string.mirror_setup_step_ready, R.string.mirror_setup_ready)
}

/** The steps done in the system settings. Android 13+ blocks the service of a sideloaded app until allowed. */
private val path = if (Build.VERSION.SDK_INT >= 33) listOf(Step.Enable, Step.Allow, Step.Retry) else listOf(Step.Enable)

/** Guides through enabling [MirrorAccessibilityService], phone only. */
@Composable
fun SetupWizard(onDismiss: () -> Unit) {
	val ctx = LocalContext.current
	val lifecycle = LocalLifecycleOwner.current.lifecycle
	val service by MirrorAccessibilityService.instance.collectAsState()
	var saved by rememberSaveable { mutableStateOf(Step.Enable) }
	// The system settings were opened from the current step.
	var opened by rememberSaveable { mutableStateOf(false) }
	// Enabled, but not running: the system does not restart it after killing the app, e.g. by "Clear all" on Xiaomi.
	var stopped by remember { mutableStateOf(MirrorAccessibilityService.isEnabled(ctx)) }
	val step = if (service != null) Step.Ready else saved
	val command = "adb shell pm grant ${ctx.packageName} $WRITE_SECURE_SETTINGS"

	LaunchedEffect(lifecycle) {
		lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
			stopped = MirrorAccessibilityService.isEnabled(ctx)
			if (opened) {
				opened = false
				if (!stopped) saved = path.getOrElse(path.indexOf(saved) + 1) { saved }
			}
			// Polled: the adb command does not pause the activity.
			while (MirrorAccessibilityService.instance.value == null && !MirrorAccessibilityService.enable(ctx)) delay(1000)
		}
	}

	fun open(action: String, data: Uri? = null) {
		opened = listOf(Intent(action, data), Intent(ACTION_SETTINGS)).any { runCatching { ctx.startActivity(it) }.isSuccess }
	}

	AlertDialog(
		onDismissRequest = onDismiss,
		confirmButton = {
			when (step) {
				Step.Enable, Step.Retry -> TextButton({ open(ACTION_ACCESSIBILITY_SETTINGS) }) {
					Text(stringResource(R.string.mirror_setup_open_accessibility))
				}

				Step.Allow -> TextButton({
					open(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
				}) { Text(stringResource(R.string.mirror_setup_open_info)) }

				Step.Adb -> TextButton({
					ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, command))
				}) { Text(stringResource(R.string.mirror_setup_copy)) }

				Step.Ready -> TextButton(onDismiss) { Text(stringResource(R.string.mirror_setup_ok)) }
			}
		},
		dismissButton = {
			if (step != Step.Ready) TextButton(onDismiss) { Text(stringResource(R.string.mirror_car_cancel)) }
		},
		title = { Text(stringResource(R.string.mirror_setup_title)) },
		text = {
			Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
				(if (step in path) path else listOf(step)).forEach { StepRow(it, step) }
				Text(
					stringResource(
						if (stopped && (step == Step.Enable || step == Step.Retry)) R.string.mirror_setup_stopped else step.text,
						stringResource(R.string.app_name)
					),
					Modifier.semantics { liveRegion = LiveRegionMode.Polite },
					color = MaterialTheme.colorScheme.onSurface
				)
				if (step == Step.Adb) {
					SelectionContainer { Text(command, fontFamily = FontFamily.Monospace) }
					Text(stringResource(R.string.mirror_setup_adb_note))
				}
				if (step == path.last() || step == Step.Allow || (stopped && step == Step.Enable)) {
					TextButton({ saved = Step.Adb }) {
						Text(stringResource(if (step == Step.Allow) R.string.mirror_setup_no_entry else R.string.mirror_setup_fails))
					}
				}
				if (step != Step.Enable && step != Step.Ready) {
					TextButton({ saved = path.getOrElse(path.indexOf(step) - 1) { path.last() } }) {
						Text(stringResource(R.string.mirror_setup_previous))
					}
				}
			}
		}
	)
}

@Composable
private fun StepRow(s: Step, current: Step) {
	val colors = MaterialTheme.colorScheme
	val (icon, tint, state) =
		when {
			s < current || s == Step.Ready ->
				Triple(Icons.Filled.CheckCircle, colors.primary, R.string.mirror_setup_state_done)

			s == current ->
				Triple(Icons.Filled.RadioButtonChecked, colors.primary, R.string.mirror_setup_state_current)

			else ->
				Triple(Icons.Filled.RadioButtonUnchecked, colors.onSurfaceVariant, R.string.mirror_setup_state_pending)
		}
	val desc = stringResource(state)
	Row(
		Modifier.fillMaxWidth().semantics(mergeDescendants = true) { stateDescription = desc },
		Arrangement.spacedBy(12.dp),
		Alignment.CenterVertically
	) {
		Icon(icon, null, Modifier.size(18.dp), tint)
		Text(stringResource(s.label), color = if (s == current) colors.onSurface else colors.onSurfaceVariant)
	}
}
