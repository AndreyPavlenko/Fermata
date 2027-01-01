package me.aap.fermata.web

import android.app.Activity
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min
import kotlin.math.roundToInt
import me.aap.fermata.R

private const val HIDE_MS = 3_000L
private const val MAX_FRAME_NS = 50_000_000L

// dp/s and dp/s²
private const val SPEED_MIN = 200f
private const val SPEED_MAX = 1500f
private const val ACCEL = 1200f

/**
 * TV pointer over the focused [WebView], drawn in the decor overlay. Arrows move it, accelerating while held,
 * and scroll the page past its edges; at an edge the page cannot scroll past, a new press passes the arrow
 * through, so the focus can leave the page. OK taps at the pointer, holding it long-presses.
 * Taps go through the window to hit whatever is on top, e.g. the page fullscreen view.
 */
class WebCursor(private val activity: Activity) : Choreographer.FrameCallback {
	private val decor = activity.window.decorView
	private val frames = Choreographer.getInstance()
	private val icon = activity.getDrawable(R.drawable.web_cursor)!!

	// The arrow tip is at (1, 1) of the 12 units wide viewport.
	private val tip = icon.intrinsicWidth / 12
	private val density = activity.resources.displayMetrics.density
	private val loc = IntArray(2)
	private val idle =
		object : Runnable {
			override fun run() = if (dx != 0 || dy != 0 || pressed != 0L) keep() else hide()
		}
	private var web: WebView? = null
	private var shown = false
	private var x = 0f
	private var y = 0f
	private var dx = 0
	private var dy = 0
	private var start = 0L
	private var last = 0L
	private var pressed = 0L

	/** The page keyboard is shown: the keys belong to it. */
	val typing get() = ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true

	init {
		decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
			if (now !== web) {
				hide()
				web = null
			}
		}
	}

	/** True if consumed; the other keys are left to the app bindings and the page. */
	fun handle(view: WebView, event: KeyEvent): Boolean = when (event.keyCode) {
		KeyEvent.KEYCODE_DPAD_LEFT -> {
			arrow(view, event, -1, 0)
		}

		KeyEvent.KEYCODE_DPAD_RIGHT -> {
			arrow(view, event, 1, 0)
		}

		KeyEvent.KEYCODE_DPAD_UP -> {
			arrow(view, event, 0, -1)
		}

		KeyEvent.KEYCODE_DPAD_DOWN -> {
			arrow(view, event, 0, 1)
		}

		KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
			if (event.action == KeyEvent.ACTION_DOWN) {
				// The first press only reveals the pointer.
				if (event.repeatCount == 0 && show(view)) {
					pressed = event.eventTime
					touch(MotionEvent.ACTION_DOWN, pressed)
				}
			} else if (pressed != 0L) {
				keep()
				touch(if (event.isCanceled) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, event.eventTime)
				pressed = 0L
			}
			true
		}

		else -> {
			false
		}
	}

	override fun doFrame(frame: Long) {
		val view = web
		if ((dx == 0 && dy == 0) || view == null) return
		if (pressed == 0L) {
			val d =
				density * min(SPEED_MAX, SPEED_MIN + ACCEL * (frame - start) / 1e9f) *
					(frame - last).coerceIn(0L, MAX_FRAME_NS) / 1e9f
			val nx = x + dx * d
			val ny = y + dy * d
			fit(view, nx, ny)
			val sx = (nx - x).roundToInt()
			val sy = (ny - y).roundToInt()
			if (sx != 0 || sy != 0) view.scrollBy(sx, sy)
			val t = SystemClock.uptimeMillis()
			MotionEvent.obtain(t, t, MotionEvent.ACTION_HOVER_MOVE, x - loc[0], y - loc[1], 0).run {
				source = InputDevice.SOURCE_MOUSE
				view.dispatchGenericMotionEvent(this)
				recycle()
			}
		}
		last = frame
		frames.postFrameCallback(this)
	}

	private fun arrow(view: WebView, event: KeyEvent, h: Int, v: Int): Boolean {
		val held = (h != 0 && dx == h) || (v != 0 && dy == v)
		if (event.action == KeyEvent.ACTION_UP) {
			if (!held) return false
			if (h != 0) dx = 0 else dy = 0
			keep()
			return true
		}
		if (event.repeatCount > 0) return held
		if (show(view)) {
			view.getLocationInWindow(loc)
			val edge =
				if (h != 0) {
					!view.canScrollHorizontally(h) && if (h < 0) x <= loc[0] else x >= loc[0] + view.width - 1
				} else {
					!view.canScrollVertically(v) && if (v < 0) y <= loc[1] else y >= loc[1] + view.height - 1
				}
			if (edge) return false
		}
		if (dx == 0 && dy == 0) {
			start = System.nanoTime()
			last = start
			frames.removeFrameCallback(this)
			frames.postFrameCallback(this)
		}
		if (h != 0) dx = h else dy = v
		return true
	}

	/** False if it was hidden. */
	private fun show(view: WebView): Boolean {
		keep()
		if (shown) return true
		if (web !== view) {
			web = view
			view.getLocationInWindow(loc)
			x = loc[0] + view.width / 2f
			y = loc[1] + view.height / 2f
		}
		fit(view, x, y)
		decor.overlay.add(icon)
		shown = true
		return false
	}

	private fun hide() {
		dx = 0
		dy = 0
		if (pressed != 0L) {
			touch(MotionEvent.ACTION_CANCEL, SystemClock.uptimeMillis())
			pressed = 0L
		}
		if (!shown) return
		decor.overlay.remove(icon)
		shown = false
	}

	private fun keep() {
		decor.removeCallbacks(idle)
		decor.postDelayed(idle, HIDE_MS)
	}

	/** Moves the pointer to ([nx], [ny]) clamped to [view], whose window location is left in [loc]. */
	private fun fit(view: View, nx: Float, ny: Float) {
		view.getLocationInWindow(loc)
		x = nx.coerceAtMost(loc[0] + view.width - 1f).coerceAtLeast(loc[0].toFloat())
		y = ny.coerceAtMost(loc[1] + view.height - 1f).coerceAtLeast(loc[1].toFloat())
		val l = x.toInt() - tip
		val t = y.toInt() - tip
		icon.setBounds(l, t, l + icon.intrinsicWidth, t + icon.intrinsicHeight)
		icon.invalidateSelf()
	}

	private fun touch(action: Int, time: Long) = MotionEvent.obtain(pressed, time, action, x, y, 0).run {
		source = InputDevice.SOURCE_TOUCHSCREEN
		activity.dispatchTouchEvent(this)
		recycle()
	}
}
