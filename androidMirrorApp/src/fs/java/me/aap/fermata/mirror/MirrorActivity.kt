package me.aap.fermata.mirror

import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display.DEFAULT_DISPLAY
import android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import me.aap.fermata.auto.immersive
import me.aap.fermata.ui.component.LocalCarKeyboard

/** Shows the mirror on the car display. Android Auto treats it as a parked game. */
class MirrorActivity : ComponentActivity() {
	/** After a disconnect the system may move this activity to the phone, where it would mirror itself. */
	private val onPhone get() = display?.displayId == DEFAULT_DISPLAY
	private var carDisplay = DEFAULT_DISPLAY
	private var left = false

	/** A stopped activity gets no configuration change when the car display goes. */
	private val displays =
		object : DisplayManager.DisplayListener {
			override fun onDisplayAdded(id: Int) = Unit

			override fun onDisplayChanged(id: Int) = Unit

			override fun onDisplayRemoved(id: Int) {
				if (id == carDisplay) leave()
			}
		}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		if (onPhone) return leave()
		carDisplay = display!!.displayId
		getSystemService(DisplayManager::class.java).registerDisplayListener(displays, null)
		setContent {
			var screen by rememberSaveable { mutableStateOf(Screen.Launcher) }
			BackHandler(screen != Screen.Launcher) { back(screen) { screen = it } }
			// GLOBAL_ACTION_BACK goes to the focused display: a tap in the car must leave the focus on the phone.
			val state by Mirror.state.collectAsState()
			if (screen == Screen.Mirror && state == MirrorState.Active) {
				DisposableEffect(Unit) {
					// Not a UI: takes the car keys, which are an ANR on a display without a focused window. The touches pass
					// through it. Not full size, otherwise it would control the system bars.
					val keys =
						ComponentDialog(this@MirrorActivity, android.R.style.Theme_Translucent_NoTitleBar).apply {
							setCancelable(false) // by Escape
							onBackPressedDispatcher.addCallback { Mirror.carBack() }
							window!!.run {
								setLayout(1, 1)
								addFlags(FLAG_NOT_TOUCHABLE or FLAG_ALT_FOCUSABLE_IM)
							}
							show()
						}
					window.addFlags(FLAG_NOT_FOCUSABLE)
					onDispose {
						window.clearFlags(FLAG_NOT_FOCUSABLE)
						keys.dismiss()
					}
				}
			}
			CompositionLocalProvider(LocalCarKeyboard provides LocalSoftwareKeyboardController.current) {
				MirrorUi(screen) { screen = it }
			}
		}
		immersive()
	}

	override fun onConfigurationChanged(newConfig: Configuration) {
		super.onConfigurationChanged(newConfig)
		if (onPhone) leave()
	}

	override fun onDestroy() {
		super.onDestroy()
		getSystemService(DisplayManager::class.java).unregisterDisplayListener(displays)
		// If left, it is already stopped, and a session started since then belongs to a new instance.
		if (!isChangingConfigurations && !left) Mirror.stop()
	}

	private fun leave() {
		if (left) return
		left = true
		Mirror.stop()
		finish()
	}
}
