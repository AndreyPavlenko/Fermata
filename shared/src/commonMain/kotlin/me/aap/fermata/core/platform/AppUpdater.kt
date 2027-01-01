package me.aap.fermata.core.platform

import androidx.compose.runtime.Composable

/** Updates the app where no store does. Not offered in the car. */
interface AppUpdater {
	/** The row of the settings root. */
	@Composable
	fun SettingsRow(onOpen: () -> Unit)

	@Composable
	fun Screen(onNavigateBack: () -> Unit)

	/** Checks for updates in the background and offers them at the bottom of every screen; [onOpen] shows [Screen]. */
	@Composable
	fun Overlay(onOpen: () -> Unit)
}
