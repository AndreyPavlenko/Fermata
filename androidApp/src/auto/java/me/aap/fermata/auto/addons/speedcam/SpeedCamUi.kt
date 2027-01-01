package me.aap.fermata.auto.addons.speedcam

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.media.AudioManager
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.Q
import android.os.PowerManager
import android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
import android.text.format.DateUtils
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Construction
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Terrain
import androidx.compose.material.icons.filled.Traffic
import androidx.compose.material.icons.filled.Train
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import java.text.DateFormat
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import me.aap.fermata.R
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.services.requestPermissions
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.DropdownPreferenceRow
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SliderPreferenceRow
import me.aap.fermata.ui.component.SwitchPreferenceRow
import me.aap.fermata.ui.component.TextPreferenceRow
import okio.Path

@Serializable
data object SpeedCamSettingsRoute : Route

@Serializable
data object SpeedCamProvidersRoute : Route

fun EntryProviderScope<Route>.speedCamEntries(nav: Navigator, cam: SpeedCam) {
	entry<SpeedCamSettingsRoute> { Settings(nav, cam) }
	entry<SpeedCamProvidersRoute> { Providers(nav, cam) }
}

/** Edited against local state: the field would lose the cursor on each debounced store round trip otherwise. */
@Composable
internal fun Field(icon: ImageVector, label: Int, init: String, set: (String) -> Unit, secret: Boolean = false) {
	var value by remember { mutableStateOf(init) }
	var shown by remember { mutableStateOf(false) }
	TextPreferenceRow(
		icon,
		stringResource(label),
		value,
		{
			value = it
			set(it)
		},
		obfuscation = (if (shown) TextObfuscationMode.Visible else TextObfuscationMode.System).takeIf { secret },
		keyboardOptions =
			KeyboardOptions(
				autoCorrectEnabled = false,
				keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri
			),
		trailingIcon =
			if (secret) {
				{
					IconButton({ shown = !shown }) {
						Icon(
							if (shown) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
							stringResource(if (shown) R.string.speedcam_hide_password else R.string.speedcam_show_password)
						)
					}
				}
			} else {
				null
			}
	)
}

@Composable
private fun Status(text: String, error: Boolean, modifier: Modifier = Modifier.padding(16.dp)) = Text(
	text,
	modifier,
	if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
	overflow = TextOverflow.Ellipsis,
	maxLines = 2,
	style = MaterialTheme.typography.bodyMedium
)

/** Time of [ms] if today, else its date: cached data may be days old. */
private fun stamp(ms: Long) =
	DateUtils.formatSameDayTime(ms, System.currentTimeMillis(), DateFormat.SHORT, DateFormat.SHORT).toString()

/** Picks a file for [op], executed by [run]; then deletes the copy the Android file picker makes in the cache. */
@Composable
internal fun filePicker(run: (suspend () -> Unit) -> Unit, op: suspend (Path) -> Unit) = getPlatform().filePicker { p ->
	if (p != null) {
		run {
			try {
				op(p)
			} finally {
				if (p.parent == getPlatform().cacheDirPath / "picked") getPlatform().fileSystem.delete(p)
			}
		}
	}
}

/** Long ops of a page, with its busy/error indication. */
private class Ops(private val scope: CoroutineScope) {
	var busy by mutableStateOf(false)
		private set
	private var error by mutableStateOf<String?>(null)
	val run: (suspend () -> Unit) -> Unit = { op ->
		scope.launch {
			busy = true
			error = null
			try {
				op()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				error = e.message ?: e.toString()
			} finally {
				busy = false
			}
		}
	}

	@Composable
	fun Progress() {
		if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
		error?.let { PreferenceNote(it, isError = true) }
	}
}

@Composable
private fun Page(nav: Navigator, title: Int, content: @Composable (Ops) -> Unit) {
	val scope = rememberCoroutineScope()
	val ops = remember(scope) { Ops(scope) }
	PreferenceScreen(stringResource(title), nav::back) { content(ops) }
}

/** Item of a multi-select list: the whole row toggles the trailing checkbox. */
@Composable
private fun CheckRow(icon: ImageVector, title: String, on: Boolean, summary: String? = null, set: (Boolean) -> Unit) =
	PreferenceRow(icon, title, Modifier.toggleable(on, role = Role.Checkbox, onValueChange = set), summary) {
		Checkbox(on, null)
	}

