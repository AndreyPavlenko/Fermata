package me.aap.fermata.e2e

import java.awt.Canvas
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.Point
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import javax.accessibility.AccessibleRole
import kotlin.test.assertTrue

internal val Rectangle.center get() = Point(centerX.toInt(), centerY.toInt())

/** Whether [point] shows the fixture [color], which H.264 only approximates. */
internal fun BufferedImage.isVideo(point: Point, color: Color): Boolean {
	val pixel = Color(getRGB(point.x, point.y))
	return listOf(pixel.red to color.red, pixel.green to color.green, pixel.blue to color.blue)
		.all { (actual, expected) -> if (expected == 0) actual < 60 else actual > 200 }
}

/** Compose merges the title of a row and the texts after it into one accessible name. */
internal fun Node.isRow(title: String) = text == title || text.orEmpty().startsWith("$title, ")

internal fun DesktopDriver.awaitRow(title: String) = poll("row $title") { nodes().firstOrNull { it.isRow(title) } }

internal fun DesktopDriver.clickRow(title: String, button: Int = InputEvent.BUTTON1_DOWN_MASK) =
	click("row $title", button = button) { it.isRow(title) }

/** Scrolls the screen down, then up, until [row] is between the top bar and the bottom of the window. */
internal fun DesktopDriver.reveal(row: String) {
	var last: List<Node>? = null
	var scrolled: List<Node>? = null
	var step = 3
	poll("visible $row", 30_000) {
		val nodes = nodes()
		val moving = nodes != last
		last = nodes
		if (moving) return@poll null
		val window = window.bounds
		val top = nodes.firstOrNull { it.text == "Back" }?.bounds?.maxY ?: window.minY
		true.takeIf { nodes.any { it.isRow(row) && it.bounds.y >= top && it.bounds.maxY <= window.maxY } } ?: run {
			// Nothing moved: this is the end.
			if (nodes == scrolled) step = -step
			scrolled = nodes
			robot.mouseMove(window.centerX.toInt(), window.centerY.toInt())
			robot.mouseWheel(step)
			null
		}
	}
}

/** Opens [tab] and goes back to its first screen, the only one with [action]. */
internal fun DesktopDriver.openRoot(tab: String, action: String) {
	click(tab)
	poll("$tab root") {
		val nodes = nodes()
		nodes.firstOrNull { it.text == action } ?: run {
			nodes.firstOrNull { it.text == "Back" }?.bounds?.center?.let { clickAt(it.x, it.y) }
			null
		}
	}
}

/** Adds [dir] of the home directory to Folders, and stays at its root. */
internal fun DesktopDriver.addFolder(dir: File) {
	openRoot("Folders", "Add folder")
	click("Add folder")
	clickRow(dir.parentFile.name)
	clickRow(dir.name)
	click("OK")
	awaitRow(dir.name)
	await("Add folder")
}

/** Adds the M3U playlist [url] to TV, and stays at its root. */
internal fun DesktopDriver.addTvSource(name: String, url: String) {
	openRoot("TV", "Add source")
	click("Add source")
	clickRow("M3U playlist")
	listOf("Name" to name, "Playlist URL or file" to url).forEach { (label, value) ->
		click(label) { it.role == AccessibleRole.TEXT && it.text.orEmpty().startsWith(label) }
		type(value)
	}
	key(KeyEvent.VK_ENTER)
	awaitRow(name)
}

internal fun DesktopDriver.awaitBounds(bounds: Rectangle) = poll("window at $bounds") {
	true.takeIf { window.bounds == bounds }
}

internal fun DesktopDriver.resize(bounds: Rectangle) {
	val window = window
	EventQueue.invokeAndWait { window.bounds = bounds }
	awaitBounds(bounds)
}

/** The screen bounds of the native surfaces of [pkg], null for a hidden one. */
internal fun DesktopDriver.surfaces(pkg: String): List<Rectangle?> {
	fun find(item: Component): List<Canvas> {
		if (item is Canvas && item.javaClass.name.startsWith(pkg)) return listOf(item)
		return (item as? Container)?.components.orEmpty().flatMap(::find)
	}
	val task = FutureTask {
		Window.getWindows().flatMap(::find).map { canvas ->
			canvas.takeIf { it.isShowing && !it.bounds.isEmpty }?.let { Rectangle(it.locationOnScreen, it.size) }
		}
	}
	EventQueue.invokeLater(task)
	return task.get(5, SECONDS)
}

