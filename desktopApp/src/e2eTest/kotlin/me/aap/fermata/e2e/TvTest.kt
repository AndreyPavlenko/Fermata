package me.aap.fermata.e2e

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit.SECONDS
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, they share the added [source]. */
class TvTest {
	@get:Rule
	val rule = app

	@Test
	fun channels() {
		open()
		listOf(HLS, FILE, DEAD).forEach { app.awaitRow(it) }
		app.poll("logo") {
			val row = app.awaitRow(FILE).bounds
			// The 44 px cover after the 12 px padding.
			true.takeIf { app.screen().getRGB(row.x + 34, row.centerY.toInt()) == Color.MAGENTA.rgb }
		}
	}

	@Test
	fun hlsChannel() {
		open()
		app.clickRow(HLS)
		app.awaitVideo(Color.RED)
		app.awaitVideo(Color.GREEN)
		assertTrue(server.requests.any { it.endsWith(".ts") }, "${server.requests}")
	}

	@Test
	fun deadChannel() {
		open()
		app.clickRow(DEAD)
		// A network error is retried once.
		var start = System.nanoTime()
		app.poll("permanent error", 30_000) {
			if (app.nodes().none { it.text == ERROR }) start = System.nanoTime()
			true.takeIf { System.nanoTime() - start >= SECONDS.toNanos(3) }
		}
		app.click("Close")
		app.awaitGone(ERROR)
		app.clickRow(FILE)
		app.awaitVideo(Color.RED)
		app.awaitVideo(Color.GREEN)
		assertTrue(app.nodes().none { it.text == ERROR })
	}

	private fun open() {
		app.closePlayer()
		source
		app.openRoot("TV", "Add source")
		app.clickRow(SOURCE)
	}

	private companion object {
		const val SOURCE = "Local TV"
		const val HLS = "HLS channel"
		const val FILE = "File channel"
		const val DEAD = "Dead channel"
		const val ERROR = "Playback failed"
		val app = DesktopDriver()
		val root = File(System.getProperty("user.home"), "tv")
		val server by lazy { WebServer(root.apply { mkdirs() }) }

		/** Added by the first test. */
		val source by lazy {
			Media.hls(root)
			Media.video(root, "file.mkv")
			val logo = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
			logo.createGraphics().run {
				color = Color.MAGENTA
				fillRect(0, 0, 64, 64)
				dispose()
			}
			check(ImageIO.write(logo, "png", root.resolve("logo.png")))
			root.resolve("tv.m3u").writeText(
				"""
				#EXTM3U
				#EXTINF:-1,$HLS
				${server.url}/video.m3u8
				#EXTINF:-1 tvg-logo="${server.url}/logo.png",$FILE
				file.mkv
				#EXTINF:-1,$DEAD
				${server.url}/absent.m3u8
				""".trimIndent()
			)
			app.addTvSource(SOURCE, "${server.url}/tv.m3u")
		}

		@JvmStatic
		@BeforeClass
		fun start() = app.start()

		@JvmStatic
		@AfterClass
		fun stop() = server.close()
	}
}
