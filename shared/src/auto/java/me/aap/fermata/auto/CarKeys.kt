package me.aap.fermata.auto

import android.view.KeyEvent

/**
 * Routes the car keys. [closeKeyboard] returns false if the keyboard is not open. [onPreviewKey] gets a key before the
 * views, [onKey] the one they did not handle. [focusPopup] lets the D-pad into the popup, which ignored its key.
 */
internal class CarKeys<E>(
	private val closeKeyboard: () -> Boolean,
	private val hasPopup: () -> Boolean,
	private val focusPopup: () -> Unit,
	private val onPreviewKey: (E) -> Boolean,
	private val onKey: (E) -> Boolean,
	private val onBack: (E) -> Unit
) {
	private val handled = HashSet<Int>()

	/** A down enters the window: the views handle it, unless it gets to [down]. */
	fun dispatch(code: Int) {
		handled += code
	}

	/** The key reaches the [views] of the app. Back and the keys of a popup are handled in [down] and [up]. */
	fun views(code: Int, event: E, views: (E) -> Boolean) =
		code != KeyEvent.KEYCODE_BACK && !hasPopup() && (onPreviewKey(event) || views(event))

	/** Back acts on the down: when no window has the input focus, the host sends the up to its own side bar. */
	fun down(code: Int, event: E, repeat: Boolean): Boolean {
		if (code != KeyEvent.KEYCODE_BACK) {
			if (onKey(event)) return true
			// The host would move the focus out of the app, leaving the popup open.
			if (code in dpad && hasPopup()) {
				focusPopup()
				return true
			}
			handled -= code
			return false
		}
		// A tap in the app returns the input focus from the open keyboard, which then does not get the key.
		if (!repeat && !closeKeyboard()) onBack(event)
		return true
	}

	/** The host moves the focus to the next window on an unhandled up, even if its down was handled. */
	fun up(code: Int, event: E): Boolean {
		val result = onKey(event)
		return handled.remove(code) || result || code == KeyEvent.KEYCODE_BACK
	}

	private companion object {
		val dpad = KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER
	}
}
