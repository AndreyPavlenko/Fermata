package me.aap.fermata.e2e

import java.awt.Color
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.io.File
import java.util.concurrent.TimeUnit.SECONDS
import javax.accessibility.AccessibleRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, each one plays its own copy of the video. */
class PlayerTest {
	@get:Rule
	val rule = app

	@Test
	fun fullscreenByButton() {
		open("button")
		val bounds = app.window.bounds
		app.showControls()
		app.click("Fullscreen")
		awaitFullscreen()
		app.showControls("Exit fullscreen")
		app.click("Exit fullscreen")
		app.awaitBounds(bounds)
	}

	@Test
	fun fullscreenByDoubleClick() {
		open("double")
		val bounds = app.window.bounds
		app.clickVideo(2)
		awaitFullscreen()
		app.clickVideo(2)
		app.awaitBounds(bounds)
	}

	@Test
	fun fullscreenFromMaximized() {
		open("maximized")
		val bounds = app.window.bounds
		setMaximized(true)
		val maximized = app.window.bounds
		app.clickVideo(2)
		awaitFullscreen()
		app.clickVideo(2)
		app.awaitBounds(maximized)
		// Restoring immediately can mask a second resize while KWin is leaving fullscreen.
		val start = System.nanoTime()
		app.poll("window to stay maximized") {
			assertTrue(isMaximized(), "Window lost maximization after leaving fullscreen")
			assertEquals(maximized, app.window.bounds)
			true.takeIf { System.nanoTime() - start >= SECONDS.toNanos(2) }
		}
		setMaximized(false)
		app.awaitBounds(bounds)
	}

	@Test
	fun pauseHoldsFrame() {
		open("pause")
		app.showControls()
		app.click("Pause")
		app.await("Play")
		val position = app.position()
		val start = System.nanoTime()
		// Red ends at 10 s.
		app.poll("12 s of pause", 20_000) {
			assertTrue(app.screen().isVideo(app.video()!!.center, Color.RED))
			true.takeIf { System.nanoTime() - start > SECONDS.toNanos(12) }
		}
		app.showControls()
		assertEquals(position, app.position())
		app.click("Play")
		app.awaitVideo(Color.GREEN)
	}

	@Test
	fun controlsHide() {
		open("controls")
		app.awaitGone("Fullscreen")
		app.clickVideo()
		app.await("Fullscreen")
	}

	@Test
	fun arrowsSeek() {
		open("arrows")
		app.awaitGone("Fullscreen")
		repeat(2) { app.key(KeyEvent.VK_RIGHT) }
		app.awaitVideo(Color.BLUE, 3_000)
		app.key(KeyEvent.VK_LEFT)
		app.awaitVideo(Color.GREEN, 3_000)
	}

	@Test
	fun seekBar() {
		open("seekbar")
		listOf(0.8 to Color.BLUE, 0.5 to Color.GREEN, 0.1 to Color.RED).forEach { (fraction, color) ->
			app.seek(fraction)
			app.awaitVideo(color, 3_000)
		}
	}

	@Test
	fun speed() {
		open("speed")
		app.showControls()
		app.click("Audio Options")
		app.click("2.0×")
		assertEquals(2.0, measureSpeed(), 0.4)
		app.click("1.0×")
		assertEquals(1.0, measureSpeed(), 0.2)
	}

	@Test
	fun subtitles() {
		open("subtitles")
		app.showControls()
		// Both show the line of the same frame, which differs only in the language.
		app.click("Pause")
		app.await("Play")
		val (english, german) =
			listOf("en", "de").map { track ->
				app.showControls()
				app.click("Subtitle Track")
				app.click(track)
				// The opening menu still resizes the video.
				val text = app.poll("$track subtitles") { subtitlePixels().takeIf { it.isNotEmpty() && it == subtitlePixels() } }
				// Closes the menu too.
				app.click("Off")
				app.awaitGone("Off")
				app.poll("no subtitles") { true.takeIf { app.video() != null && subtitlePixels().isEmpty() } }
				text
			}
		assertNotEquals(english, german)
	}

