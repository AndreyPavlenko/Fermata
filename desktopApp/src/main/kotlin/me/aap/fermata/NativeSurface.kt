package me.aap.fermata

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import java.awt.Canvas
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import me.aap.fermata.player.NativeWindowHandle

/**
 * Hides a SwingPanel by moving it out of its clip: Compose then hides the whole interop group and stops cutting it out
 * of the canvas. The size is kept, so the native view is neither resized nor recreated.
 */
internal fun Modifier.hideNative(hidden: Boolean) = if (hidden) {
	clipToBounds().layout { measurable, constraints ->
		val placeable = measurable.measure(constraints)
		layout(placeable.width, placeable.height) { placeable.place(placeable.width, 0) }
	}
} else {
	this
}

/**
 * Gives the X11 keyboard focus to the AWT window of the just hidden [canvas] if a native child of [canvas] had it, e.g.
 * a clicked web page. False if none had it.
 *
 * X11 moves the focus of a hidden window to its parent, the AWT content window, which AWT ignores. Component.requestFocus()
 * does not help: AWT sends it with the time of the last input it saw, and the X server drops a request older than the last
 * focus change. On WM_TAKE_FOCUS without a time AWT uses the current one.
 *
 * Must run on the EDT: only live AWT windows are accessed then, so no X error, fatal by default, is possible.
 */
internal fun takeNativeFocus(canvas: Canvas): Boolean {
	if (System.getProperty("os.name") != "Linux") return false
	val handle = NativeWindowHandle.get(canvas)
	if (handle == 0L) return false
	return Arena.ofConfined().use { arena ->
		val lib = SymbolLookup.libraryLookup("libX11.so.6", arena)

		// All arguments and results are passed as 64-bit registers: an int result is valid only in its low half.
		fun x(name: String, vararg args: Long) = Linker
			.nativeLinker()
			.downcallHandle(lib.find(name).get(), FunctionDescriptor.of(JAVA_LONG, *Array(args.size) { JAVA_LONG }))
			.invokeWithArguments(args.toList()) as Long
		val display = x("XOpenDisplay", 0L)
		if (display == 0L) return false
		val buf = arena.allocate(192L, 8L) // XEvent
		val p = buf.address()

		fun parent(window: Long): Long {
			x("XQueryTree", display, window, p, p + 8, p + 16, p + 24)
			x("XFree", buf.get(JAVA_LONG, 16L))
			return buf.get(JAVA_LONG, 8L)
		}

		fun atom(name: String) = x("XInternAtom", display, arena.allocateFrom(name).address(), 0L)
		val content = parent(handle)
		x("XGetInputFocus", display, p, p + 8)
		val focused = buf.get(JAVA_LONG, 0L) == content
		if (focused) {
			val frame = parent(content)
			buf.fill(0)
			buf.set(JAVA_INT, 0L, 33) // ClientMessage
			buf.set(JAVA_LONG, 32L, frame)
			buf.set(JAVA_LONG, 40L, atom("WM_PROTOCOLS"))
			buf.set(JAVA_INT, 48L, 32)
			buf.set(JAVA_LONG, 56L, atom("WM_TAKE_FOCUS"))
			x("XSendEvent", display, frame, 0L, 0L, p)
		}
		x("XCloseDisplay", display)
		focused
	}
}
