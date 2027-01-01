package me.aap.fermata.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager

/** True when the user last interacted via keyboard; false on touch/mouse. [active] initially on a TV, as a remote is the primary input. */
class KeyboardModeState(private val inputMode: InputModeManager? = null, active: Boolean = false) {
	var active by mutableStateOf(active)
		private set

	/** Also leaves Compose touch mode (entered on any mouse click), which hides focus indications on desktop. */
	fun activate() {
		active = true
		inputMode?.requestInputMode(InputMode.Keyboard)
	}

	fun deactivate() {
		active = false
	}
}

/** Provides [KeyboardModeState] down the composition tree. */
val LocalKeyboardMode = compositionLocalOf { KeyboardModeState() }
