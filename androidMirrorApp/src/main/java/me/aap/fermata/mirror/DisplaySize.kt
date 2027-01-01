package me.aap.fermata.mirror

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display.DEFAULT_DISPLAY
import java.lang.reflect.Method
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import me.aap.fermata.core.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass

internal object DisplaySize {
	private const val CLEAR = "clear"

	/** The hidden IWindowManager; its setters require WRITE_SECURE_SETTINGS. */
	@SuppressLint("PrivateApi", "BlockedPrivateApi")
	private class Wm {
		private val obj: Any
		private val setM: Method
		private val clearM: Method
		private val baseM: Method
		private val initialM: Method

		init {
			// setForcedDisplaySize/clearForcedDisplaySize are not @UnsupportedAppUsage: blocked by the non-SDK policy.
			HiddenApiBypass.addHiddenApiExemptions("Landroid/view/IWindowManager;", "Landroid/view/WindowManagerGlobal;")
			val cls = Class.forName("android.view.IWindowManager")
			val int = Int::class.java
			obj = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
			setM = cls.getMethod("setForcedDisplaySize", int, int, int)
			clearM = cls.getMethod("clearForcedDisplaySize", int)
			baseM = cls.getMethod("getBaseDisplaySize", int, Point::class.java)
			initialM = cls.getMethod("getInitialDisplaySize", int, Point::class.java)
		}

		fun set(w: Int, h: Int) {
			setM.invoke(obj, DEFAULT_DISPLAY, w, h)
		}

		fun clear() {
			clearM.invoke(obj, DEFAULT_DISPLAY)
		}

		fun base() = Point().also { baseM.invoke(obj, DEFAULT_DISPLAY, it) }

		fun initial() = Point().also { initialM.invoke(obj, DEFAULT_DISPLAY, it) }
	}

	/** The last size forced by [set]: WMS may adjust it, so the base size is not comparable. */
	private var last: Size? = null

	private val wm by lazy(LazyThreadSafetyMode.NONE) {
		runCatching { Wm() }.onFailure { Log.e(it) { "IWindowManager is unavailable" } }.getOrNull()
	}

	/** WRITE_SECURE_SETTINGS granted and the hidden API reachable. */
	fun isAvailable(ctx: Context) = ctx.checkSelfPermission(WRITE_SECURE_SETTINGS) == PERMISSION_GRANTED && wm != null

	/** Of the default display in its natural orientation: the physical size of the current mode. */
	fun natural(ctx: Context): Size =
		ctx.getSystemService(DisplayManager::class.java).getDisplay(DEFAULT_DISPLAY).mode.let {
			Size(it.physicalWidth, it.physicalHeight)
		}

	/** In [natural]'s orientation, with the aspect ratio of the car surface [w]x[h]: [natural]'s long side kept if the
	 * car is relatively wider, its short side otherwise. Even sides. */
	fun auto(natural: Size, w: Int, h: Int): Size {
		if (w <= 0 || h <= 0) return natural
		val l = max(natural.width, natural.height).toDouble()
		val s = min(natural.width, natural.height).toDouble()
		val a = max(w, h).toDouble() / min(w, h)
		val even = { v: Double -> (v / 2).roundToInt() * 2 }
		val long: Int
		val short: Int
		if (a * s > l) {
			long = even(l)
			short = even(l / a)
		} else {
			long = even(s * a)
			short = even(s)
		}
		return if (natural.width < natural.height) Size(short, long) else Size(long, short)
	}

	/** [w]x[h] as entered, sides swapped to [natural]'s orientation. */
	fun manual(natural: Size, w: Int, h: Int): Size = when {
		w <= 0 || h <= 0 -> natural
		(w < h) == (natural.width < natural.height) -> Size(w, h)
		else -> Size(h, w)
	}

	/** Forces the default display size, first saving (and flushing) the current state to MirrorPrefs.savedSize unless
	 * already saved. No-op if equal to the current size. False on failure. */
	fun set(ctx: Context, size: Size): Boolean {
		if (size == last) return true
		if (!isAvailable(ctx)) return false
		val wm = wm!!
		return try {
			val base = wm.base()
			if (base.x == size.width && base.y == size.height) return true
			if (MirrorPrefs.savedSize.isEmpty()) {
				MirrorPrefs.savedSize = if (base == wm.initial()) CLEAR else "${base.x},${base.y}"
				MirrorPrefs.flush()
			}
			wm.set(size.width, size.height)
			last = size
			true
		} catch (e: Exception) {
			Log.e(e) { "Failed to set display size $size" }
			false
		}
	}

	/** Restores the saved state, if any, and clears it. Also at app start, after a crash.
	 * On failure the saved state is kept, so that the next app start retries. */
	fun restore() {
		last = null
		val saved = MirrorPrefs.savedSize
		if (saved.isEmpty()) return
		val wm = wm ?: return
		try {
			if (saved == CLEAR) wm.clear() else saved.split(',').let { (w, h) -> wm.set(w.toInt(), h.toInt()) }
			MirrorPrefs.savedSize = ""
			MirrorPrefs.flush()
		} catch (e: Exception) {
			Log.e(e) { "Failed to restore display size $saved" }
		}
	}
}
