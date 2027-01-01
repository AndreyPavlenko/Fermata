package me.aap.fermata.auto.addons.speedcam

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationManager.GPS_PROVIDER
import android.media.AudioManager
import android.os.Looper
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.R
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.util.Log

/** Names are persisted in the prefs. */
enum class CamSource { Osm, LufopApi, LufopFile }

/** Compose-observable; stored in the app-private addon prefs. */
class SpeedCamPrefs(store: PrefStore) {
	var apiKey by store("")

	/** Enabled providers. */
	var sources by store(arrayOf(CamSource.Osm))
	var types by store(arrayOf(CamType.Fixed, CamType.RedLight, CamType.Section, CamType.Tunnel, CamType.RailCrossing))
	var speak by store(true)

	/** `AudioManager.STREAM_*` of the voice alerts. */
	var stream by store(AudioManager.STREAM_MUSIC)

	/** Of the voice alerts, percent. */
	var volume by store(100)

	/** To the camera when alerted, metres. */
	var distance by store(500)

	/** Above the limit before the overspeed warning, km/h. */
	var tolerance by store(0)
}

val CamType.title
	get() =
		when (this) {
			CamType.Fixed -> R.string.speedcam_type_fixed
			CamType.Mobile -> R.string.speedcam_type_mobile
			CamType.RedLight -> R.string.speedcam_type_red_light
			CamType.Section -> R.string.speedcam_type_section
			CamType.Tunnel -> R.string.speedcam_type_tunnel
			CamType.RailCrossing -> R.string.speedcam_type_rail_crossing
			CamType.Roadworks -> R.string.speedcam_type_roadworks
			CamType.DangerZone -> R.string.speedcam_type_danger_zone
			CamType.Other -> R.string.speedcam_type_other
		}

/** Tracks the location while connected to the car, see [track]. */
class SpeedCam internal constructor(private val ctx: AddonContext, private val app: Context) {
	sealed interface Status {
		data object NoPermission : Status

		data object NoGps : Status

		/** The restricted zones are known and the position is inside one; [data] is the camera data status. */
		data class Restricted(val data: Data) : Status

		/** Restricted: the zones are not known yet; [data] is the camera data status. */
		data class NoZones(val data: Data) : Status

		/** Of the camera data. */
		sealed interface Data : Status

		data object NoData : Data

		data object Loading : Data

		data class Ready(val count: Int) : Data

		data class Error(val message: String) : Data
	}

	val prefs = SpeedCamPrefs(ctx.prefs)
	val providers: List<CamProvider> = listOf(OsmProvider(ctx), LufopApi(ctx, prefs), LufopFile(ctx))
	val restrictions = Restrictions(ctx)
	private val _alert = MutableStateFlow<Alert?>(null)
	val alert: StateFlow<Alert?> = _alert.asStateFlow()

	/** Main thread. Car screens showing the overlay; none: the alerts go to [proxy]. */
	internal val overlays = MutableStateFlow(0)
	internal val proxy = ProxyAlert(app)

	/** Of the enabled providers, see [CamDb.merge]. */
	private val db = MutableStateFlow<CamDb?>(null)

	/** [Status.NoPermission], [Status.NoGps] or [Status.Error] found by the tracker, overriding the data status. */
	private val blocked = MutableStateFlow<Status?>(null)

	/** Main thread. At the last fix while tracking. */
	private val restricted = MutableStateFlow(false)
	val status: StateFlow<Status> =
		combine(db, combine(providers.map { it.state }) { it }, blocked, restricted, restrictions.state) { d, s, b, r, z ->
			b ?: when {
				d != null && d.size > 0 -> Status.Ready(d.size)
				s.any { it == CamProvider.State.Loading } -> Status.Loading
				else -> s.firstNotNullOfOrNull { it as? CamProvider.State.Error }?.let { Status.Error(it.message) } ?: Status.NoData
			}.let {
				when {
					z !is Restrictions.State.Ready -> Status.NoZones(it)
					r -> Status.Restricted(it)
					else -> it
				}
			}
		}.stateIn(ctx, SharingStarted.Eagerly, Status.NoData)

	/** 0 while not tracking, else changed on each [track] start: restarts the tracker, which rechecks the permission. */
	private val starts = MutableStateFlow(0)

	// Main thread only.
	private val engine = AlertEngine()
	private var types = 0
	private var announced = 0

	/** [Location.getElapsedRealtimeNanos] of the last overspeed warning, 0 if none for the alert. */
	private var warned = 0L
	private var speech: Job? = null

	/** Of [test]: the tracker does not replace its alerts. */
	private var test: Job? = null

	init {
		providers.forEach { p ->
			ctx.launch(Dispatchers.Main) { snapshotFlow { p.source in prefs.sources }.collect { p.enable(it) } }
		}
		ctx.launch(Dispatchers.Main) {
			combine(providers.map { it.db }) { it.filterNotNull() }.collectLatest {
				db.value =
					withContext(Dispatchers.Default) { CamDb.merge(it) }
			}
		}
		ctx.launch(Dispatchers.Main) {
			snapshotFlow { prefs.types.fold(0) { m, t -> m or (1 shl t.ordinal) } }.collect {
				types =
					it
			}
		}
		ctx.launch(Dispatchers.Main) { starts.collectLatest { if (it > 0) track() } }
		// Legal: zones lost between fixes silence at once.
		ctx.launch(Dispatchers.Main) { restrictions.state.collect { if (it !is Restrictions.State.Ready) mute() } }
		ctx.launch(Dispatchers.Main) {
			try {
				combine(alert, overlays) { a, o -> a.takeIf { o == 0 } }.collectLatest {
					if (it ==
						null
					) {
						proxy.hide()
					} else {
						proxy.show(it)
					}
				}
			} finally {
				proxy.hide()
			}
		}
	}

