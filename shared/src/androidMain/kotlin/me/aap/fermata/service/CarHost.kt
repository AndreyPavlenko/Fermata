package me.aap.fermata.service

import android.app.Activity
import android.graphics.Insets
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.setViewTreeNavigationEventDispatcherOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import me.aap.fermata.core.service.MicStream

/** Implemented by the car contexts whose WebView input cannot use the system keyboard. */
interface CarInput {
	val isInputActive: Boolean

	fun startInput(editor: View)
}

/** Implemented by the car contexts that can record from the car microphone. */
interface CarMic {
	/** A started recording, or null when the car has no usable microphone. */
	fun openMic(): MicStream?
}

/** System pickers cannot open on the car display. */
class CancellingResultRegistry : ActivityResultRegistry() {
	override fun <I, O> onLaunch(
		requestCode: Int,
		contract: ActivityResultContract<I, O>,
		input: I,
		options: ActivityOptionsCompat?
	) {
		dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
	}
}

/** Compose resolves its owners from the window root. */
fun <T> View.setOwners(
	owner: T
) where T : LifecycleOwner, T : ViewModelStoreOwner, T : SavedStateRegistryOwner, T : NavigationEventDispatcherOwner {
	setViewTreeLifecycleOwner(owner)
	setViewTreeViewModelStoreOwner(owner)
	setViewTreeSavedStateRegistryOwner(owner)
	setViewTreeNavigationEventDispatcherOwner(owner)
}

val View.isFocusableWindow
	get() = (layoutParams as? WindowManager.LayoutParams)?.flags?.and(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0

/** The car host delivers input only to its main window, so the app's other windows on [displayId] get it from there. */
fun windowsOn(displayId: Int?, except: View? = null): List<View> =
	WindowInspector.getGlobalWindowViews().filter { it !== except && it.isShown && it.display?.displayId == displayId }

/** The keyboard, which the system does not report to the windows on [displayId], covers their bottom [height] pixels. */
fun insetKeyboard(displayId: Int?, height: Int) {
	val insets =
		WindowInsets
			.Builder()
			.setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, height))
			.setVisible(WindowInsets.Type.ime(), height > 0)
			.build()
	windowsOn(displayId).forEach { it.dispatchApplyWindowInsets(insets) }
}

/** The top window under the point, but non-focusable ones, such as text selection handles, only where they are. */
fun List<View>.windowAt(x: Float, y: Float) = lastOrNull { v ->
	v.isFocusableWindow ||
		IntArray(2).also(v::getLocationOnScreen).let { (l, t) ->
			x >= l && x < l + v.width && y >= t && y < t + v.height
		}
}

/** The top window that takes the keys, such as a dialog. */
fun List<View>.popup() = lastOrNull { it.isFocusableWindow }

/** Back closes the top focusable window, such as a dialog, before it reaches the app. */
fun List<View>.dispatchBack(fallback: () -> Unit) {
	val popup = popup() ?: return fallback()
	popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
	popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
}
