package me.aap.fermata.auto

import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_LEFT
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import android.view.KeyEvent.KEYCODE_MEDIA_PLAY
import android.view.KeyEvent.KEYCODE_VOLUME_UP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CarKeysTest {
	private var keyboard = false
	private var handles = false
	private var popup = false
	private var popupFocused = 0
	private var previews = false
	private var backs = 0
	private val keys =
		CarKeys<Unit>(
			{ keyboard.also { keyboard = false } },
			{ popup },
			{ popupFocused++ },
			{ previews },
			{ handles },
			{ backs++ }
		)

	private fun down(code: Int, repeat: Boolean = false): Boolean {
		keys.dispatch(code)
		return keys.down(code, Unit, repeat)
	}

	@Test
	fun backClosesOnlyTheKeyboardFirst() {
		keyboard = true
		assertTrue(down(KEYCODE_BACK))
		assertTrue(keys.up(KEYCODE_BACK, Unit))
		assertFalse(keyboard)
		assertEquals(0, backs)
		assertTrue(down(KEYCODE_BACK))
		assertTrue(keys.up(KEYCODE_BACK, Unit))
		assertEquals(1, backs)
	}

	@Test
	fun backNeedsNoUpAndIgnoresRepeats() {
		assertTrue(down(KEYCODE_BACK))
		assertTrue(down(KEYCODE_BACK, true))
		assertEquals(1, backs)
		assertTrue(down(KEYCODE_BACK))
		assertEquals(2, backs)
	}

	@Test
	fun upOfHandledDownIsHandled() {
		keys.dispatch(KEYCODE_DPAD_RIGHT) // Handled by the views.
		assertTrue(keys.up(KEYCODE_DPAD_RIGHT, Unit))
		handles = true
		assertTrue(down(KEYCODE_DPAD_RIGHT))
		handles = false
		assertTrue(keys.up(KEYCODE_DPAD_RIGHT, Unit))
	}

	@Test
	fun unhandledKeyLeavesTheApp() {
		assertFalse(down(KEYCODE_DPAD_RIGHT))
		assertFalse(keys.up(KEYCODE_DPAD_RIGHT, Unit))
	}

	@Test
	fun popupKeepsTheFocus() {
		popup = true
		listOf(KEYCODE_DPAD_UP, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_LEFT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER).forEach {
			assertTrue(down(it))
			assertTrue(keys.up(it, Unit))
		}
		assertEquals(5, popupFocused)
		listOf(KEYCODE_MEDIA_PLAY, KEYCODE_VOLUME_UP).forEach {
			assertFalse(down(it))
			assertFalse(keys.up(it, Unit))
		}
		assertEquals(5, popupFocused)
		handles = true
		assertTrue(down(KEYCODE_DPAD_RIGHT))
		assertEquals(5, popupFocused)
	}

	/** Else the views move the focus, e.g. in the rail, instead of showing the hidden video controls. */
	@Test
	fun appGetsKeysBeforeTheViews() {
		var seen = 0

		fun views(code: Int) = keys.views(code, Unit) {
			seen++
			true
		}
		previews = true
		assertTrue(views(KEYCODE_DPAD_CENTER))
		assertEquals(0, seen)
		previews = false
		assertTrue(views(KEYCODE_DPAD_CENTER))
		assertEquals(1, seen)
		assertFalse(views(KEYCODE_BACK))
		popup = true
		previews = true
		assertFalse(views(KEYCODE_DPAD_CENTER))
		assertEquals(1, seen)
	}

	/** Car window heights measured with 800x480, 1280x720 and 1920x1080 screens. */
	@Test
	fun keyboardInsetLeavesTheVisiblePart() {
		assertEquals(220, keyboardInset(400, 1f))
		assertEquals(330, keyboardInset(600, 1.5f))
		assertEquals(300, keyboardInset(720, 1f))
		assertEquals(450, keyboardInset(1056, 1.5f))
		assertEquals(0, keyboardInset(0, 1f))
	}
}
