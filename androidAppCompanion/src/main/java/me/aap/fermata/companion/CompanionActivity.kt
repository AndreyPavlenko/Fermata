package me.aap.fermata.companion

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceControlViewHost.SurfacePackage
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import me.aap.fermata.auto.immersive

class CompanionActivity : Activity() {
	private lateinit var surface: SurfaceView
	private lateinit var editor: Editor
	private var bound = false
	private var main: Messenger? = null
	private var sentW = 0
	private var sentH = 0
	private var started = false

	/** Whether the main app knows the message of [sendShown]: an older one would embed itself anew. */
	private var tellsShown = false

	private val replies =
		Messenger(
			Handler(Looper.getMainLooper()) { msg ->
				when (msg.what) {
					1 -> editor.show(msg.data)

					2 -> editor.hide()

					3 -> editor.select(msg.data)

					else ->
						(msg.obj as? SurfacePackage)?.let {
							surface.setChildSurfacePackage(it)
							tellsShown = msg.arg1 > 0
							if (!started) sendShown()
						}
				}
				true
			}
		)

	private val connection =
		object : ServiceConnection {
			override fun onServiceConnected(name: ComponentName, service: IBinder) {
				main = Messenger(service)
				send(
					Message.obtain().apply {
						replyTo = replies
						data =
							Bundle().apply {
								// SurfaceControlViewHost(Context, Display, IBinder) is the only pre-API 35 form.
								@Suppress("DEPRECATION")
								putBinder("host", surface.hostToken)
								putInt("display", surface.display.displayId)
								// Before API 35 Android Auto cannot allow the keyboard on its display, so it opens on the phone.
								putBoolean("keyboard", Build.VERSION.SDK_INT >= 35)
								putSize(surface.width, surface.height)
							}
					}
				)
			}

			// The main app's process is gone, e.g. the user selected Exit in its menu. A new launch binds again.
			override fun onServiceDisconnected(name: ComponentName) = disconnect()

