@file:OptIn(ExperimentalComposeUiApi::class)

package me.aap.fermata.auto

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.FrameLayout
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import com.google.android.gms.car.CarActivityHost
import com.google.android.gms.car.input.CarEditable
import kotlinx.coroutines.awaitCancellation
import me.aap.fermata.core.util.Log
import me.aap.fermata.service.CancellingResultRegistry
import me.aap.fermata.service.CarInput
import me.aap.fermata.service.dispatchBack
import me.aap.fermata.service.insetKeyboard
import me.aap.fermata.service.popup
import me.aap.fermata.service.setOwners
import me.aap.fermata.service.windowAt
import me.aap.fermata.service.windowsOn
import me.aap.fermata.ui.AppKeyInput
import me.aap.fermata.ui.component.LocalCarKeyboard

/** Hosts Compose in a car window: it is not an Activity, so this class supplies the Compose owners itself. */
abstract class ComposeCarActivity :
	ContextWrapper(null),
	CarActivityHost.HostedCarActivity,
	LifecycleOwner,
	ViewModelStoreOwner,
	SavedStateRegistryOwner,
	NavigationEventDispatcherOwner,
	ActivityResultRegistryOwner,
	CarInput {
	protected lateinit var carHost: CarActivityHost
		private set
	private val input get() = carHost.inputManager
	private val registry = LifecycleRegistry(this)
	private val saved = SavedStateRegistryController.create(this)
	private lateinit var view: ComposeView
	private var touchTarget: View? = null
	private val keyboard = CarKeyboard()
	private val keys =
		CarKeys<KeyEvent>(
			{ isInputActive.also { if (it) keyboard.hide() } },
			{ popups().popup() != null },
			::focusPopup,
			{ keyboard.onKey(it, view.rootView) || onPreviewKey(it) },
			::key,
			{ popups().dispatchBack { if (!onKey(it)) onBack() } }
		)
	override val isInputActive get() = input.isInputActive
	override val lifecycle: Lifecycle get() = registry
	override val viewModelStore = ViewModelStore()
	override val savedStateRegistry get() = saved.savedStateRegistry
	override val navigationEventDispatcher = NavigationEventDispatcher { onBack() }

	override val activityResultRegistry = CancellingResultRegistry()

	@Composable
	protected abstract fun Content()

	/** Back not taken by a popup. */
	protected abstract fun onBack()

	/** A car key before the views get it. */
	protected open fun onPreviewKey(event: KeyEvent) = false

	/** A car key not taken by a popup. The views do not get Back: Compose may take it as a focus move. */
	protected open fun onKey(event: KeyEvent): Boolean =
		event.keyCode != KeyEvent.KEYCODE_BACK && view.dispatchKeyEvent(event)

	override fun setContext(context: Context) = attachBaseContext(context)

	override fun attach(host: CarActivityHost) {
		carHost = host
	}

	override fun onCreate(state: Bundle?) {
		setTheme(android.R.style.Theme_Material_Light_NoActionBar)
		saved.performRestore(state)
		registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
		carHost.setIgnoreConfigChanges(-1)
		view =
			ComposeView(this).apply {
				setContent {
					CompositionLocalProvider(
						LocalActivityResultRegistryOwner provides this@ComposeCarActivity,
						LocalSoftwareKeyboardController provides keyboard,
						LocalCarKeyboard provides keyboard
					) {
						InterceptPlatformTextInput(keyboard) { this@ComposeCarActivity.Content() }
					}
				}
			}
		// Compose resolves its owners from the window root, so they must be set there before ComposeView attaches.
		carHost.setContentView(
			object : FrameLayout(this) {
				override fun onAttachedToWindow() {
					rootView.setOwners(this@ComposeCarActivity)
					super.onAttachedToWindow()
				}

				// The car keyboard takes the window focus, and the host then clears the focus of the view found here,
				// which would close the keyboard.
				override fun findFocus(): View? = if (keyboard.isEditing) null else super.findFocus()

				// The host also requests the focus back. In the touch mode it would go to the first text field.
				override fun onRequestFocusInDescendants(direction: Int, from: Rect?) =
					hasFocus() || (!isInTouchMode && super.onRequestFocusInDescendants(direction, from))

				override fun dispatchKeyEvent(event: KeyEvent) = keys.views(event.keyCode, event) { super.dispatchKeyEvent(it) }

				override fun dispatchTouchEvent(e: MotionEvent): Boolean {
					if (e.actionMasked == MotionEvent.ACTION_DOWN) touchTarget = popups().windowAt(e.rawX, e.rawY)
					val target = touchTarget ?: return super.dispatchTouchEvent(e)
					val from = IntArray(2).also(::getLocationOnScreen)
					val to = IntArray(2).also(target::getLocationOnScreen)
					val event = MotionEvent.obtain(e)
					event.offsetLocation((from[0] - to[0]).toFloat(), (from[1] - to[1]).toFloat())
					target.dispatchTouchEvent(event)
					event.recycle()
					return true
				}
			}.apply { addView(view) }
		)
		val window = carHost.window
		val host = window.callback
		window.callback =
			object : Window.Callback by host {
				override fun dispatchKeyEvent(event: KeyEvent): Boolean {
					if (event.action == KeyEvent.ACTION_DOWN) keys.dispatch(event.keyCode)
					return host.dispatchKeyEvent(event)
				}

				override fun onWindowFocusChanged(focus: Boolean) {
					host.onWindowFocusChanged(focus)
					// The car keyboard takes the window focus, but a tap in the app may return it with the keyboard open.
					if (focus == isInputActive) return
					insetKeyboard(if (focus) 0 else keyboardInset(view.rootView.height, resources.displayMetrics.density))
				}
			}
	}

	/** Opens the car keyboard for an editor outside of Compose, which supplies its own input connection. */
	override fun startInput(editor: View) = keyboard.start(editor)

	private fun insetKeyboard(height: Int) = insetKeyboard(view.display?.displayId, height)

	private fun popups() = windowsOn(view.display?.displayId, view.rootView)

	override fun onStart() {
		registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
	}

	override fun onResume() {
		registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
	}

	override fun onPause() {
		registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
	}

	override fun onStop() {
		registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
	}

	override fun onDestroy() {
		registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
		viewModelStore.clear()
	}

	override fun onSaveInstanceState(state: Bundle) {
		carHost.onSaveInstanceState(state)
		saved.performSave(state)
	}

	override fun onRestoreInstanceState(state: Bundle) = carHost.onRestoreInstanceState(state)

	/** The host updates the resources, but does not dispatch the change to the views. */
	override fun onConfigurationChanged(config: Configuration?) {
		config?.let(carHost.window.decorView::dispatchConfigurationChanged)
	}

	override fun onKeyDown(code: Int, event: KeyEvent) = keys.down(code, event, event.repeatCount > 0)

	override fun onKeyUp(code: Int, event: KeyEvent) = keys.up(code, event)

	private fun key(event: KeyEvent): Boolean {
		val popup = popups().popup() ?: return onKey(event)
		return keyboard.onKey(event, popup) || popup.dispatchKeyEvent(event)
	}

	/** The system does not focus the popup, so it stays in the touch mode, where only the text fields are focusable. */
	private fun focusPopup() {
		val popup = popups().popup()?.takeIf { it.isInTouchMode } ?: return
		AppKeyInput.own(this)
		AppKeyInput.host?.keyboard?.activate()
		popup.requestFocusFromTouch()
	}

	/** Connects Compose text fields to the car keyboard, which InputMethodManager cannot reach. */
	private inner class CarKeyboard :
		PlatformTextInputInterceptor,
		SoftwareKeyboardController {
		// Each window has its own session, so a field under a dialog keeps its session while the dialog is open.
		private val requests = LinkedHashMap<PlatformTextInputMethodRequest, View>()
		private var editor: View? = null
		private val handler = Handler(Looper.getMainLooper())
		private val close = Runnable(::hide)

		/** Unlike isInputActive, also true after the keyboard is closed, while the field keeps the focus. */
		val isEditing get() = requests.isNotEmpty() || editor?.hasFocus() == true

		fun start(view: View) {
			if (editor === view && input.isInputActive) return
			editor = view
			open()
		}

		/** The host queues the editables and removes one per stop, but none on a restart: Back would find it active for ever. */
		private fun open() {
			handler.removeCallbacks(close)
			if (input.isInputActive) input.stopInput()
			input.startInput(Editable())
		}

		override suspend fun interceptStartInputMethod(
			request: PlatformTextInputMethodRequest,
			nextHandler: PlatformTextInputSession
		): Nothing {
			requests[request] = nextHandler.view
			editor = null
			// The keys go through the fields to the other items, so a field focused by a key waits for OK.
			if (view.isInTouchMode || input.isInputActive) open()
			try {
				awaitCancellation()
			} finally {
				// Posted, so that a field taking over the focus keeps the keyboard open.
				if (requests.keys.last() === request) handler.post(close)
				requests -= request
			}
		}

		override fun show() {
			if (requests.isNotEmpty() && !input.isInputActive) open()
		}

		/** OK on the focused field of the [window]: the field ignores it. */
		fun onKey(event: KeyEvent, window: View): Boolean {
			if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER || requests.values.lastOrNull()?.rootView !== window) return false
			if (event.action == KeyEvent.ACTION_DOWN) show()
			return true
		}

		// The session may end after the car host has gone.
		override fun hide() {
			runCatching { input.stopInput() }.onFailure { Log.e(it) { "Failed to stop car input" } }
			insetKeyboard(0)
		}

		/** One per input: the host ignores a start with the current one, so the next field would type into the last one. */
		private inner class Editable : CarEditable {
			override fun onCreateInputConnection(info: EditorInfo): InputConnection? =
				(editor?.onCreateInputConnection(info) ?: requests.keys.lastOrNull()?.createInputConnection(info))?.let {
					object : InputConnectionWrapper(it, false) {
						// An unpaired batch call of the car keyboard would make Compose hold all later edits. It needs no batches.
						override fun beginBatchEdit() = true

						override fun endBatchEdit() = false

						override fun performEditorAction(action: Int) = super.performEditorAction(action).also { hide() }
					}
				}
		}
	}
}
