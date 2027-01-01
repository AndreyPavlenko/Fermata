package me.aap.fermata.e2e

import java.awt.Color
import java.io.File
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule

class WebAddonsTest {
	@get:Rule
	val app = DesktopDriver()

	@Test
	fun addons() {
		val repo = File("../../FermataAddons")
		assumeTrue("Requires a sibling FermataAddons checkout", repo.isDirectory)
		val hello = app.configDir.resolve("addons/hello-media")
		repo.resolve("Examples/hello-media").copyRecursively(hello)
		// JCEF has no accessibility nodes. Mark the page once both background streams have arrived.
		hello.resolve("index.html").appendText("<style>body:has(#list button + button) { background: #f0f }</style>")
		app.start()
		app.click("Hello media")
		app.poll("Hello media streams") {
			val page = app.surfaces("org.cef.").firstOrNull()?.center ?: return@poll null
			true.takeIf { app.screen().getRGB(page.x, page.y) == Color.MAGENTA.rgb }
		}
		app.click("Home")
		app.await("MEDIA LIBRARIES")

		val web = app.cacheDir.resolve("web").apply { mkdirs() }
		listOf(
			"ardmediathek/ard.js",
			"zdf/zdf.js",
			"kinowatch/kino.js",
			"youtube/player.js",
			"youtube/sponsorblock.js"
		).forEach {
			val script = repo.resolve("Video/$it")
			script.copyTo(web.resolve(script.name))
		}
		web.resolve("addons.html").writeBytes(checkNotNull(javaClass.getResource("/addons.html")).readBytes())
		WebServer(web).use { server ->
			val process = app.startProcess("${server.url}/addons.html")
			assertTrue(process.waitFor(20, SECONDS))
			assertEquals(0, process.exitValue())
			app.poll("addon results") { server.requests.firstOrNull { it.startsWith("/result/") } }.let {
				assertEquals("/result/pass", it)
			}
		}
	}
}
