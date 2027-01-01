package me.aap.fermata.e2e

import java.awt.Color
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, each one has to recover from the errors of the others. */
class PlayerErrorTest {
	@get:Rule
	val rule = app

	/** Neither a video nor an error of the previous test may satisfy this one. */
	@Before
	fun reset() {
		app.closePlayer()
		app.poll("no error") {
			val nodes = app.nodes()
			true.takeIf { nodes.none { it.text == ERROR } } ?: run {
				nodes.firstOrNull { it.text == "Close" }?.bounds?.center?.let { app.clickAt(it.x, it.y) }
				null
			}
		}
	}

	@Test
	fun corruptFile() {
		val file = media.resolve("corrupt.mkv").apply { writeBytes(Random(0).nextBytes(100_000)) }
		app.playUrl(file.path)
		app.await(ERROR)
		playVideo("after-corrupt")
	}

	@Test
	fun refusedUrl() {
		val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
		app.playUrl("http://127.0.0.1:$port/video.mkv")
		app.await(ERROR, 30_000)
		app.click("Close")
		app.awaitGone(ERROR)
		playVideo("after-refused")
	}

	@Test
	fun hls() {
		WebServer(media.resolve("hls").also(Media::hls)).use { server ->
			app.playUrl("${server.url}/video.m3u8")
			app.awaitVideo(Color.RED)
			app.seek(0.8)
			app.awaitVideo(Color.BLUE)
			app.seek(0.5)
			app.awaitVideo(Color.GREEN)
			assertTrue(server.requests.any { it.endsWith(".ts") }, "${server.requests}")
			app.closePlayer()
		}
	}

	private fun playVideo(name: String) {
		app.playUrl(Media.video(media, "$name.mkv").path)
		app.awaitVideo(Color.RED)
		app.awaitGone(ERROR)
		app.awaitVideo(Color.GREEN)
	}

	private companion object {
		const val ERROR = "Playback failed"
		val app = DesktopDriver()
		val media = File(System.getProperty("user.home"), "media").apply { mkdirs() }

		@JvmStatic
		@BeforeClass
		fun start() = app.start()
	}
}