/** Empty when the player is closed. */
internal fun DesktopDriver.videos() = surfaces("me.aap.fermata.player.")

/** The screen bounds of the video surface, null while it is hidden. */
internal fun DesktopDriver.video(): Rectangle? = videos().firstNotNullOfOrNull { it }

internal fun DesktopDriver.awaitVideo(color: Color, timeoutMs: Long = 15_000) = poll("$color video", timeoutMs) {
	true.takeIf { video()?.let { screen().isVideo(it.center, color) } == true }
}

internal fun DesktopDriver.clickVideo(count: Int = 1) =
	poll("video") { video() }.center.let { clickAt(it.x, it.y, count) }

/** Up shows the hidden controls and restarts the hide timer of the visible ones. */
internal fun DesktopDriver.showControls(button: String = "Fullscreen"): Node {
	key(KeyEvent.VK_UP)
	return await(button)
}

/** The position label in seconds. */
internal fun DesktopDriver.position(): Int =
	poll("position") { nodes().firstNotNullOfOrNull { TIME.matchEntire(it.text.orEmpty()) } }.seconds

/** Clicks the seek bar between the time labels. */
internal fun DesktopDriver.seek(fraction: Double) {
	showControls()
	val (start, end) = poll("seek bar") { nodes().filter { TIME.matches(it.text.orEmpty()) }.takeIf { it.size == 2 } }
	val left = start.bounds.maxX + 8
	clickAt((left + (end.bounds.x - 8 - left) * fraction).toInt(), start.bounds.centerY.toInt())
}

/** Pasted: [TypingTest] covers the typing. */
internal fun DesktopDriver.playUrl(url: String) {
	click("Menu")
	click("Play URL")
	await("File path or stream URL")
	Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(url), null)
	key(KeyEvent.VK_CONTROL, KeyEvent.VK_V)
	key(KeyEvent.VK_ENTER)
}

/** Back closes the menus and stops the player, which also leaves fullscreen. */
internal fun DesktopDriver.closePlayer() = poll("closed player") {
	true.takeIf { videos().isEmpty() } ?: run {
		key(KeyEvent.VK_ESCAPE)
		null
	}
}

/** The nodes of the audio panel, the innermost group around the position: lists and tiles may have the same texts. */
internal fun DesktopDriver.panel(): List<Node> {
	val nodes = nodes()
	val position = nodes.firstOrNull { POSITION.matches(it.text.orEmpty()) }?.bounds ?: return emptyList()
	val panel = nodes.lastOrNull { it.role == AccessibleRole.GROUP_BOX && it.bounds.contains(position) }?.bounds
	return nodes.filter { panel?.contains(it.bounds) == true }
}

/** The audio panel shows [title], and the position advances. */
internal fun DesktopDriver.awaitPlaying(title: String) {
	var start: Int? = null
	poll("$title to play") {
		val nodes = panel()
		val position = nodes.firstNotNullOfOrNull { POSITION.matchEntire(it.text.orEmpty()) }
			?.seconds
			?.takeIf { nodes.any { it.text == title } && nodes.any { it.text == "Pause" } }
		if (position == null || position < (start ?: position)) start = null
		if (position != null && start == null) start = position
		true.takeIf { position != null && position > start!! }
	}
}

/** The panel is gone, and nothing starts it again. */
internal fun DesktopDriver.awaitStopped(title: String) {
	awaitGone("Pause")
	val start = System.nanoTime()
	poll("2 s without $title") {
		nodes().let { nodes -> assertTrue(nodes.none { it.text == "Pause" || it.text == title }, "$title is back") }
		true.takeIf { System.nanoTime() - start >= SECONDS.toNanos(2) }
	}
}

/** Returns to the screen under the player, if any. */
internal fun DesktopDriver.stopPlayback() {
	closePlayer()
	if (nodes().none { it.text == "Pause" }) return
	click("Home")
	click("Stop")
	awaitGone("Pause")
}

private val MatchResult.seconds get() = destructured.let { (min, sec) -> min.toInt() * 60 + sec.toInt() }

/** The timeline labels; the duration in the media info has two digits of minutes. */
private val TIME = Regex("(\\d):(\\d\\d)")

/** The elapsed time of the large panel, or with the duration in the bar. */
private val POSITION = Regex("(\\d):(\\d\\d)(?: / .*)?")
