@file:OptIn(ExperimentalComposeUiApi::class)

package me.aap.fermata.service

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.awaitCancellation

private val letters = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
private val symbols = listOf("1234567890", "@#$%&-+()/", "*\"':;!?.,")

/**
 * The system keyboard cannot reach the private display, so Compose text fields are connected to the one opened by the
 * companion on its display, or to the built-in one if the companion has no [system] keyboard.
 */
internal class EmbeddedKeyboard(
	private val context: Context,
	private val token: () -> IBinder?,
	private val setup: (View) -> Unit,
	private val system: CompanionKeyboard?
) : PlatformTextInputInterceptor,
	SoftwareKeyboardController {
	// Each window has its own session, so a field under a dialog keeps its session while the dialog is open.
	private val requests = ArrayList<PlatformTextInputMethodRequest>()
	private var connection: InputConnection? = null
	private var info = EditorInfo()
	private var action = EditorInfo.IME_ACTION_NONE
	private var window: View? = null
	private val handler = Handler(Looper.getMainLooper())
	private val close = Runnable(::hide)
	val isShown get() = window != null

	/** Opens the keyboard for an editor outside of Compose, which supplies its own input connection. */
	fun start(editor: View) = connect(editor::onCreateInputConnection).also { if (connection != null) open() }

	override suspend fun interceptStartInputMethod(
		request: PlatformTextInputMethodRequest,
		nextHandler: PlatformTextInputSession
	): Nothing {
		requests += request
		show()
		try {
			awaitCancellation()
		} finally {
			// Posted, so that a field taking over the focus keeps the keyboard open.
			if (requests.last() === request) handler.post(close)
			requests -= request
			requests.lastOrNull()?.let { connect(it::createInputConnection) }
		}
	}

	private fun connect(create: (EditorInfo) -> InputConnection?) {
		info = EditorInfo()
		connection = create(info)
		action =
			if (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) {
				EditorInfo.IME_ACTION_NONE
			} else {
				info.imeOptions and EditorInfo.IME_MASK_ACTION
			}
	}

	override fun show() {
		connect(requests.lastOrNull()?.let { it::createInputConnection } ?: return)
		open()
	}

	private fun open() {
		handler.removeCallbacks(close)
		if (system != null) return system.show(info, connection ?: return)
		if (window != null) return
		val view =
			ComposeView(context).apply {
				setup(this)
				setContent { Keys() }
			}
		context.getSystemService(WindowManager::class.java).addView(
			view,
			WindowManager
				.LayoutParams(
					WindowManager.LayoutParams.MATCH_PARENT,
					WindowManager.LayoutParams.WRAP_CONTENT,
					WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
					WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
					PixelFormat.OPAQUE
				).apply {
					gravity = Gravity.BOTTOM
					token = this@EmbeddedKeyboard.token()
				}
		)
		window = view
	}

	override fun hide() {
		system?.hide()
		window?.let(context.getSystemService(WindowManager::class.java)::removeView)
		window = null
	}

	private fun commit(text: String) {
		connection?.commitText(text, 1)
	}

	private fun delete() {
		connection?.deleteBack()
	}

	private fun enter() {
		if (action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_UNSPECIFIED) return commit("\n")
		connection?.performEditorAction(action)
		hide()
	}

	@Composable
	private fun Keys() {
		var shift by remember { mutableStateOf(false) }
		var sym by remember { mutableStateOf(false) }
		Column(Modifier.fillMaxWidth().background(Color(0xFF202124)).padding(2.dp)) {
			(if (sym) symbols else letters).forEachIndexed { i, row ->
				Row(Modifier.fillMaxWidth(), Arrangement.Center) {
					if (i ==
						2
					) {
						Key(if (shift) Icons.Filled.ArrowDownward else Icons.Filled.ArrowUpward, "Shift", 1.5f) { shift = !shift }
					}
					row.forEach { c ->
						val text = if (shift) c.uppercase() else c.toString()
						Key(text) {
							commit(text)
							shift = false
						}
					}
					if (i == 2) Key(Icons.AutoMirrored.Filled.Backspace, "Delete", 1.5f, ::delete)
				}
			}
			Row(Modifier.fillMaxWidth()) {
				Key(if (sym) "abc" else "123", 1.5f) { sym = !sym }
				Key(Icons.Filled.KeyboardHide, "Hide keyboard", 1.5f, ::hide)
				Key(Icons.Filled.SpaceBar, "Space", 5f) { commit(" ") }
				Key(Icons.AutoMirrored.Filled.KeyboardReturn, "Enter", 2f, ::enter)
			}
		}
	}

	@Composable
	private fun RowScope.Key(text: String, weight: Float = 1f, onClick: () -> Unit) = Key(weight, onClick) {
		BasicText(text, style = TextStyle(Color.White, 16.sp))
	}

	@Composable
	private fun RowScope.Key(icon: ImageVector, description: String, weight: Float, onClick: () -> Unit) =
		Key(weight, onClick) {
			Image(icon, description, colorFilter = ColorFilter.tint(Color.White))
		}

	@Composable
	private fun RowScope.Key(weight: Float, onClick: () -> Unit, content: @Composable () -> Unit) = Box(
		Modifier
			.weight(weight)
			.height(40.dp)
			.padding(2.dp)
			.background(Color(0xFF3C4043))
			.clickable(onClick = onClick),
		Alignment.Center
	) {
		content()
	}
}
