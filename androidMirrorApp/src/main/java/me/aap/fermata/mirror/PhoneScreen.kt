package me.aap.fermata.mirror

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.os.PowerManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import me.aap.fermata.core.util.Log

/** The phone screen state while mirroring, held by a 1 px accessibility overlay: removing it restores everything. */
internal class PhoneScreen(private val service: AccessibilityService, private val isInjecting: () -> Boolean) {
	private val wm = service.getSystemService(WindowManager::class.java)
	private val lp =
		LayoutParams(
			1,
			1,
			LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
			FLAGS,
			PixelFormat.TRANSLUCENT
		).apply { gravity = Gravity.TOP or Gravity.START }
	private var view: View? = null
	private var dim: Float? = null
	private var wakeMs = 0L
	private val redim = Runnable { brightness(dim ?: LayoutParams.BRIGHTNESS_OVERRIDE_NONE) }

	/** [dim]: brightness 0..1 while dimmed, null not to dim; [wakeMs]: full brightness after a user touch, 0 never;
	 * [orientation]: ActivityInfo.SCREEN_ORIENTATION_*. Adds or updates the overlay. */
	fun apply(dim: Float?, wakeMs: Long, keepOn: Boolean, orientation: Int) {
		this.dim = dim
		this.wakeMs = wakeMs
		val flags = if (keepOn) FLAGS or LayoutParams.FLAG_KEEP_SCREEN_ON else FLAGS
		val b = dim ?: LayoutParams.BRIGHTNESS_OVERRIDE_NONE
		val changed = lp.flags != flags || lp.screenOrientation != orientation || lp.screenBrightness != b
		lp.flags = flags
		lp.screenOrientation = orientation
		lp.screenBrightness = b
		view?.let {
			it.removeCallbacks(redim)
			if (changed) wm.updateViewLayout(it, lp)
			return
		}
		val v = Overlay()
		try {
			wm.addView(v, lp)
			view = v
		} catch (e: Exception) {
			Log.e(e) { "Failed to add phone screen overlay" }
		}
	}

	/** Turns the screen on if it is off. */
	fun wake() {
		val pm = service.getSystemService(PowerManager::class.java)
		if (pm.isInteractive) return
		// No non-deprecated API turns the screen on from a service.
		@Suppress("DEPRECATION")
		pm
			.newWakeLock(
				PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
				"fermata:mirror"
			).acquire(1000)
	}

	fun release() {
		val v = view ?: return
		view = null
		v.removeCallbacks(redim)
		try {
			wm.removeViewImmediate(v)
		} catch (_: IllegalArgumentException) {
		}
	}

	private fun brightness(b: Float) {
		val v = view ?: return
		if (lp.screenBrightness == b) return
		lp.screenBrightness = b
		wm.updateViewLayout(v, lp)
	}

	@SuppressLint("ViewConstructor")
	private inner class Overlay : View(service) {
		@SuppressLint("ClickableViewAccessibility")
		override fun onTouchEvent(e: MotionEvent): Boolean {
			val a = e.actionMasked
			if ((a != MotionEvent.ACTION_OUTSIDE && a != MotionEvent.ACTION_DOWN) || isInjecting() ||
				dim == null || wakeMs <= 0L
			) {
				return false
			}
			brightness(LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
			removeCallbacks(redim)
			postDelayed(redim, wakeMs)
			return false
		}
	}

	private companion object {
		const val FLAGS =
			LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
				LayoutParams.FLAG_LAYOUT_NO_LIMITS
	}
}
