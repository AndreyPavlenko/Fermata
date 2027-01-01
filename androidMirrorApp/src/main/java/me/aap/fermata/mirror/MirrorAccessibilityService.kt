package me.aap.fermata.mirror

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Path
import android.os.SystemClock.uptimeMillis
import android.provider.Settings
import android.view.Display.DEFAULT_DISPLAY
import android.view.MotionEvent
import android.view.MotionEvent.ACTION_CANCEL
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_MOVE
import android.view.MotionEvent.ACTION_POINTER_DOWN
import android.view.MotionEvent.ACTION_POINTER_UP
import android.view.MotionEvent.ACTION_UP
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.aap.fermata.core.util.Log

/**
 * Injects the car touches as continued gestures: each pointer is a stroke kept down between gestures
 * (`willContinue`), at most one gesture is in flight and the touches arriving meanwhile are coalesced into
 * the next one, which plays them in their real time span (capped to catch up), so that velocities (flings) are kept.
 */
class MirrorAccessibilityService : AccessibilityService() {
	companion object {
		/** How long [isInjecting] stays true after a gesture. */
		private const val GRACE = 300L

		/** Duration of a segment dispatched after the previous gesture completed: the pointer was held still before. */
		private const val IDLE_SEG = 16L

		/**
		 * Max duration of a segment dispatched when the previous gesture completed: the touches that arrived meanwhile
		 * are played faster if they span longer, so the pointer catches up instead of lagging more and more.
		 */
		private const val CHAIN_SEG = 40L

		/** The system reads the setting asynchronously and would miss a removal reverted at once. */
		private const val REBIND_DELAY = 500L

		private val _instance = MutableStateFlow<MirrorAccessibilityService?>(null)

		/** The connected service. */
		val instance: StateFlow<MirrorAccessibilityService?> = _instance.asStateFlow()

		/** Whether this service is on in the system settings; it may be not connected yet. */
		fun isEnabled(ctx: Context) = ComponentName(ctx, MirrorAccessibilityService::class.java) in
			listed(ctx).map(ComponentName::unflattenFromString)

		private fun listed(ctx: Context) = Settings.Secure
			.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
			?.split(':')
			?.filter { it.isNotEmpty() }
			.orEmpty()

		/** Enables this service in Settings.Secure if WRITE_SECURE_SETTINGS is granted; true if written. */
		suspend fun enable(ctx: Context): Boolean = withContext(NonCancellable) {
			if (ctx.checkSelfPermission(WRITE_SECURE_SETTINGS) != PERMISSION_GRANTED) return@withContext false
			val cn = ComponentName(ctx, MirrorAccessibilityService::class.java)
			val cr = ctx.contentResolver
			val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
			try {
				val all = listed(ctx)
				val others = all.filter { ComponentName.unflattenFromString(it) != cn }
				if (others.size == all.size || _instance.value == null) {
					// Listed but not bound (e.g. after a crash): removing it first makes the system rebind it.
					if (others.size != all.size) {
						Settings.Secure.putString(cr, key, others.joinToString(":"))
						delay(REBIND_DELAY)
					}
					Settings.Secure.putString(cr, key, (others + cn.flattenToString()).joinToString(":"))
				}
				Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
			} catch (e: SecurityException) {
				Log.e(e) { "Failed to enable the accessibility service" }
				false
			}
		}
	}

	/** A pointer, [x], [y]: the last point added to [path], which starts at the end of the dispatched [sd]. */
	private class Stroke(val id: Int, val down: Long, var x: Int, var y: Int) {
		val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
		var sd: StrokeDescription? = null
		var up = -1L
	}

	private val strokes = ArrayList<Stroke>(GestureDescription.getMaxStrokeCount())
	private val callback =
		object : GestureResultCallback() {
			override fun onCompleted(g: GestureDescription) {
				busy = false
				if (strokes.isEmpty()) idleAt = uptimeMillis() else dispatch(CHAIN_SEG)
			}

			override fun onCancelled(g: GestureDescription) = reset()
		}

	/** Max coordinates, path points must be inside the display. */
	private var maxX = 0
	private var maxY = 0

	/** Event time of the end of the dispatched gestures. */
	private var t = 0L

	/** Event time of the last injected event. */
	private var te = 0L
	private var dirty = false
	private var busy = false
	private var idleAt = 0L

	/** While a car gesture is injected, and shortly after: PhoneScreen ignores the touches it causes. */
	val isInjecting get() = busy || strokes.isNotEmpty() || uptimeMillis() < idleAt + GRACE

