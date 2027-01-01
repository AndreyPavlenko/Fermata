package me.aap.fermata.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.LifecycleOwner
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.aap.fermata.api.AppControl
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.ui.component.LocalCarKeyboard

enum class KeyAction(val label: String) {
	None("None"),
	Play("Play"),
	Pause("Pause"),
	PlayPause("Play / pause"),
	Stop("Stop"),
	Previous("Previous"),
	Next("Next"),
	Rewind("Rewind 10 seconds"),
	FastForward("Forward 10 seconds"),
	VolumeUp("Volume up"),
	VolumeDown("Volume down"),
	Mute("Mute / unmute"),
	Assistant("Voice assistant"),
	Menu("Menu"),
	Home("Home"),
	Back("Back"),
	Exit("Exit"),
	Fullscreen("Fullscreen")
}

/** False for the UI-only actions: [KeyAction.Menu], [KeyAction.Fullscreen] and [KeyAction.None]. */
fun AppControl.perform(action: KeyAction): Boolean {
	when (action) {
		KeyAction.None, KeyAction.Menu, KeyAction.Fullscreen -> return false
		KeyAction.Play -> play()
		KeyAction.Pause -> pause()
		KeyAction.PlayPause -> playPause()
		KeyAction.Stop -> stop()
		KeyAction.Previous -> adjacent(false)
		KeyAction.Next -> adjacent(true)
		KeyAction.Rewind -> seekBy(-10_000L)
		KeyAction.FastForward -> seekBy(10_000L)
		KeyAction.VolumeUp -> volumeBy(0.1f)
		KeyAction.VolumeDown -> volumeBy(-0.1f)
		KeyAction.Mute -> toggleMute()
		KeyAction.Assistant -> return assistant()
		KeyAction.Home -> home()
		KeyAction.Back -> back()
		KeyAction.Exit -> exit()
	}
	return true
}

enum class KeyBinding(
	val key: Key,
	val label: String,
	val click: KeyAction,
	val double: KeyAction = KeyAction.None,
	val long: KeyAction = KeyAction.None
) {
	MediaStop(Key.MediaStop, "Media stop", KeyAction.Stop),
	MediaPlay(Key.MediaPlay, "Media play", KeyAction.Play),
	MediaPause(Key.MediaPause, "Media pause", KeyAction.Pause),
	MediaPlayPause(Key.MediaPlayPause, "Media play / pause", KeyAction.PlayPause),
	MediaPrevious(Key.MediaPrevious, "Media previous", KeyAction.Previous),
	MediaNext(Key.MediaNext, "Media next", KeyAction.Next),
	MediaRewind(Key.MediaRewind, "Media rewind", KeyAction.Rewind),
	MediaFastForward(Key.MediaFastForward, "Media fast forward", KeyAction.FastForward),

	// Unbound by default: the OS owns these keys and adjusts system volume.
	VolumeUp(Key.VolumeUp, "Volume up", KeyAction.None),
	VolumeDown(Key.VolumeDown, "Volume down", KeyAction.None),
	HeadsetHook(Key.HeadsetHook, "Headset", KeyAction.PlayPause, KeyAction.Stop, KeyAction.Assistant),
	Back(Key.Back, "Back", KeyAction.Back),
	Escape(Key.Escape, "Escape", KeyAction.Back),
	Delete(Key.Delete, "Delete", KeyAction.None),
	Menu(Key.Menu, "Menu", KeyAction.Menu),
	Left(Key.DirectionLeft, "Left", KeyAction.Rewind),
	Right(Key.DirectionRight, "Right", KeyAction.FastForward),
	Up(Key.DirectionUp, "Up", KeyAction.None),
	Down(Key.DirectionDown, "Down", KeyAction.None),
	M(Key.M, "M", KeyAction.None),
	P(Key.P, "P", KeyAction.None),
	S(Key.S, "S", KeyAction.None),
	X(Key.X, "X", KeyAction.None)
}

enum class KeyGesture { Click, Double, Long }

private val arrows =
	mapOf(
		Key.DirectionLeft to FocusDirection.Left,
		Key.DirectionRight to FocusDirection.Right,
		Key.DirectionUp to FocusDirection.Up,
		Key.DirectionDown to FocusDirection.Down
	)
private val ok = setOf(Key.Enter, Key.NumPadEnter, Key.DirectionCenter)
private val navigation = arrows.keys + ok + Key.Tab

/** The key and focus state of one UI: the phone, the car and the embedded one may be composed at the same time. */
class KeyHost(internal val owner: LifecycleOwner? = null, val keyboard: KeyboardModeState? = null) {
	var handler: KeyEventHandler? = null

