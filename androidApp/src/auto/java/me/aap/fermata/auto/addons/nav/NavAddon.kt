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
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.AndroidApp
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.OverlaySlot
import me.aap.fermata.auto.addons.speedcam.SpeedCamAddon
import me.aap.fermata.core.platform.fullscreenState
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.isCar

/** Turn-by-turn hints of the navigation app, from aa-proxy, over the car screen. */
object NavAddon : Addon {
	override val id = "navhints"
	override val name = "Navigation hints"
	override val icon = IconRef.Image { ICON.encodeToByteArray() }

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(NavSettingsRoute::class, NavSettingsRoute.serializer())
	}

	override fun start(ctx: AddonContext) {
		val prefs = NavPrefs(ctx.prefs)
		val hints = navHints(AndroidApp.get())
		ctx.settingsPage(NavSettingsRoute)
		ctx.screens { navEntries(it, prefs) }
		ctx.overlay(OverlaySlot.Free) {
			// The car screen only, while it is resumed: paused while another app is on it.
			if (isCar) {
				val hint = hints.collectAsStateWithLifecycle(null, minActiveState = Lifecycle.State.RESUMED).value
				val fullscreen = fullscreenState.collectAsState().value
				val look = hint?.let { prefs.look(it, fullscreen) }
				NavOverlay(
					hint.takeIf { look != NavLook.None },
					look == NavLook.Chip,
					SpeedCamAddon.cam?.alert?.collectAsState()?.value != null,
					prefs.x,
					prefs.y
				)
			}
		}
	}
}

/** Names are persisted in the prefs. */
internal enum class NavLook { Card, Chip, None }

/** Compose-observable; stored in the app-private addon prefs. */
internal class NavPrefs(store: PrefStore) {
	/** Of the card, percent of the free width from the start and of the free height from the top. */
	var x by store(100)
	var y by store(0)

	/** Only in full screen. */
	var fullscreen by store(false)

	/** Until within [distance], metres, or [seconds] of the maneuver. */
	var far by store(NavLook.Card)
	var distance by store(500)
	var seconds by store(60)

	fun look(hint: NavHint, fullscreen: Boolean) = when {
		this.fullscreen && !fullscreen -> NavLook.None
		hint.isNear(distance, seconds) -> NavLook.Card
		else -> far
	}
}

/**
 * [maneuver] is `androidx.car.app.navigation.model.Maneuver.TYPE_*`, [exit] is of a roundabout, 0 if unknown.
 * [meters] and [seconds] to the maneuver are -1 if unknown.
 */
internal data class NavHint(
	val age: Long,
	val rerouting: Boolean,
	val maneuver: Int,
	val exit: Int,
	val distance: String?,
	val road: String?,
	val meters: Int = -1,
	val seconds: Int = -1
) {
	/** Rerouting has no distance: it is always near. */
	fun isNear(meters: Int, seconds: Int) =
		rerouting || (distance != null && (this.meters in 0..meters || this.seconds in 1..seconds))
}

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
		getStringExtra("road") ?: getStringExtra("cue"),
		getIntExtra("meters", -1),
		getIntExtra("seconds", -1)
	)
}

// See the navigation hints API of aa-proxy-wireless.
private const val ACTION = "me.aap.aaproxy.action.NAV"
private const val PERMISSION = "me.aap.aaproxy.permission.OVERLAY"
internal const val MAX_AGE = 15_000L

/** Material `navigation`. */
private const val ICON =
	"""<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#FF000000" android:pathData="M12,2L4.5,20.29l0.71,0.71L12,18l6.79,3 0.71,-0.71z"/></vector>"""