	/** Main thread. By [SpeedCamService]. */
	internal fun track(on: Boolean) {
		starts.value = if (on) starts.value + 1 else 0
		restrictions.track(on)
	}

	private fun mute() {
		speech?.cancel()
		if (test?.isActive != true) _alert.value = null
	}

	/** Main thread. A 50 km/h camera alert, then the overspeed one, as by the current settings. */
	internal fun test() {
		test?.cancel()
		test =
			ctx.launch(Dispatchers.Main) {
				try {
					val limit = 50
					listOf(limit, limit + prefs.tolerance + 10).forEachIndexed { i, kmh ->
						val a = Alert(CamType.Fixed, limit, prefs.distance, kmh, -1 - i, kmh > limit + prefs.tolerance)
						_alert.value = a
						if (prefs.speak) {
							speak(a)
							speech?.join()
						}
						delay(TEST_SHOW)
					}
				} finally {
					_alert.value = null
				}
			}
	}

	@SuppressLint("MissingPermission") // Checked first; requested by the settings, since this runs headless.
	private suspend fun track() {
		val lm = app.getSystemService(LocationManager::class.java)
		if (app.checkSelfPermission(ACCESS_FINE_LOCATION) != PERMISSION_GRANTED) {
			blocked.value = Status.NoPermission
			return
		}
		// Tracked while disabled too: the listener follows the GPS being toggled.
		blocked.value = Status.NoGps.takeUnless { lm.isProviderEnabled(GPS_PROVIDER) }
		// Indexed: no iterator per fix.
		val update = { l: Location -> for (i in providers.indices) providers[i].let { if (it.enabled) it.update(l) } }
		try {
			// The cameras start loading before the GPS fix, which may take minutes. Not for alerts: may be stale.
			// A provider refusing its last location must not stop the tracking.
			lm
				.getProviders(true)
				.mapNotNull {
					runCatching { lm.getLastKnownLocation(it) }.getOrNull()
				}.maxByOrNull { it.elapsedRealtimeNanos }
				?.let(update)
			callbackFlow {
				val l =
					object : LocationListener {
						override fun onLocationChanged(l: Location) {
							trySend(l)
						}

						override fun onProviderEnabled(provider: String) {
							blocked.value = null
						}

						override fun onProviderDisabled(provider: String) {
							blocked.value = Status.NoGps
							mute()
						}
					}
				lm.requestLocationUpdates(GPS_PROVIDER, 1000L, 0f, l, Looper.getMainLooper())
				awaitClose { lm.removeUpdates(l) }
			}.conflate().collect { l ->
				// Legal: no alert of any kind inside a restricted zone. StateFlow ignores an unchanged value.
				restricted.value = restrictions.restricted(l.latitude, l.longitude)
				// Camera data can still load; the restriction only suppresses alerts and overlays.
				update(l)
				if (restricted.value) {
					mute()
					return@collect
				}
				val a =
					db.value?.let {
						val b = if (l.hasBearing()) l.bearing else Float.NaN
						engine.update(it, types, prefs.distance, prefs.tolerance, l.latitude, l.longitude, b, l.speed)
					}
				val t = l.elapsedRealtimeNanos
				// Not by the previous alert: a tracker restart must not repeat the announcement.
				if (a != null && a.id != announced) {
					announced = a.id
					warned = if (a.over) t else 0L
					if (prefs.speak) speak(a)
				} else if (a?.over == true && t - warned >= WARN_PERIOD && speech?.isActive != true) {
					// Not over a running announcement.
					warned = t
					if (prefs.speak) speak(app.getString(R.string.speedcam_tts_slow, a.limit))
				}
				if (test?.isActive != true) _alert.value = a
			}
		} catch (e: Exception) {
			if (e is CancellationException) throw e
			Log.e(e) { "Location tracking failed" }
			blocked.value = Status.Error(e.message ?: e.toString())
		} finally {
			if (test?.isActive != true) _alert.value = null
			restricted.value = false
		}
	}

	private fun speak(a: Alert) {
		val type = app.getString(a.type.title)
		val d = a.rounded
		speak(
			when {
				a.limit == 0 -> app.getString(R.string.speedcam_tts, type, d)
				a.over -> app.getString(R.string.speedcam_tts_over, type, a.limit, d)
				else -> app.getString(R.string.speedcam_tts_limit, type, a.limit, d)
			}
		)
	}

	private fun speak(text: String) {
		val stream = prefs.stream
		val volume = prefs.volume / 100f
		speech?.cancel()
		speech =
			ctx.launch {
				runCatching { Services.get(TextToSpeech)?.speak(text, stream = stream, volume = volume) }
					.onFailure { if (it !is CancellationException) Log.e(it) { "Failed to announce a speed camera" } }
			}
	}

	private companion object {
		const val WARN_PERIOD = 5_000_000_000L
		const val TEST_SHOW = 3_000L
	}
}

/** [Alert.distance] rounded to 50 m, as announced. */
internal val Alert.rounded get() = (distance + 25) / 50 * 50