	/** Null while a popup is open: it needs the arrows and OK. */
	var showControls: (() -> Unit)? = null
		get() = field.takeIf { popups.isEmpty() }

	/** Moves the focus in the top popup, if any. */
	var moveFocus: ((FocusDirection) -> Boolean)? = null
		get() = popups.lastOrNull()?.let { it.focus::moveFocus } ?: field

	/** The open popups, the last one is on top. */
	internal val popups = mutableListOf<KeyPopup>()

	/** The focused text fields with the focus managers of their windows. */
	internal val editors = mutableMapOf<Any, FocusManager?>()

	/** Whether a text field takes the keys: one behind the top popup keeps its focus, but does not get them. */
	internal val editing get() = popups.lastOrNull()?.let { it.focus in editors.values } ?: editors.isNotEmpty()

	/** Composed roots, the last one is current (also during navigation transitions). */
	internal val focusRoots = mutableListOf<(FocusDirection) -> Boolean>()

	/**
	 * Moves focus into the current [FocusRoot] from the [direction] side unless it is already there.
	 * Recovers focus that is lost or trapped outside the screen (navigation rail/bar, mini player).
	 */
	internal fun enterFocusRoot(direction: FocusDirection) = focusRoots.lastOrNull()?.invoke(direction) == true

	/** Closes the top popup; false if none is open. */
	internal fun closePopup() = popups.lastOrNull()?.dismiss?.invoke() != null

	internal fun editorFocus(token: Any, focused: Boolean, window: FocusManager?) {
		if (focused) {
			editors[token] = window
			handler?.cancel()
		} else {
			editors.remove(token)
		}
	}
}

/** The [KeyHost] of this UI, also in its popups. */
val LocalKeyHost = staticCompositionLocalOf { KeyHost() }

internal class KeyPopup(val dismiss: () -> Unit, val focus: FocusManager)

/** Gives the keys to the popup, dialog or menu composing it in its content. */
@Composable
internal fun PopupKeys(onDismiss: () -> Unit) {
	val host = LocalKeyHost.current
	val focus = LocalFocusManager.current
	val dismiss by rememberUpdatedState(onDismiss)
	DisposableEffect(host, focus) {
		val popup = KeyPopup({ dismiss() }, focus)
		host.popups += popup
		onDispose { host.popups -= popup }
	}
}

/**
 * Routes the keys to the current [host]: the last added one, unless another one takes them with [own].
 *
 * [handle] runs before the focused UI. Arrows and OK move/press focus, except while [KeyHost.showControls] is set
 * (player with hidden controls): then arrows run their bindings and OK, or unbound Up/Down, call it.
 * [unhandled] runs after the UI and passes arrows nobody consumed to [KeyHost.moveFocus].
 */
object AppKeyInput {
	private val hosts = mutableListOf<KeyHost>()
	val host get() = hosts.lastOrNull()

	fun add(host: KeyHost) {
		hosts += host
	}

	fun remove(host: KeyHost) {
		hosts -= host
	}

	/** The UI of [owner] got a key, so it is the one in use. */
	fun own(owner: LifecycleOwner) {
		if (host?.owner === owner) return
		val host = hosts.lastOrNull { it.owner === owner } ?: return
		remove(host)
		add(host)
	}

	fun unhandled(event: KeyEvent): Boolean {
		val host = host?.takeIf { it.showControls == null && event.type == KeyEventType.KeyDown } ?: return false
		return arrows[event.key]?.let { host.moveFocus?.invoke(it) } == true
	}

	fun handle(event: KeyEvent, eager: Boolean = false): Boolean {
		val host = host ?: return false
		val showControls = host.showControls
		val key = event.key
		val down = event.type == KeyEventType.KeyDown
		if (down && key in navigation) host.keyboard?.activate()
		val keys = host.handler ?: return false
		if (host.editing || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
			keys.cancel()
			return false
		}
		// Only downs are routed: an unpaired up is ignored by both the bindings and clickables.
		if (down) {
			if (key in ok) {
				showControls?.let {
					it()
					return true
				}
			} else if (key in arrows && showControls == null) {
				return false
			}
		}
		val binding = KeyBinding.entries.firstOrNull { it.key == key } ?: return false
		return when (event.type) {
			KeyEventType.KeyDown -> {
				keys.handle(binding, true, eager) ||
					(
						(key == Key.DirectionUp || key == Key.DirectionDown) &&
							showControls?.let {
								it()
								true
							} == true
						)
			}

			KeyEventType.KeyUp -> {
				keys.handle(binding, false)
			}

			else -> {
				false
			}
		}
	}
}