	/** A car touch already transformed to phone display pixels (current rotation); copied, the caller keeps ownership. */
	fun inject(e: MotionEvent) {
		val time = e.eventTime
		val a = e.actionMasked
		if (a == ACTION_CANCEL) return end(time)
		if (a == ACTION_DOWN) {
			if (strokes.isEmpty()) {
				getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.let {
					maxX = it.width() - 1
					maxY = it.height() - 1
				}
				t = time
			} else {
				strokes.forEach { if (it.up < 0) it.up = time } // the UP was lost
			}
		}
		for (i in 0 until e.pointerCount) {
			val s = find(e.getPointerId(i)) ?: continue
			for (h in 0 until e.historySize) s.to(e.getHistoricalX(i, h), e.getHistoricalY(i, h))
			s.to(e.getX(i), e.getY(i))
		}
		when (a) {
			ACTION_DOWN, ACTION_POINTER_DOWN -> {
				val i = e.actionIndex
				if (strokes.size < GestureDescription.getMaxStrokeCount()) {
					strokes += Stroke(e.getPointerId(i), time, cx(e.getX(i)), cy(e.getY(i)))
					dirty = true
				}
			}

			ACTION_UP, ACTION_POINTER_UP -> {
				find(e.getPointerId(e.actionIndex))?.let {
					it.up = time
					dirty = true
				}
			}

			ACTION_MOVE -> {}

			else -> {
				return
			}
		}
		te = time
		dispatch(IDLE_SEG)
	}

	/** Ends a gesture in progress, e.g. when the car surface goes. */
	fun cancel() = end(te)

	fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

	/** Starts [intent] (adds FLAG_ACTIVITY_NEW_TASK) from this context, allowed to start activities from the background. */
	fun launch(intent: Intent) = runCatching {
		startActivity(
			intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
			// Otherwise it opens on the display of this app's top activity, which may be the car.
			ActivityOptions.makeBasic().setLaunchDisplayId(DEFAULT_DISPLAY).toBundle()
		)
	}.onFailure { Log.e(it) { "Failed to start $intent" } }.isSuccess

	override fun onServiceConnected() {
		super.onServiceConnected()
		_instance.value = this
	}

	override fun onUnbind(intent: Intent?): Boolean {
		_instance.compareAndSet(this, null)
		return super.onUnbind(intent)
	}

	override fun onDestroy() {
		_instance.compareAndSet(this, null)
		super.onDestroy()
	}

	override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

	override fun onInterrupt() {}

	private fun find(id: Int) = strokes.find { it.id == id && it.up < 0 }

	private fun cx(x: Float) = x.roundToInt().coerceIn(0, maxX)

	private fun cy(y: Float) = y.roundToInt().coerceIn(0, maxY)

	/** Integer points: a continued stroke must start exactly where the previous one ended. */
	private fun Stroke.to(px: Float, py: Float) {
		val nx = cx(px)
		val ny = cy(py)
		if (nx == x && ny == y) return
		path.lineTo(nx.toFloat(), ny.toFloat())
		x = nx
		y = ny
		dirty = true
	}

	private fun end(time: Long) {
		// Limit: gestures cannot inject ACTION_CANCEL, the pointers are lifted (UP) where they are.
		strokes.forEach {
			if (it.up < 0) {
				it.up = time
				dirty = true
			}
		}
		dispatch(IDLE_SEG)
	}

	/**
	 * Dispatches the changes since the last gesture, played within at most [cap] ms before [te]. Continued strokes
	 * start at 0, new ones later if any is continued (the system accepts only continued strokes at 0 of a continuation),
	 * and the kept ones end together at the gesture end.
	 */
	private fun dispatch(cap: Long) {
		if (busy || !dirty || strokes.isEmpty()) return
		val first = if (strokes.any { it.sd != null }) 1L else 0L
		val t0 = max(t, te - cap)
		val len = (te - t0).coerceAtLeast(first + 1)
		val g = GestureDescription.Builder()
		strokes.forEach { s ->
			val keep = s.up < 0
			val start = if (s.sd == null) (s.down - t0).coerceIn(first, len - 1) else 0
			val dur = (if (keep) len else (s.up - t0).coerceIn(start + 1, len)) - start
			val sd = s.sd?.continueStroke(s.path, start, dur, keep) ?: StrokeDescription(s.path, start, dur, keep)
			g.addStroke(sd)
			s.sd = sd
			s.path.rewind()
			s.path.moveTo(s.x.toFloat(), s.y.toFloat())
		}
		strokes.removeAll { it.up >= 0 }
		t = te
		dirty = false
		busy = dispatchGesture(g.build(), callback, null)
		if (!busy) reset()
	}

	private fun reset() {
		strokes.clear()
		busy = false
		dirty = false
		idleAt = uptimeMillis()
	}
}
