package me.aap.fermata.auto.addons.nav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.collectAsState
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import me.aap.fermata.AndroidApp
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.OverlaySlot
import me.aap.fermata.auto.addons.speedcam.SpeedCamAddon
import me.aap.fermata.nav.IconRef
import me.aap.fermata.ui.component.LocalCarKeyboard

/** Turn-by-turn hints of the navigation app, from aa-proxy, over the car screen. */
object NavAddon : Addon {
	override val id = "navhints"
	override val name = "Navigation hints"
	override val icon = IconRef.Image { ICON.encodeToByteArray() }

	override fun start(ctx: AddonContext) {
		val hints = navHints(AndroidApp.get())
		ctx.overlay(OverlaySlot.Free) {
			// The car screen only, while it is resumed: paused while another app is on it.
			if (LocalCarKeyboard.current != null) {
				NavOverlay(
					hints.collectAsStateWithLifecycle(null, minActiveState = Lifecycle.State.RESUMED).value,
					SpeedCamAddon.cam?.alert?.collectAsState()?.value != null
				)
			}
		}
	}
}

/** [maneuver] is `androidx.car.app.navigation.model.Maneuver.TYPE_*`, [exit] is of a roundabout, 0 if unknown. */
internal data class NavHint(
	val age: Long,
	val rerouting: Boolean,
	val maneuver: Int,
	val exit: Int,
	val distance: String?,
	val road: String?
)

private fun navHints(ctx: Context): Flow<NavHint?> = callbackFlow {
	val receiver =
		object : BroadcastReceiver() {
			override fun onReceive(c: Context, i: Intent) {
				trySend(i.hint())
			}
		}
	ContextCompat.registerReceiver(
		ctx,
		receiver,
		IntentFilter(ACTION),
		PERMISSION,
		null,
		ContextCompat.RECEIVER_EXPORTED
	)
	awaitClose { ctx.unregisterReceiver(receiver) }
}.conflate().expiring()

/** Null at first and once a hint is [MAX_AGE] old: the proxy repeats the current one every 5 s. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<NavHint?>.expiring(): Flow<NavHint?> = transformLatest {
	if (it != null && it.age < MAX_AGE) {
		emit(it)
		delay((MAX_AGE - it.age).milliseconds)
	}
	emit(null)
}.onStart { emit(null) }

private fun Intent.hint(): NavHint? {
	if (!getBooleanExtra("active", false)) return null
	val rerouting = getBooleanExtra("rerouting", false)
	val maneuver = getIntExtra("maneuver", 0)
	// Google Maps departs with 0 m until it has the next maneuver.
	val distance = getStringExtra("distance").takeUnless { maneuver == DEPART && getIntExtra("meters", 0) == 0 }
	if (!rerouting && distance == null && !hasExtra("maneuver")) return null
	return NavHint(
		getLongExtra("age", 0).coerceAtLeast(0),
		rerouting,
		maneuver,
		getIntExtra("exit", 0),
		distance,
		getStringExtra("road") ?: getStringExtra("cue")
	)
}

// See the navigation hints API of aa-proxy-wireless.
private const val ACTION = "me.aap.aaproxy.action.NAV"
private const val PERMISSION = "me.aap.aaproxy.permission.OVERLAY"
internal const val MAX_AGE = 15_000L

/** Material `navigation`. */
private const val ICON =
	"""<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#FF000000" android:pathData="M12,2L4.5,20.29l0.71,0.71L12,18l6.79,3 0.71,-0.71z"/></vector>"""