@Composable
private fun Providers(nav: Navigator, cam: SpeedCam) = Page(nav, R.string.speedcam_providers) { ops ->
	val prefs = cam.prefs
	ops.Progress()
	cam.providers.forEach { p ->
		val on = p.source in prefs.sources
		val state = if (on) p.state.collectAsStateWithLifecycle().value else null
		CheckRow(
			Icons.Filled.Storage,
			stringResource(p.title),
			on,
			when (state) {
				null, is CamProvider.State.Error -> null
				CamProvider.State.Idle -> stringResource(R.string.speedcam_status_no_data)
				CamProvider.State.Loading -> stringResource(R.string.speedcam_status_loading)
				is CamProvider.State.Ready -> stringResource(R.string.speedcam_status_ready, state.count, stamp(state.time))
			}
		) { prefs.sources = if (it) prefs.sources + p.source else prefs.sources.filter { s -> s != p.source }.toTypedArray() }
		if (state is CamProvider.State.Error) PreferenceNote(state.message, isError = true)
		if (state == CamProvider.State.Loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
		if (on) p.Settings(ops.busy, ops.run)
	}
}

@Composable
private fun Settings(nav: Navigator, cam: SpeedCam) = Page(nav, R.string.speedcam_title) { ops ->
	val prefs = cam.prefs
	val app = LocalContext.current.applicationContext
	val scope = rememberCoroutineScope()
	// Granted in the system settings, so rechecked on return.
	var background by remember { mutableStateOf(true) }
	var battery by remember { mutableStateOf(true) }
	LifecycleResumeEffect(Unit) {
		background = SDK_INT < Q || app.checkSelfPermission(ACCESS_FINE_LOCATION) != PERMISSION_GRANTED ||
			app.checkSelfPermission(ACCESS_BACKGROUND_LOCATION) == PERMISSION_GRANTED
		battery = app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)
		onPauseOrDispose {}
	}
	// Tracked headless in the background, while in the car: the service cannot ask.
	LaunchedEffect(Unit) {
		if (app.requestPermissions(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)) SpeedCamAddon.sync(app)
	}

	Surface(
		Modifier.fillMaxWidth().padding(16.dp),
		MaterialTheme.shapes.medium,
		MaterialTheme.colorScheme.errorContainer,
		MaterialTheme.colorScheme.onErrorContainer
	) {
		Text(stringResource(R.string.speedcam_notice), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
	}
	val status by cam.status.collectAsStateWithLifecycle()
	val data =
		when (val s = status) {
			SpeedCam.Status.NoPermission -> {
				Status(stringResource(R.string.speedcam_status_no_permission), false)
				null
			}

			SpeedCam.Status.NoGps -> {
				Status(stringResource(R.string.speedcam_status_no_gps), false)
				null
			}

			is SpeedCam.Status.Restricted -> {
				Status(stringResource(R.string.speedcam_status_restricted), false, Modifier.padding(16.dp, 16.dp, 16.dp))
				s.data
			}

			is SpeedCam.Status.NoZones -> {
				Status(stringResource(R.string.speedcam_status_no_zones), false, Modifier.padding(16.dp, 16.dp, 16.dp))
				s.data
			}

			is SpeedCam.Status.Data -> {
				s
			}
		}
	data?.let {
		Status(
			when (it) {
				SpeedCam.Status.NoData -> stringResource(R.string.speedcam_status_no_data)
				SpeedCam.Status.Loading -> stringResource(R.string.speedcam_status_loading)
				is SpeedCam.Status.Ready -> stringResource(R.string.speedcam_status_cameras, it.count)
				is SpeedCam.Status.Error -> it.message
			},
			it is SpeedCam.Status.Error
		)
	}
	// On API 30+ the system opens the app settings for it.
	if (!background) {
		LinkPreferenceRow(Icons.Filled.MyLocation, stringResource(R.string.speedcam_background)) {
			scope.launch { if (app.requestPermissions(ACCESS_BACKGROUND_LOCATION)) SpeedCamAddon.sync(app) }
		}
	}
	// Lets the service start in the background, when the car connects.
	if (!battery) {
		LinkPreferenceRow(Icons.Filled.BatteryAlert, stringResource(R.string.speedcam_battery)) {
			app.startActivity(
				Intent(
					ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
					"package:${app.packageName}".toUri()
				).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
			)
		}
	}
	ops.Progress()
	LinkPreferenceRow(Icons.Filled.Storage, stringResource(R.string.speedcam_providers)) {
		nav.push(SpeedCamProvidersRoute)
	}

	PreferenceHeader(stringResource(R.string.speedcam_zones))
	val zones by cam.restrictions.state.collectAsStateWithLifecycle()
	Status(
		when (val z = zones) {
			Restrictions.State.Loading -> {
				stringResource(R.string.speedcam_status_loading)
			}

			is Restrictions.State.Ready -> {
				stringResource(
					if (z.user) R.string.speedcam_zones_user else R.string.speedcam_zones_osm,
					stamp(z.time)
				)
			}

			is Restrictions.State.Error -> {
				z.message
			}
		},
		zones is Restrictions.State.Error
	)
	LinkPreferenceRow(
		Icons.Filled.FileOpen,
		stringResource(R.string.speedcam_zones_load),
		enabled = !ops.busy,
		onClick = filePicker(ops.run) { cam.restrictions.import(it) }
	)
	if ((zones as? Restrictions.State.Ready)?.user == true) {
		var confirm by remember { mutableStateOf(false) }
		LinkPreferenceRow(Icons.Filled.Delete, stringResource(R.string.speedcam_zones_remove), enabled = !ops.busy) {
			confirm = true
		}
		if (confirm) {
			AlertDialog(
				{ confirm = false },
				{
					TextButton({
						confirm = false
						ops.run { cam.restrictions.clear() }
					}) { Text(stringResource(android.R.string.ok)) }
				},
				{ TextButton({ confirm = false }) { Text(stringResource(android.R.string.cancel)) } },
				text = { Text(stringResource(R.string.speedcam_zones_remove_confirm)) }
			)
		}
	}
	PreferenceNote(stringResource(R.string.speedcam_zones_hint))

	PreferenceHeader(stringResource(R.string.speedcam_types))
	CamType.entries.forEach { t ->
		val icon =
			when (t) {
				CamType.Fixed -> Icons.Filled.CameraAlt
				CamType.Mobile -> Icons.Filled.DirectionsCar
				CamType.RedLight -> Icons.Filled.Traffic
				CamType.Section -> Icons.Filled.Straighten
				CamType.Tunnel -> Icons.Filled.Terrain
				CamType.RailCrossing -> Icons.Filled.Train
				CamType.Roadworks -> Icons.Filled.Construction
				CamType.DangerZone -> Icons.Filled.Warning
				CamType.Other -> Icons.Filled.MoreHoriz
			}
		CheckRow(icon, stringResource(t.title), t in prefs.types) {
			prefs.types = if (it) prefs.types + t else prefs.types.filter { x -> x != t }.toTypedArray()
		}
	}

	PreferenceHeader(stringResource(R.string.speedcam_alerts))
	SliderPreferenceRow(
		Icons.Filled.NearMe,
		stringResource(R.string.speedcam_alert_distance),
		prefs.distance / 100,
		1..20,
		{ stringResource(R.string.speedcam_distance, it * 100) }
	) { prefs.distance = it * 100 }
	SliderPreferenceRow(
		Icons.Filled.Speed,
		stringResource(R.string.speedcam_tolerance),
		prefs.tolerance,
		0..20,
		{ stringResource(R.string.speedcam_speed, it) },
		stringResource(R.string.speedcam_tolerance_hint)
	) { prefs.tolerance = it }
	SwitchPreferenceRow(Icons.Filled.RecordVoiceOver, stringResource(R.string.speedcam_speak), prefs.speak) {
		prefs.speak = it
	}
	if (prefs.speak) {
		val streams =
			listOf(
				AudioManager.STREAM_MUSIC to R.string.speedcam_stream_music,
				AudioManager.STREAM_NOTIFICATION to R.string.speedcam_stream_notification,
				AudioManager.STREAM_ALARM to R.string.speedcam_stream_alarm,
				AudioManager.STREAM_RING to R.string.speedcam_stream_ring,
				AudioManager.STREAM_SYSTEM to R.string.speedcam_stream_system,
				AudioManager.STREAM_VOICE_CALL to R.string.speedcam_stream_voice_call
			).map { (s, t) -> s to stringResource(t) }
		DropdownPreferenceRow(
			Icons.Filled.Speaker,
			stringResource(R.string.speedcam_stream),
			streams.firstOrNull { it.first == prefs.stream }?.second.orEmpty(),
			streams,
			{ it.second }
		) { prefs.stream = it.first }
		SliderPreferenceRow(
			Icons.AutoMirrored.Filled.VolumeUp,
			stringResource(R.string.speedcam_volume),
			prefs.volume / 5,
			1..20,
			{ "${it * 5} %" }
		) { prefs.volume = it * 5 }
	}
	PreferenceRow(Icons.Filled.PlayArrow, stringResource(R.string.speedcam_test), onClick = cam::test)
}
