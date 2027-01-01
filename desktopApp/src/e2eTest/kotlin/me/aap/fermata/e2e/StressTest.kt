package me.aap.fermata.e2e

import java.awt.Color
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.Rule

class StressTest {
	@get:Rule
	val app = DesktopDriver()

	@Test
	fun repeatedPlayback() {
		val media = File(System.getProperty("user.home"), "media").apply { mkdirs() }
		val video = Media.video(media)
		val playlist = Media.hls(media)
		val audio = Media.audio(media, "audio.mp3")
		app.start()
		app.await("MEDIA LIBRARIES")
		val bounds = app.window.bounds
		val output = app.screen().let { Rectangle(it.width, it.height) }
		val threads = mutableListOf<Int>()
		val fds = mutableListOf<Int>()
		WebServer(media).use { server ->
			repeat(10) {
				app.playUrl(video.path)
				app.awaitVideo(Color.RED)
				app.clickVideo(2)
				app.poll("fullscreen") { true.takeIf { app.video() == output } }
				app.clickVideo(2)
				app.awaitBounds(bounds)
				app.closePlayer()
				app.playUrl("${server.url}/${playlist.name}")
				app.awaitVideo(Color.RED)
				app.closePlayer()
				app.playUrl(audio.path)
				app.await("Pause")
				app.poll("audio progress") { app.position().takeIf { it > 0 } }
				// The compact audio panel uses long press for Stop.
				val pause = app.await("Pause").bounds.center
				app.robot.mouseMove(pause.x, pause.y)
				app.robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
				try {
					app.awaitGone("Pause")
				} finally {
					app.robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
				}
				app.awaitGone(audio.nameWithoutExtension)
				app.await("Menu")
				threads += File("/proc/self/task").listFiles()!!.count { task ->
					val name = runCatching { task.resolve("comm").readText() }.getOrDefault("")
					elastic.none(name::startsWith)
				}
				fds += File("/proc/self/fd").list()!!.size
			}
		}
		app.click("Menu")
		app.await("Play URL")
		println("Threads $threads, fds $fds")
		// The first round warms up. One leak per round adds six between the compared ends.
		mapOf("Thread" to threads, "Descriptor" to fds).forEach { (name, counts) ->
			val measured = counts.drop(1)
			assertTrue(measured.takeLast(3).min() - measured.take(3).min() < 3, "$name growth: $counts")
		}
	}

	private companion object {
		/** The pools of the JVM and the coroutines, which follow the load. */
		val elastic = listOf("C1 Compiler", "C2 Compiler", "GC Thread", "G1 ", "DefaultDispatch")
	}
}
