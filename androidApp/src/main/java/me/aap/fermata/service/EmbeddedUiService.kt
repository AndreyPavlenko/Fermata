@file:OptIn(ExperimentalComposeUiApi::class)

package me.aap.fermata.service

import android.app.Presentation
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import me.aap.fermata.AndroidApp
import me.aap.fermata.AndroidPlatform
import me.aap.fermata.app.FermataApp
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.component.FocusedWindow
import me.aap.fermata.ui.component.LocalCarKeyboard

internal const val COMPANION = "me.aap.fermata.companion"

class EmbeddedUiService :
	Service(),
	LifecycleOwner,
	ViewModelStoreOwner,
	SavedStateRegistryOwner,
	NavigationEventDispatcherOwner,
	ActivityResultRegistryOwner {
	private val registry = LifecycleRegistry(this)
	private val saved = SavedStateRegistryController.create(this)
	private var host: SurfaceControlViewHost? = null
	private var mirror: VirtualDisplay? = null
	private var presentation: Presentation? = null
	private var touchTarget: View? = null
	private var keyboard: EmbeddedKeyboard? = null
	private var companion: CompanionKeyboard? = null
	private var carContext: Context? = null
	private var width = 0
	private var height = 0
	private var dpi = 0
	private var shown = true
	private var mediaService: AutoCloseable? = null
	override val lifecycle: Lifecycle get() = registry
	override val viewModelStore = ViewModelStore()
	override val savedStateRegistry get() = saved.savedStateRegistry
	override val navigationEventDispatcher = NavigationEventDispatcher { AndroidPlatform.dispatchBack() }

	override val activityResultRegistry = CancellingResultRegistry()

	private val messenger =
		Messenger(
			Handler(Looper.getMainLooper()) { msg ->
				if (packageManager.getPackagesForUid(msg.sendingUid)?.contains(COMPANION) == true) {
					when (msg.what) {
						1 -> back()
						2 -> resize(msg.data)
						3 -> mirror?.let { insetKeyboard(it.display.displayId, msg.arg1) }
						4 -> if (host != null) setShown(msg.arg1 != 0)
						else -> attach(msg)
					}
				} else {
					Log.e { "Rejected embedding by uid ${msg.sendingUid}" }
				}
				true
			}
		)

	override fun onCreate() {
		super.onCreate()
		saved.performRestore(null)
		registry.currentState = Lifecycle.State.RESUMED
		// bindService works while the phone is locked, unlike startService.
		mediaService = bindMediaService(this)
	}

	override fun onBind(intent: Intent): IBinder = messenger.binder

	override fun onUnbind(intent: Intent): Boolean {
		release()
		return false
	}

	override fun onDestroy() {
		mediaService?.close()
		mediaService = null
		registry.currentState = Lifecycle.State.DESTROYED
		viewModelStore.clear()
		super.onDestroy()
	}

	private fun release() {
		dismiss()
		mirror?.release()
		mirror = null
		host?.release()
		host = null
		touchTarget = null
	}

	private fun dismiss() {
		keyboard?.hide()
		keyboard = null
		if (AndroidApp.car === carContext) AndroidApp.car = null
		carContext = null
		presentation?.dismiss()
		presentation = null
	}

	private fun setSize(data: Bundle) {
		width = data.getInt("w")
		height = data.getInt("h")
		dpi = (data.getFloat("density") * 160).toInt()
	}

	/** As a stopped activity: without its window the pages know that they are hidden, and the video surface is recreated. */
	private fun setShown(shown: Boolean) {
		this.shown = shown
		registry.currentState = if (shown) Lifecycle.State.RESUMED else Lifecycle.State.CREATED
		presentation?.run { if (shown) show() else hide() }
	}

	// The presentation context bakes the size and density into its configuration, so it is recreated.
	private fun resize(data: Bundle) {
		val host = host ?: return
		setSize(data)
		Log.i { "Resizing to ${width}x$height, dpi=$dpi" }
		host.relayout(width, height)
		mirror?.let {
			dismiss()
			it.resize(width, height, dpi)
			present(it.display)
		}
	}

	private fun attach(msg: Message) {
		val data = msg.data
		val dm = getSystemService(DisplayManager::class.java)
		val shared = dm.getDisplay(data.getInt("display"))
		release()
		setShown(true)
		setSize(data)
		companion = if (data.getBoolean("keyboard")) CompanionKeyboard(msg.replyTo) else null
		Log.i { "Embedding on display ${data.getInt("display")}, accessible=${shared != null}, ${width}x$height, dpi=$dpi" }
		val view =
			SurfaceView(this).apply {
				setZOrderOnTop(true)
				setOnTouchListener { _, e ->
					forward(e)
					true
				}
				holder.addCallback(
					object : SurfaceHolder.Callback {
						// A recreated surface goes to the existing display, which keeps the app shown on it.
						override fun surfaceCreated(holder: SurfaceHolder) {
							mirror?.let { it.surface = holder.surface } ?: run {
								mirror =
									dm
										.createVirtualDisplay(
											"FermataCar",
											width,
											height,
											dpi,
											holder.surface,
											DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
										).also { present(it.display) }
							}
						}

						override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit

						override fun surfaceDestroyed(holder: SurfaceHolder) {
							mirror?.surface = null
						}
					}
				)
			}
		host =
			SurfaceControlViewHost(this, shared ?: dm.getDisplay(Display.DEFAULT_DISPLAY), data.getBinder("host")).apply {
				setView(view, width, height)
				msg.replyTo.send(
					Message.obtain().apply {
						obj = surfacePackage
						arg1 = 1 // Knows message 4. The older versions take an unknown one for a new embedding.
					}
				)
			}
	}

	private fun present(display: Display) {
		val (w, h) = width to height
		val config = AndroidApp.get().config
		val theme = android.R.style.Theme_Material_Light_NoActionBar
		// A display context of a service keeps the phone's density, which Compose and WebView read from the context.
		// Only the differences: a copy of the phone's configuration brings its window bounds, thus its display size.
		// It also keeps the phone's window bounds, which size the dialogs. Only a window context has those of the display,
		// and only while it is referenced, thus it is the base: a configuration context made of it does not hold it.
		val base = createDisplayContext(
			display
		).createWindowContext(WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION, null)
		val ctx =
			object : ContextThemeWrapper(base, theme), CarInput {
				override val isInputActive = false // The keyboard window never takes the focus.

				override fun startInput(editor: View) {
					keyboard?.start(editor)
				}
			}
		ctx.applyOverrideConfiguration(
			Configuration().apply {
				densityDpi = dpi
				screenWidthDp = w * 160 / dpi
				screenHeightDp = h * 160 / dpi
				smallestScreenWidthDp = minOf(screenWidthDp, screenHeightDp)
				orientation = if (w > h) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
			}
		)
		carContext = ctx
		AndroidApp.car = ctx
		presentation =
			Presentation(ctx, display, theme).apply {
				val root = window!!.decorView.apply { setOwners(this@EmbeddedUiService) }
				val input =
					EmbeddedKeyboard(ctx, { root.applicationWindowToken }, { it.setOwners(this@EmbeddedUiService) }, companion)
				keyboard = input
				setContentView(
					ComposeView(ctx).apply {
						setContent {
							CompositionLocalProvider(
								LocalActivityResultRegistryOwner provides this@EmbeddedUiService,
								LocalSoftwareKeyboardController provides input,
								LocalCarKeyboard provides input
							) {
								InterceptPlatformTextInput(input) { FocusedWindow { FermataApp(config) } }
							}
						}
					}
				)
				if (shown) show()
			}
	}

	private fun back() {
		val input = keyboard
		if (input?.isShown == true) return input.hide()
		val id = mirror?.display?.displayId ?: return
		windowsOn(id, presentation?.window?.decorView).dispatchBack(AndroidPlatform::dispatchBack)
	}

	// Input cannot be injected into another display without INJECT_EVENTS, so it goes directly to the app's own windows.
	private fun forward(e: MotionEvent) {
		if (e.actionMasked ==
			MotionEvent.ACTION_DOWN
		) {
			touchTarget = mirror?.display?.let { windowsOn(it.displayId).windowAt(e.x, e.y) }
		}
		val target = touchTarget ?: return
		val at = IntArray(2).also(target::getLocationOnScreen)
		val event = MotionEvent.obtain(e)
		event.offsetLocation(-at[0].toFloat(), -at[1].toFloat())
		target.dispatchTouchEvent(event)
		event.recycle()
		if (e.actionMasked == MotionEvent.ACTION_UP) companion?.sync()
	}
}
