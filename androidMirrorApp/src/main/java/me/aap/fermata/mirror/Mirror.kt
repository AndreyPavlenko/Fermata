package me.aap.fermata.mirror

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
import android.graphics.Matrix
import android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.SystemClock.uptimeMillis
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface MirrorState {
	data object Idle : MirrorState

	/** The accessibility service is off: input and starting apps need it. */
	data object NoAccessibility : MirrorState

	/** Waiting for the capture consent, possibly on the locked phone. */
	data object Starting : MirrorState

	data object Active : MirrorState

	data object Denied : MirrorState

	data class Failed(val message: String) : MirrorState
}

/** The mirroring session: from [start] (Starting) to [stop]; Idle, NoAccessibility, Denied, Failed: no session. */
object Mirror {
	private const val ACTION_TAKEOVER = "me.aap.fermata.mirror.TAKEOVER"

	/** A Back that comes to the car window within this time after [back] is that one. */
	private const val MISS_TIME = 300L

	/** The accessibility Back goes to the focused display as last reported by the system, up to 450 ms late. */
	private const val REFOCUS_DELAY = 500L
	private val _state = MutableStateFlow<MirrorState>(MirrorState.Idle)
	val state: StateFlow<MirrorState> = _state.asStateFlow()
	internal lateinit var ctx: Application
		private set

	/** The session, non-null while Starting or Active. */
	private var scope: CoroutineScope? = null
	private var pending: ComponentName? = null
	private var mp: MediaProjection? = null
	private var vd: VirtualDisplay? = null
	private var screen: PhoneScreen? = null
	private var backAt = 0L
	private var refocus: Job? = null

	/** The car surface, its last known size (0: unknown) and dpi; kept across sessions. */
	private var surface: Surface? = null
	private var sw = 0
	private var sh = 0
	private var dpi = 0

	/** Car surface px to phone display px, computed on each ACTION_DOWN. */
	private val matrix = Matrix()
	private val callback =
		object : MediaProjection.Callback() {
			override fun onStop() = stop()
		}

	/** Restores a display size left by a crash. Requires the platform, which [MirrorPrefs] reads. */
	fun init(app: Application) {
		ctx = app
		DisplaySize.restore()
		ContextCompat.registerReceiver(
			app,
			object : BroadcastReceiver() {
				override fun onReceive(ctx: Context, intent: Intent) = end(MirrorState.Idle)
			},
			IntentFilter(ACTION_TAKEOVER),
			"${app.packageName}.TAKEOVER",
			null,
			ContextCompat.RECEIVER_EXPORTED
		)
	}