	@Test
	fun noOverlap() {
		open("overlap")
		app.showControls()
		app.click("Pause")
		listOf(false, true).forEach { maximized ->
			setMaximized(maximized)
			app.showControls()
			awaitLayout("controls")
			listOf("Audio Options", "Video Options", "Subtitle Track").forEach {
				app.showControls()
				app.click(it)
				app.await("Close")
				awaitLayout(it)
				app.click("Close")
				app.awaitGone("Close")
			}
			val video = app.video()!!
			app.click("Menu")
			app.await("Play URL")
			awaitHidden(video)
			app.click("Play URL")
			app.await("Cancel")
			awaitHidden(video)
			app.click("Cancel")
			app.awaitVideo(Color.RED)
		}
	}

	@Test
	fun endOfMedia() {
		open("end")
		app.seek(0.9)
		app.awaitVideo(Color.BLUE)
		app.poll("closed player") { true.takeIf { app.videos().isEmpty() } }
		// The app still plays.
		open("next")
	}

	/** The video is visible, inside the window and beside every control. */
	private fun awaitLayout(target: String) = app.poll("$target beside the video") {
		app.video()?.takeIf { video ->
			app.window.bounds.contains(video) && app.screen().isVideo(video.center, Color.RED) &&
				app.nodes().none {
					it.role != AccessibleRole.FRAME && (it.text ?: it.description) != null && it.bounds.intersects(video)
				}
		}
	}

	/** Popups overlap [video], so its surface must not cover them. */
	private fun awaitHidden(video: Rectangle) = app.poll("hidden video") {
		true.takeIf { app.video() == null && !app.screen().isVideo(video.center, Color.RED) }
	}

	/** Text pixels in the lower half of the video: its colors have a zero channel, thin glyphs are not pure white. */
	private fun subtitlePixels(): Set<Point> {
		val video = app.video() ?: return emptySet()
		val image = app.screen()
		return buildSet {
			for (y in video.height / 2 until video.height) {
				for (x in 0 until video.width) {
					if (Color(image.getRGB(video.x + x, video.y + y)).run { minOf(red, green, blue) > 100 }) add(Point(x, y))
				}
			}
		}
	}

	/** Media seconds per wall second, over 6 s of media. */
	private fun measureSpeed(): Double {
		fun next(position: Int): Pair<Int, Long> {
			val reached = app.poll("position $position") { app.position().takeIf { it >= position } }
			return reached to System.nanoTime()
		}
		val (from, start) = next(app.position() + 1)
		val (to, end) = next(from + 6)
		return (to - from) * 1e9 / (end - start)
	}

	private fun awaitFullscreen() = app.poll("fullscreen video") {
		val screen = app.screen()
		val output = Rectangle(screen.width, screen.height)
		val inner = Rectangle(output).apply { grow(-10, -10) }
		true.takeIf {
			app.window.width == output.width && app.video() == output &&
				listOf(Color.RED, Color.GREEN, Color.BLUE).any { color ->
					listOf(inner.x, inner.maxX.toInt()).all { x ->
						listOf(inner.y, inner.maxY.toInt()).all { y -> screen.isVideo(Point(x, y), color) }
					}
				}
		}
	}

	private companion object {
		val app = DesktopDriver()
		val media = File(System.getProperty("user.home"), "media").apply { mkdirs() }

		@JvmStatic
		@BeforeClass
		fun start() = app.start()

		/** Resets what the previous test left: closing it there would lose the failure screenshot. */
		fun open(name: String) {
			app.closePlayer()
			setMaximized(false)
			app.playUrl(Media.video(media, "$name.mkv").path)
			app.awaitVideo(Color.RED)
		}

		fun isMaximized() = (app.window as Frame).extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH

		/** KWin draws the title bar, which gets no X11 input from the robot. */
		fun setMaximized(maximized: Boolean) {
			if (isMaximized() == maximized) return
			val frame = app.window as Frame
			EventQueue.invokeAndWait { frame.extendedState = if (maximized) Frame.MAXIMIZED_BOTH else Frame.NORMAL }
			app.poll("maximized: $maximized") {
				true.takeIf { isMaximized() == maximized && (app.window.width == app.screen().width) == maximized }
			}
		}
	}
}
