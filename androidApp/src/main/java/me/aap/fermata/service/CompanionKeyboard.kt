package me.aap.fermata.service

import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.RemoteException
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import me.aap.fermata.core.util.Log

/** These actions focus another field, which keeps the keyboard. */
private val moves = arrayOf<Any?>(EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_PREVIOUS)

internal fun InputConnection.deleteBack() =
	if (getSelectedText(0).isNullOrEmpty()) deleteSurroundingTextInCodePoints(1, 0) else commitText("", 1)

/** The system keyboard, opened by the companion on its own display and connected to an editor of this app. */
internal class CompanionKeyboard(private val companion: Messenger) {
	private val main = Handler(Looper.getMainLooper())
	private var connection: RemoteConnection? = null

	fun show(info: EditorInfo, target: InputConnection) {
		val remote = RemoteConnection(target)
		connection = remote
		send(1) {
			data =
				Bundle().apply {
					putParcelable("info", info)
					putBinder("connection", remote)
				}
		}
	}

	fun hide() {
		if (connection == null) return
		connection = null
		send(2)
	}

	/** Reports a selection changed by the app: its own reports go to the input method of the private display. */
	fun sync() = connection?.sync()

	private fun send(code: Int, init: Message.() -> Unit = {}) = try {
		companion.send(Message.obtain(null, code).apply(init))
	} catch (ex: RemoteException) {
		Log.e(ex) { "Companion is gone" }
	}

	/** Runs the [InputConnection] calls, received by name from the companion, on the thread of the [target]. */
	private inner class RemoteConnection(private val target: InputConnection) : Binder() {
		private val handler = target.handler ?: main
		private val report = Runnable(::reportSelection)
		private var batch = 0

		// The composed text: the keyboard drops it if a report does not include it.
		private var composing: IntRange? = null

		fun sync() {
			handler.removeCallbacks(report)
			handler.post(report)
		}

		override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
			if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
			val name = data.readString()!!

			@Suppress("DEPRECATION") // The typed one requires API 33.
			val args = data.readArray(javaClass.classLoader)!!
			val call = FutureTask { call(name, args) }
			handler.post(call)
			val result = runCatching { call.get(1, TimeUnit.SECONDS) }.onFailure { Log.e(it) { "$name failed" } }
			reply?.writeValue(result.getOrNull())
			return true
		}

		private fun call(name: String, args: Array<Any?>): Any? {
			val method = InputConnection::class.java.methods.first { it.name == name && it.parameterCount == args.size }
			if (name.startsWith("get")) return method.invoke(target, *args)
			val key = args.singleOrNull() as? KeyEvent
			if (key?.keyCode == KeyEvent.KEYCODE_DEL) {
				// Compose drops the key events of a window without the focus.
				if (key.action == KeyEvent.ACTION_DOWN) target.deleteBack()
				composing = null
				sync()
				return true
			}
			when (name) {
				"setComposingText" -> {
					val sel = selection() // Also drops a stale range.
					val start = composing?.first ?: sel?.first
					val len = (args[0] as CharSequence).length
					composing = if (start == null || len == 0) null else start..start + len
				}

				"setComposingRegion" -> {
					val (a, b) = args[0] as Int to args[1] as Int
					composing = if (a == b) null else minOf(a, b)..maxOf(a, b)
				}

				"finishComposingText", "commitText", "commitCompletion", "sendKeyEvent" -> composing = null

				"beginBatchEdit" -> batch++

				"endBatchEdit" -> batch--
			}
			return method.invoke(target, *args).also {
				sync()
				if (name == "performEditorAction" && args[0] !in moves) main.post { if (connection === this) hide() }
			}
		}

		private fun selection() = target.getExtractedText(ExtractedTextRequest(), 0)?.run {
			// The app may have replaced the text.
			if ((composing?.last ?: 0) > startOffset + (text?.length ?: 0)) composing = null
			startOffset + minOf(selectionStart, selectionEnd)..startOffset + maxOf(selectionStart, selectionEnd)
		}

		private fun reportSelection() {
			if (batch > 0) return
			val sel = selection() ?: return
			val comp = composing ?: -1..-1
			send(3) {
				data =
					Bundle().apply {
						putBinder("connection", this@RemoteConnection)
						putIntArray("selection", intArrayOf(sel.first, sel.last, comp.first, comp.last))
					}
			}
		}
	}
}