	/**
	 * Ends the session of the other mirror app (auto or fs). Xiaomi starts a second projection without stopping the
	 * first one: it gets no onStop, but no more frames either, and would stay Active with a black screen.
	 */
	private fun takeOver() {
		val pkg = ctx.packageName
		val other = if (pkg.endsWith(".fs")) pkg.removeSuffix(".fs") else "$pkg.fs"
		ctx.sendBroadcast(Intent(ACTION_TAKEOVER).setPackage(other).addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
	}

	/** Starts mirroring, if not yet, then launches [app] on the phone (null: the screen as is). */
	fun start(app: ComponentName? = null) {
		when (_state.value) {
			MirrorState.Active -> {
				if (app != null) {
					launch(app)
				} else {
					// Finishes at once, but returns the focus from the car display to the phone: Back goes to the focused one.
					MirrorAccessibilityService.instance.value?.launch(Intent(ctx, ProjectionActivity::class.java))
				}
				return
			}

			MirrorState.Starting -> {
				pending = app
				return
			}

			else -> {}
		}
		pending = app
		_state.value = MirrorState.Starting
		// Before the consent, so that the other app restores the phone first.
		takeOver()
		val s = MainScope().also { scope = it }
		s.launch {
			val svc =
				MirrorAccessibilityService.instance.value
					?: if (MirrorAccessibilityService.enable(ctx) || MirrorAccessibilityService.isEnabled(ctx)) {
						withTimeoutOrNull(3000) { MirrorAccessibilityService.instance.filterNotNull().first() }
					} else {
						null
					}
			when {
				svc == null -> {
					end(MirrorState.NoAccessibility)
				}

				// Also turns the screen on.
				!svc.launch(Intent(ctx, ProjectionActivity::class.java)) -> {
					end(MirrorState.Failed(ctx.getString(R.string.mirror_err_consent)))
				}
			}
		}
	}

	/** Restores everything changed on the phone. Also clears an error state. */
	fun stop() {
		end(MirrorState.Idle)
		_state.value = MirrorState.Idle
	}

	/** Ends the session, if any, with [state]; the error states are kept until [start] or [stop]. */
	internal fun end(state: MirrorState) {
		val s = scope ?: return
		scope = null
		pending = null
		s.cancel()
		vd?.release()
		vd = null
		// Set after startForeground only: stopping the service before it would crash the app. Without it, the service
		// stops itself once it sees the state is no longer Starting.
		mp?.let {
			it.unregisterCallback(callback)
			it.stop()
			ctx.stopService(Intent(ctx, MirrorProjectionService::class.java))
		}
		mp = null
		screen?.release()
		screen = null
		MirrorAccessibilityService.instance.value?.cancel()
		DisplaySize.restore()
		_state.value = state
	}

	/** The capture granted, while Starting. */
	internal fun onProjection(mp: MediaProjection) {
		this.mp = mp
		// Android 14+: required before createVirtualDisplay.
		mp.registerCallback(callback, null)
		vd =
			mp.createVirtualDisplay(
				"FermataMirror",
				sw.coerceAtLeast(1),
				sh.coerceAtLeast(1),
				dpi.coerceAtLeast(1),
				VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
				surface,
				null,
				null
			)
		_state.value = MirrorState.Active
		val s = scope!!
		s.launch {
			MirrorAccessibilityService.instance.collect { svc ->
				screen?.release()
				screen = svc?.let { PhoneScreen(it, it::isInjecting) }
				update()
			}
		}
		s.launch {
			snapshotFlow {
				MirrorPrefs.run { listOf(dim, dimLevel, wakeTimeout, keepScreenOn, rotation, resolution, width, height) }
			}.drop(1).collect { update() }
		}
		pending?.let {
			pending = null
			launch(it)
		}
	}

	/** The car surface in pixels and the car display dpi; null when gone. */
	fun setSurface(surface: Surface?, width: Int, height: Int, dpi: Int) {
		this.surface = surface
		if (surface == null) {
			vd?.setSurface(null)
			MirrorAccessibilityService.instance.value?.cancel()
			return
		}
		val aspect = sw == 0 || width.toLong() * sh != height.toLong() * sw
		sw = width
		sh = height
		this.dpi = dpi
		vd?.run {
			resize(width, height, dpi)
			setSurface(surface)
		}
		if (aspect) update()
	}

	/** A car touch on the surface, in its coordinates. */
	fun touch(e: MotionEvent) {
		if (_state.value != MirrorState.Active || sw == 0) return
		val svc = MirrorAccessibilityService.instance.value ?: return
		if (e.actionMasked == MotionEvent.ACTION_DOWN) {
			screen?.wake()
			// The default display is aspect-fit and centred in the virtual display.
			val b = svc.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
			val dw = b.width().toFloat()
			val dh = b.height().toFloat()
			val s = min(sw / dw, sh / dh)
			matrix.setTranslate((dw * s - sw) / 2, (dh * s - sh) / 2)
			matrix.postScale(1 / s, 1 / s)
		}
		val c = MotionEvent.obtain(e)
		c.transform(matrix)
		svc.inject(c)
		c.recycle()
	}

	/** Phone back. */
	fun back() {
		backAt = uptimeMillis()
		MirrorAccessibilityService.instance.value?.back()
	}

	/**
	 * A Back that came to the car window: a car key, or a [back] that missed the phone, because a car key makes the car
	 * display the focused one. The latter is repeated once the phone is focused again.
	 */
	fun carBack() {
		if (refocus?.isActive == true) return
		if (uptimeMillis() - backAt > MISS_TIME) return back()
		refocus =
			scope?.launch {
				start()
				delay(REFOCUS_DELAY)
				back()
				// If it misses again, it is dropped above instead of looping.
				delay(MISS_TIME)
			}
	}

	private fun launch(app: ComponentName) {
		MirrorAccessibilityService.instance.value?.launch(
			Intent(Intent.ACTION_MAIN)
				.addCategory(Intent.CATEGORY_LAUNCHER)
				.setComponent(app)
				.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
		)
	}

	/** Applies MirrorPrefs while Active; rotation Auto and the resolution need the car surface size. */
	private fun update() {
		if (_state.value != MirrorState.Active) return
		val p = MirrorPrefs
		val known = sw > 0
		screen?.apply(
			if (p.dim) p.dimLevel / 100f else null,
			p.wakeTimeout * 1000L,
			p.keepScreenOn,
			when (p.rotation) {
				Rotation.Auto -> {
					when {
						!known -> SCREEN_ORIENTATION_UNSPECIFIED
						sw > sh -> SCREEN_ORIENTATION_LANDSCAPE
						else -> SCREEN_ORIENTATION_PORTRAIT
					}
				}

				Rotation.Landscape -> {
					SCREEN_ORIENTATION_LANDSCAPE
				}

				Rotation.Portrait -> {
					SCREEN_ORIENTATION_PORTRAIT
				}

				Rotation.Off -> {
					SCREEN_ORIENTATION_UNSPECIFIED
				}
			}
		)
		if (!known || !DisplaySize.isAvailable(ctx)) return
		when {
			p.resolution == Resolution.Auto -> {
				DisplaySize.set(ctx, DisplaySize.auto(DisplaySize.natural(ctx), sw, sh))
			}

			p.resolution == Resolution.Manual && p.width > 0 && p.height > 0 -> {
				DisplaySize.set(ctx, DisplaySize.manual(DisplaySize.natural(ctx), p.width, p.height))
			}

			else -> {
				DisplaySize.restore()
			}
		}
	}
}
