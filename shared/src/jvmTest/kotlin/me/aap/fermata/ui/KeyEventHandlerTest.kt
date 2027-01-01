package me.aap.fermata.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.aap.fermata.core.prefs.PrefStore

@OptIn(ExperimentalCoroutinesApi::class, InternalComposeUiApi::class)
class KeyEventHandlerTest {
	private class MemoryPrefs : PrefStore() {
		private val values = mutableMapOf<String, String>()

		override fun <T> get(key: String, deserializer: (String) -> T) = values[key]?.let(deserializer)

		override fun <T> set(key: String, value: T?, serializer: (T) -> String) {
			if (value == null) values.remove(key) else values[key] = serializer(value)
		}
	}

	private class Owner : LifecycleOwner {
		override val lifecycle: Lifecycle get() = error("Not used")
	}

	private val hosts = mutableListOf<KeyHost>()

	private fun host(owner: LifecycleOwner? = null, keyboard: KeyboardModeState? = null) = KeyHost(owner, keyboard).also {
		hosts += it
		AppKeyInput.add(it)
	}

	@AfterTest
	fun tearDown() = hosts.forEach(AppKeyInput::remove)

	@Test
	fun singleDoubleLongAndRepeat() = runTest {
		val bindings = KeyBindings(MemoryPrefs())
		val events = mutableListOf<KeyAction>()
		val handler = KeyEventHandler(bindings, this, events::add)
		val key = KeyBinding.HeadsetHook
		bindings.set(key, KeyGesture.Long, KeyAction.Next)

		assertTrue(handler.handle(key, true))
		assertTrue(handler.handle(key, true))
		assertTrue(handler.handle(key, false))
		advanceTimeBy(500)
		runCurrent()
		assertEquals(listOf(KeyAction.PlayPause), events)

		handler.handle(key, true)
		handler.handle(key, false)
		advanceTimeBy(200)
		handler.handle(key, true)
		handler.handle(key, false)
		assertEquals(listOf(KeyAction.PlayPause, KeyAction.Stop), events)
		advanceTimeBy(500)
		runCurrent()
		assertEquals(2, events.size)

		handler.handle(key, true)
		advanceTimeBy(1_000)
		runCurrent()
		handler.handle(key, false)
		assertEquals(KeyAction.Next, events.last())
		assertEquals(3, events.size)
		assertFalse(handler.handle(KeyBinding.M, true))
	}

	@Test
	fun lateSecondReleaseIsNotDouble() = runTest {
		val events = mutableListOf<KeyAction>()
		val handler = KeyEventHandler(KeyBindings(MemoryPrefs()), this, events::add)
		handler.handle(KeyBinding.HeadsetHook, true)
		handler.handle(KeyBinding.HeadsetHook, false)
		advanceTimeBy(400)
		handler.handle(KeyBinding.HeadsetHook, true)
		advanceTimeBy(100)
		runCurrent()
		assertEquals(listOf(KeyAction.PlayPause), events)
		handler.handle(KeyBinding.HeadsetHook, false)
		advanceTimeBy(500)
		runCurrent()
		assertEquals(listOf(KeyAction.PlayPause, KeyAction.PlayPause), events)
	}

	@Test
	fun lostReleaseDoesNotBlockOtherKeys() = runTest {
		val events = mutableListOf<KeyAction>()
		val handler = KeyEventHandler(KeyBindings(MemoryPrefs()), this, events::add)
		handler.handle(KeyBinding.MediaPlayPause, true)
		assertTrue(handler.handle(KeyBinding.MediaNext, true))
		assertTrue(handler.handle(KeyBinding.MediaNext, false))
		assertFalse(handler.handle(KeyBinding.MediaPlayPause, false))
		advanceTimeBy(1_500)
		runCurrent()
		assertEquals(listOf(KeyAction.Next), events)
	}

