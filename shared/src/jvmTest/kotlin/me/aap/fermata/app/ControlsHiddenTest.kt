package me.aap.fermata.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.ui.player.VideoMenu
import me.aap.fermata.ui.player.VideoUiState

class ControlsHiddenTest {
	/** Else the arrows and OK show the controls instead of moving in the menu. */
	@Test
	fun openMenuKeepsItsKeys() {
		assertTrue(controlsHidden(VideoUiState(), Status.Playing))
		assertFalse(controlsHidden(VideoUiState(menu = VideoMenu.Audio), Status.Playing))
		assertFalse(controlsHidden(VideoUiState(controlsVisible = true), Status.Playing))
		assertFalse(controlsHidden(VideoUiState(), Status.Error))
	}
}