			override fun onBindingDied(name: ComponentName) = disconnect()
		}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		surface =
			SurfaceView(this).apply {
				setZOrderOnTop(true)
				isFocusableInTouchMode = true
				holder.addCallback(
					object : SurfaceHolder.Callback {
						override fun surfaceCreated(holder: SurfaceHolder) {
							if (bound) return
							bound =
								listOf("me.aap.fermata.aa", "me.aap.fermata").any {
									bindService(
										Intent().setClassName(it, "me.aap.fermata.service.EmbeddedUiService"),
										connection,
										BIND_AUTO_CREATE
									).also { ok -> if (!ok) unbindService(connection) }
								}
							if (!bound) Log.e("CompanionActivity", "Failed to bind EmbeddedUiService")
						}

						override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
							if (w <= 0 || h <= 0 || (w == sentW && h == sentH)) return
							send(
								Message.obtain().apply {
									what = 2
									data = Bundle().apply { putSize(w, h) }
								}
							)
						}

						override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
					}
				)
			}
		editor = Editor()
		setContentView(
			FrameLayout(this).apply {
				addView(editor)
				addView(surface)
				setOnApplyWindowInsetsListener { _, insets ->
					editor.inset(insets.getInsets(WindowInsets.Type.ime()).bottom)
					insets
				}
			}
		)
		immersive()
		if (Build.VERSION.SDK_INT >=
			33
		) {
			onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back)
		}
	}

	override fun onStart() {
		super.onStart()
		started = true
		sendShown()
	}

	override fun onStop() {
		started = false
		sendShown()
		super.onStop()
	}

	private fun sendShown() {
		if (tellsShown) send(Message.obtain(null, 4, if (started) 1 else 0, 0))
	}

	// Below API 33 only: the callback above handles back there.
	override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
		if (Build.VERSION.SDK_INT >= 33 || keyCode != KeyEvent.KEYCODE_BACK) return super.onKeyUp(keyCode, event)
		back()
		return true
	}

	private fun Bundle.putSize(w: Int, h: Int) {
		sentW = w
		sentH = h
		putInt("w", w)
		putInt("h", h)
		putFloat("density", resources.displayMetrics.density)
	}

	private fun send(msg: Message) {
		val target = main ?: return
		try {
			target.send(msg)
		} catch (_: RemoteException) {
			disconnect()
		}
	}

	private fun disconnect() {
		main = null
		unbind()
		finish()
	}

	private fun unbind() {
		if (!bound) return
		bound = false
		unbindService(connection)
	}

	private fun back() = send(Message.obtain().apply { what = 1 })

	override fun onDestroy() {
		unbind()
		editor.release()
		super.onDestroy()
	}

	/** Behind the surface: connects the system keyboard to the editor of the main app. */
	private inner class Editor : View(this) {
		private val manager = getSystemService(InputMethodManager::class.java)
		private val thread = HandlerThread("Input").apply { start() }
		private val handler = Handler(thread.looper)
		private var info = EditorInfo()
		private var remote: IBinder? = null
		private var pending = false
		private var height = 0

		init {
			isFocusableInTouchMode = true
			defaultFocusHighlightEnabled = false
		}

		@Suppress("DEPRECATION") // The typed getter requires API 33.
		fun show(data: Bundle) {
			info = data.getParcelable("info") ?: return
			remote = data.getBinder("connection")
			pending = height == 0
			requestFocus()
			manager.restartInput(this)
			manager.showSoftInput(this, 0)
		}

		override fun onWindowFocusChanged(focus: Boolean) {
			super.onWindowFocusChanged(focus)
			if (!focus) {
				// A tap gives the focus to the embedded window. The surface returns it on losing its own view focus.
				surface.requestFocus()
				requestFocus()
			} else if (pending) {
				post { manager.showSoftInput(this, 0) }
			} else if (remote == null && height > 0) {
				post { manager.hideSoftInputFromWindow(windowToken, 0) }
			}
		}

		/** Only the changes are sent: a main app without the keyboard support does not know this message. */
		fun inset(bottom: Int) {
			if (bottom == height) return
			height = bottom
			pending = false
			send(Message.obtain(null, 3, bottom, 0))
		}

		fun hide() {
			remote = null
			pending = false
			manager.hideSoftInputFromWindow(windowToken, 0)
			manager.restartInput(this)
		}

		fun select(data: Bundle) {
			if (data.getBinder("connection") !== remote) return
			val (start, end, from, to) = data.getIntArray("selection") ?: return
			manager.updateSelection(this, start, end, from, to)
		}

		fun release() = thread.quit()

		override fun onCheckIsTextEditor() = remote != null

		override fun onCreateInputConnection(out: EditorInfo): InputConnection? {
			val target = remote ?: return null
			out.inputType = info.inputType
			out.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
			out.privateImeOptions = info.privateImeOptions
			out.actionLabel = info.actionLabel
			out.actionId = info.actionId
			out.hintText = info.hintText
			out.initialSelStart = info.initialSelStart
			out.initialSelEnd = info.initialSelEnd
			out.initialCapsMode = info.initialCapsMode
			val type = InputConnection::class.java
			return Proxy.newProxyInstance(type.classLoader, arrayOf(type), RemoteCalls(target, handler)) as InputConnection
		}
	}
}

/** Sends the [InputConnection] calls to the main app and waits for the results, so they are made on [handler]. */
private class RemoteCalls(private val remote: IBinder, private val handler: Handler) : InvocationHandler {
	override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? = when (method.name) {
		"getHandler" -> handler

		// Optional and not parcelable.
		"takeSnapshot" -> null

		// The system closes it after connecting again, e.g. on a focus change, but the remote one is still in use.
		"closeConnection" -> null

		"equals" -> proxy === args?.get(0)

		"hashCode" -> System.identityHashCode(proxy)

		"toString" -> "RemoteCalls"

		else ->
			call(method.name, args ?: emptyArray()) ?: when (method.returnType) {
				Boolean::class.java -> false
				Int::class.java -> 0
				else -> null
			}
	}

	private fun call(name: String, args: Array<Any?>): Any? {
		val data = Parcel.obtain()
		val reply = Parcel.obtain()
		return try {
			data.writeString(name)
			data.writeArray(args)
			remote.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
			reply.readValue(javaClass.classLoader)
		} catch (e: Exception) { // The main app is gone, or an argument is not parcelable.
			Log.e("CompanionActivity", "$name failed", e)
			null
		} finally {
			data.recycle()
			reply.recycle()
		}
	}
}
