package me.aap.fermata.auto

/**
 * The part of a window of the given [height] covered by the car keyboard, in pixels. The host does not report it. As
 * measured, the keyboard takes 300 dp of the car screen, which is at least 480 dp high. On the lowest screens it also
 * covers the bar of the host below the window, so 180 dp of the window always stay visible.
 */
internal fun keyboardInset(height: Int, density: Float) =
	minOf(300 * density, height - 180 * density).toInt().coerceAtLeast(0)