@Composable
fun Modifier.excludeKeyBindingsOnFocus(): Modifier {
	val token = remember { Any() }
	val host = LocalKeyHost.current
	val focus = LocalFocusManager.current
	DisposableEffect(token) { onDispose { host.editorFocus(token, false, focus) } }
	val modifier = onFocusChanged { host.editorFocus(token, it.isFocused, focus) }
	if (LocalCarKeyboard.current == null) return modifier
	// Compose lets the D-pad out of a text field only if the key comes from an input device, which the car keys do not.
	return modifier.onPreviewKeyEvent {
		(it.key == Key.DirectionUp || it.key == Key.DirectionDown) && it.type == KeyEventType.KeyDown &&
			focus.moveFocus(arrows.getValue(it.key))
	}
}

/** Focuses the text field of an opened dialog. Only on the desktop: elsewhere it may open the on-screen keyboard. */
@Composable
fun Modifier.focusOnOpen(): Modifier {
	if (getPlatform().videoOverlaySupported) return this
	val focus = remember { FocusRequester() }
	LaunchedEffect(focus) { focus.requestFocus() }
	return focusRequester(focus)
}

class KeyBindings(private val prefs: PrefStore) {
	fun get(key: KeyBinding, gesture: KeyGesture): KeyAction {
		val default =
			when (gesture) {
				KeyGesture.Click -> key.click
				KeyGesture.Double -> key.double
				KeyGesture.Long -> key.long
			}
		return prefs.get("key_${key.name}_${gesture.name}") { name ->
			KeyAction.entries.firstOrNull { it.name == name }
		} ?: default
	}

	fun set(key: KeyBinding, gesture: KeyGesture, action: KeyAction) {
		val name = "key_${key.name}_${gesture.name}"
		val default =
			when (gesture) {
				KeyGesture.Click -> key.click
				KeyGesture.Double -> key.double
				KeyGesture.Long -> key.long
			}
		prefs.set(name, action.takeUnless { it == default }) { it.name }
	}
}

/** Consumes only mapped keys; timing starts on down and a single click waits for a possible double. */
class KeyEventHandler(
	private val bindings: KeyBindings,
	private val scope: CoroutineScope,
	private val perform: (KeyAction) -> Unit
) {
	private var pressed: KeyBinding? = null
	private var waiting: KeyBinding? = null
	private var longFired = false
	private var longTimer: Job? = null
	private var clickTimer: Job? = null

	/** [eager]: the up may never come, so a key without a double and a long action acts on the down; no repeats. */
	fun handle(key: KeyBinding, down: Boolean, eager: Boolean = false): Boolean {
		val click = bindings.get(key, KeyGesture.Click)
		val double = bindings.get(key, KeyGesture.Double)
		val long = bindings.get(key, KeyGesture.Long)
		if (click == KeyAction.None && double == KeyAction.None && long == KeyAction.None) return false
		if (down) {
			if (pressed == key && !eager) return true // OS key repeat is not another click.
			// The up of the pressed key may be lost, e.g. by a car or Bluetooth device: the new key takes over.
			longTimer?.cancel()
			if (waiting != null && waiting != key) finishClick()
			if (eager && double == KeyAction.None && long == KeyAction.None) {
				pressed = null
				perform(click)
				return true
			}
			pressed = key
			longFired = false
			if (long != KeyAction.None) {
				longTimer =
					scope.launch {
						delay(1_000.milliseconds)
						finishClick()
						longFired = true
						perform(long)
					}
			}
			return true
		}
		if (pressed != key) return false
		pressed = null
		longTimer?.cancel()
		longTimer = null
		if (longFired) return true
		if (waiting == key) {
			clickTimer?.cancel()
			clickTimer = null
			waiting = null
			if (double != KeyAction.None) {
				perform(double)
			} else if (click != KeyAction.None) {
				perform(click)
			}
		} else if (double == KeyAction.None) {
			if (click != KeyAction.None) perform(click)
		} else {
			waiting = key
			clickTimer =
				scope.launch {
					delay(500.milliseconds)
					finishClick()
				}
		}
		return true
	}

	fun cancel() {
		longTimer?.cancel()
		longTimer = null
		clickTimer?.cancel()
		clickTimer = null
		pressed = null
		waiting = null
	}

	private fun finishClick() {
		clickTimer?.cancel()
		clickTimer = null
		val key = waiting ?: return
		waiting = null
		bindings.get(key, KeyGesture.Click).takeUnless { it == KeyAction.None }?.let(perform)
	}
}
