package me.aap.fermata.auto.addons.speedcam

import android.content.Context
import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.AndroidApp
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.OverlaySlot
import me.aap.fermata.auto.CarLink
import me.aap.fermata.core.util.Log
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.theme.LocalThemeSpec

object SpeedCamAddon : Addon {
	override val id = "speedcam"
	override val name = "Speed cameras"
	override val icon = IconRef.Image { ICON.encodeToByteArray() }
	override val enabledByDefault get() = false

	/** Main thread. Of the started addon. */
	internal var cam: SpeedCam? = null
		private set

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(SpeedCamSettingsRoute::class, SpeedCamSettingsRoute.serializer())
		subclass(SpeedCamProvidersRoute::class, SpeedCamProvidersRoute.serializer())
	}

	override fun start(ctx: AddonContext) {
		val app = AndroidApp.get()
		val cam = SpeedCam(ctx, app).also { cam = it }
		ctx.settingsPage(SpeedCamSettingsRoute)
		ctx.screens { speedCamEntries(it, cam) }
		ctx.overlay(OverlaySlot.Free) {
			// Counted while the car screen is resumed: paused while another app is on it.
			if (LocalCarKeyboard.current != null) {
				val colors = MaterialTheme.colorScheme
				val type = MaterialTheme.typography
				val density = LocalDensity.current
				val corner = LocalThemeSpec.current.corner.dp
				val fonts = LocalFontFamilyResolver.current
				val look = remember(colors, type, density, corner, fonts) { ProxyAlert.Look(colors, type, density, corner, fonts) }
				SideEffect { cam.proxy.look = look }
				LifecycleResumeEffect(cam) {
					cam.overlays.update { it + 1 }
					onPauseOrDispose { cam.overlays.update { it - 1 } }
				}
			}
			SpeedCamOverlay(cam.alert.collectAsState().value)
		}
		// GPS in the car only: the battery is not charged otherwise.
		ctx.launch(Dispatchers.Main) {
			try {
				CarLink.connected.collect { sync(app, it) }
			} finally {
				this@SpeedCamAddon.cam = null
				sync(app, false)
			}
		}
	}

	/** Starts or stops [SpeedCamService]; also to retry a start refused for lack of the location permission. */
	internal fun sync(app: Context, on: Boolean = cam != null && CarLink.connected.value) {
		val i = Intent(app, SpeedCamService::class.java)
		if (on) {
			// Refused in the background unless exempt, e.g. on a Bluetooth broadcast or with battery optimizations off.
			runCatching { app.startForegroundService(i) }.onFailure { Log.e(it) { "Failed to start SpeedCamService" } }
		} else {
			app.stopService(i)
		}
	}
}

/** Material `speed`. */
private const val ICON =
	"""<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#FF000000" android:pathData="M20.38,8.57l-1.23,1.85a8,8 0,0 1,-0.22,7.58L5.07,18A8,8 0,0 1,15.58 6.85l1.85,-1.23A10,10 0,0 0,3.35 19a2,2 0,0 0,1.72 1h13.85a2,2 0,0 0,1.74 -1,10 10,0 0,0 -0.27,-10.44zM10.59,15.41a2,2 0,0 0,2.83 0l5.66,-8.49 -8.49,5.66a2,2 0,0 0,0 2.83z"/></vector>"""