	@Test
	fun eagerKeyActsOnDownUnlessItHasOtherGestures() = runTest {
		val bindings = KeyBindings(MemoryPrefs())
		val events = mutableListOf<KeyAction>()
		val handler = KeyEventHandler(bindings, this, events::add)
		val key = KeyBinding.Back
		assertTrue(handler.handle(key, true, true))
		assertTrue(handler.handle(key, true, true))
		assertEquals(listOf(KeyAction.Back, KeyAction.Back), events)
		assertFalse(handler.handle(key, false))

		bindings.set(key, KeyGesture.Long, KeyAction.Home)
		handler.handle(key, true, true)
		assertEquals(2, events.size)
		handler.handle(key, false)
		assertEquals(3, events.size)
		handler.handle(key, true, true)
		advanceTimeBy(1_000)
		runCurrent()
		assertEquals(KeyAction.Home, events.last())
	}

	@Test
	fun eagerKeyWorksAfterLostUp() = runTest {
		val bindings = KeyBindings(MemoryPrefs())
		val events = mutableListOf<KeyAction>()
		val handler = KeyEventHandler(bindings, this, events::add)
		val key = KeyBinding.Back
		bindings.set(key, KeyGesture.Long, KeyAction.Home)
		handler.handle(key, true, true)
		advanceTimeBy(500)
		handler.handle(key, true, true)
		handler.handle(key, false)
		advanceTimeBy(2_000)
		runCurrent()
		assertEquals(listOf(KeyAction.Back), events)
	}

	@Test
	fun arrowsNavigateFocusUnlessControlsHidden() = runTest {
		val events = mutableListOf<KeyAction>()
		val keyboard = KeyboardModeState()
		var shown = 0

		fun press(key: Key) = AppKeyInput.handle(KeyEvent(key, KeyEventType.KeyDown)).also {
			AppKeyInput.handle(KeyEvent(key, KeyEventType.KeyUp))
		}
		val host = host(keyboard = keyboard)
		host.handler = KeyEventHandler(KeyBindings(MemoryPrefs()), this, events::add)
		assertFalse(press(Key.DirectionLeft))
		assertFalse(press(Key.Enter))
		assertTrue(keyboard.active)
		host.showControls = { shown++ }
		assertTrue(press(Key.DirectionLeft))
		assertTrue(press(Key.DirectionRight))
		assertTrue(press(Key.DirectionUp))
		assertTrue(press(Key.DirectionDown))
		assertTrue(press(Key.DirectionCenter))
		assertEquals(listOf(KeyAction.Rewind, KeyAction.FastForward), events)
		assertEquals(3, shown)
	}

	@Test
	fun unhandledArrowsMoveFocusUnlessControlsHidden() {
		val moves = mutableListOf<FocusDirection>()

		fun unhandled(key: Key, type: KeyEventType = KeyEventType.KeyDown) = AppKeyInput.unhandled(KeyEvent(key, type))
		val host = host()
		host.moveFocus = {
			moves += it
			true
		}
		assertTrue(unhandled(Key.DirectionDown))
		assertFalse(unhandled(Key.DirectionUp, KeyEventType.KeyUp))
		assertFalse(unhandled(Key.Enter))
		host.showControls = {}
		assertFalse(unhandled(Key.DirectionLeft))
		assertEquals(listOf(FocusDirection.Down), moves)
	}

	/** Each host gets its own keys, whichever was composed last. */
	@Test
	fun keysGoToTheHostInUse() = runTest {
		val shown = mutableListOf<String>()
		val (car, phone) =
			listOf("car", "phone").map { name ->
				host(Owner(), KeyboardModeState()).also {
					it.handler = KeyEventHandler(KeyBindings(MemoryPrefs()), this) {}
					it.showControls = { shown += name }
				}
			}

		fun ok(owner: LifecycleOwner?) {
			AppKeyInput.own(owner!!)
			assertTrue(AppKeyInput.handle(KeyEvent(Key.DirectionCenter, KeyEventType.KeyDown)))
		}
		ok(car.owner)
		assertTrue(car.keyboard!!.active)
		assertFalse(phone.keyboard!!.active)
		ok(phone.owner)
		// Not composed: the current host stays.
		ok(Owner())
		// A text field left focused in the phone.
		phone.editorFocus(this, true, null)
		ok(car.owner)
		assertEquals(listOf("car", "phone", "phone", "car"), shown)
		AppKeyInput.remove(car)
		assertSame(phone, AppKeyInput.host)
	}
}
