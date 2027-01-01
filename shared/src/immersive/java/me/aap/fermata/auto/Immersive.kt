package me.aap.fermata.auto

import android.app.Activity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager.LayoutParams

/** Must be called after the content is set: the insets controller requires the decor view. */
fun Activity.immersive() {
	window.apply {
		// Edge-to-edge is enforced from API 35 only.
		@Suppress("DEPRECATION")
		setDecorFitsSystemWindows(false)
		attributes = attributes.apply { layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
		insetsController?.apply {
			systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
			hide(WindowInsets.Type.systemBars())
		}
	}
}
