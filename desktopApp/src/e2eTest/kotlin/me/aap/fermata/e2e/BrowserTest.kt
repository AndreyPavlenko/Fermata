package me.aap.fermata.e2e

import java.awt.Color
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit.SECONDS
import javax.accessibility.AccessibleRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, each one starts with a single blank tab. */
class BrowserTest {
	@get:Rule
	val rule = app

	/** Resets what the previous test left: doing it there would lose the failure screenshot. */
	@Before
	fun reset() {
		var clicked = false
		app.poll("home") {
			app.settle()
			val nodes = app.nodes()
			fun shows(text: String) = nodes.any { it.text == text }
			true.takeIf { shows("MEDIA LIBRARIES") && !shows("Exit Fermata?") } ?: run {
				// A modal swallows the click, then Back closes it.
				clicked = !clicked && shows("Home")
				if (clicked) app.click("Home") else app.key(KeyEvent.VK_ESCAPE)
				null
			}
		}
		app.resize(bounds)
		app.click("Browser")
		val tabs = app.poll("tabs") { app.nodes().firstNotNullOfOrNull { it.text?.takeIf(TABS::matches) } }
		if (tabs != "Tabs: 0") {
			// A list left open is still there, the button would close it.
			app.settle()
			if (app.nodes().none { it.text == "New tab" }) app.click(tabs)
			app.await("New tab")
			app.poll("no tabs") {
				// Not by text: the last tab may be already closing.
				val close = app.nodes().firstOrNull { it.text == "Close" }?.bounds?.center
				close?.let { app.clickAt(it.x, it.y) }
				true.takeIf { close == null }
			}
			app.click("New tab")
		}
		app.await("No bookmarks")
	}

	@Test
	fun linkOfAnotherInstance() {
		app.click("Home")
		app.await("MEDIA LIBRARIES")
		val process = app.startProcess("${server.url}/cyan.html")
		assertTrue(process.waitFor(20, SECONDS))
		assertEquals(0, process.exitValue())
		awaitPage(Color.CYAN)
	}

	@Test
	fun navigation() {
		load("/link.html")
		awaitPage(Color.MAGENTA)
		clickPage()
		awaitPage(Color.CYAN)
		app.click("Back")
		awaitPage(Color.MAGENTA)
		app.click("Forward")
		awaitPage(Color.CYAN)
		val loads = count("/cyan.html")
		app.click("Reload")
		app.poll("reload") { true.takeIf { count("/cyan.html") > loads } }
		awaitPage(Color.CYAN)
	}

	@Test
	fun tabs() {
		load("/magenta.html")
		awaitPage(Color.MAGENTA)
		app.click("Tabs: 1")
		app.click("New tab")
		app.await("No bookmarks")
		load("/cyan.html")
		awaitPage(Color.CYAN)
		app.click("Tabs: 2")
		app.click("M, Magenta")
		awaitPage(Color.MAGENTA)
		app.click("Tabs: 2")
		val tab = app.await("M, Magenta").bounds
		val close = app.nodes().first { it.text == "Close" && tab.contains(it.bounds) }.bounds.center
		app.clickAt(close.x, close.y)
		app.awaitGone("M, Magenta")
		app.click("C, Cyan")
		awaitPage(Color.CYAN)
		app.await("Tabs: 1")
	}

	@Test
	fun keyboardFocus() {
		load("/input.html")
		awaitPage(Color.MAGENTA)
		clickPage()
		app.type("abc")
		awaitPage(Color.CYAN)
		app.poll("typed text") { true.takeIf { "/typed/abc" in server.requests } }
		// The address gets the keys back.
		load("/link.html")
		awaitPage(Color.MAGENTA)
		clickPage()
		awaitPage(Color.CYAN)
		// Concurrent requests may arrive in any order.
		val typed = server.requests.filter { it.startsWith("/typed/") }.sorted()
		assertEquals(listOf("/typed/a", "/typed/ab", "/typed/abc"), typed)

		// Back from an edited address to the page.
		load("/input.html")
		awaitPage(Color.MAGENTA)
		editAddress("zzz")
		clickPage()
		app.await("Reload")
		app.type("d")
		app.poll("typed text") { true.takeIf { "/typed/d" in server.requests } }
	}

	@Test
	fun blankTarget() {
		load("/blank.html")
		awaitPage(Color.MAGENTA)
		val loads = count("/cyan.html")
		clickPage()
		awaitPage(Color.CYAN)
		app.await("Tabs: 1")
		app.click("Back")
		awaitPage(Color.MAGENTA)
		assertEquals(loads + 1, count("/cyan.html"))
	}

	@Test
	fun retry() {
		val port = WebServer(web).use { it.url.substringAfterLast(':').toInt() }
		loadUrl("http://127.0.0.1:$port/cyan.html")
		app.await("Page failed to load")
		app.poll("no page over the error") { true.takeIf { page() == null } }
		listOf("Page failed to load", "Retry").forEach { awaitVisible(it, Color.CYAN) }
		WebServer(web, port).use {
			app.click("Retry")
			awaitPage(Color.CYAN)
			app.awaitGone("Page failed to load")
		}
	}

	/** THIRD_PARTY_NOTICES.md refers to this page for the licenses of Chromium. */
	@Test
	fun chromiumLicenses() {
		loadUrl("about:credits")
		app.click("Tabs: 1")
		app.await("C, Credits")
	}

	@Test
	fun menuOverPage() {
		load("/magenta.html")
		awaitPage(Color.MAGENTA)
		app.resize(Rectangle(bounds.x, bounds.y, 500, bounds.height))
		awaitPage(Color.MAGENTA)
		// The wide layout has these buttons in the toolbar, and the menu of the app instead.
		app.awaitGone("Forward")
		app.click("Menu")
		listOf("Forward", "Bookmark this page", "Ad blocking on this site").forEach { awaitVisible(it) }
		app.key(KeyEvent.VK_ESCAPE)
		app.awaitGone("Forward")
		awaitPage(Color.MAGENTA)
	}

	@Test
	fun tabsOverPage() {
		load("/magenta.html")
		awaitPage(Color.MAGENTA)
		app.click("Tabs: 1")
		listOf("New tab", "M, Magenta").forEach { awaitVisible(it) }
		app.click("M, Magenta")
		awaitPage(Color.MAGENTA)
	}

	@Test
	fun tabStrip() {
		load("/magenta.html")
		awaitPage(Color.MAGENTA)
		app.resize(Rectangle(bounds.x, bounds.y, 1200, bounds.height))
		app.await("Magenta")
		awaitPage(Color.MAGENTA)
		listOf("Magenta", "Close", "New tab").forEach { awaitVisible(it) }
		app.click("New tab")
		app.await("No bookmarks")
		load("/cyan.html")
		awaitPage(Color.CYAN)
		app.click("Magenta")
		awaitPage(Color.MAGENTA)
		app.click("Close")
		app.awaitGone("Magenta")
		awaitPage(Color.CYAN)
	}

	@Test
	fun dialogOverPage() {
		load("/alert.html")
		awaitPage(Color.MAGENTA)
		clickPage()
		listOf("E2E alert", "OK").forEach { awaitVisible(it) }
		app.click("OK")
		app.awaitGone("E2E alert")
		awaitPage(Color.MAGENTA)
	}

	@Test
	fun leaveAndReturn() {
		load("/magenta.html")
		awaitPage(Color.MAGENTA)
		val loads = count("/magenta.html")
		listOf("Home", "Folders").forEach { section ->
			app.click(section)
			app.awaitGone("Reload")
			app.poll("no page in $section") {
				true.takeIf { page() == null && Color.MAGENTA.rgb !in app.screen().colors(app.window.bounds) }
			}
			if (section != "Home") app.click("Home")
			app.click("Browser")
			awaitPage(Color.MAGENTA)
			app.await("Tabs: 1")
		}
		assertEquals(loads, count("/magenta.html"))
		// A blank page in the history would be shown instead.
		app.key(KeyEvent.VK_ESCAPE)
		app.await("MEDIA LIBRARIES")
	}

	@Test
	fun video() {
		load("/video.html")
		awaitVideo(Color.RED)
		awaitVideo(Color.GREEN)
		clickPage()
		app.poll("fullscreen video") {
			val screen = app.screen()
			page()?.takeIf { page ->
				page == Rectangle(screen.width, screen.height) &&
					listOf(Color.RED, Color.GREEN, Color.BLUE).any { color -> page.samples().all { screen.isVideo(it, color) } }
			}
		}
		assertFalse(app.nodes().any { it.text == "Reload" })
		app.key(KeyEvent.VK_ESCAPE)
		app.await("Reload")
		app.awaitBounds(bounds)
		listOf(Color.RED, Color.GREEN, Color.BLUE).let { colors ->
			app.poll("windowed video") {
				page()?.center?.let { center -> app.screen().let { screen -> colors.firstOrNull { screen.isVideo(center, it) } } }
			}
		}
	}

	private fun awaitVideo(color: Color) = app.poll("$color video") {
		true.takeIf { page()?.let { app.screen().isVideo(it.center, color) } == true }
	}

	/** Neither the page of the color [page] nor anything blank covers the node. */
	private fun awaitVisible(text: String, page: Color = Color.MAGENTA) {
		app.await(text)
		app.poll("visible $text") {
			app.nodes().lastOrNull { it.text == text }?.let { node ->
				val colors = app.screen().colors(node.bounds)
				true.takeIf { app.window.bounds.contains(node.bounds) && page.rgb !in colors && colors.size > 1 }
			}
		}
	}

	/** Exactly fills its place with [color]. */
	private fun awaitPage(color: Color) = app.poll("$color page") {
		page()?.takeIf { page ->
			val screen = app.screen()
			app.window.bounds.contains(page) && page.samples().all { screen.getRGB(it.x, it.y) == color.rgb }
		}
	}

	private fun clickPage() = app.poll("page") { page() }.center.let { app.clickAt(it.x, it.y) }

	private fun load(path: String) = loadUrl(server.url + path)

	private fun loadUrl(url: String) {
		editAddress(url)
		app.key(KeyEvent.VK_ENTER)
	}

	private fun editAddress(text: String) {
		// It moves while the buttons beside it reappear.
		var last: Rectangle? = null
		val address = app.poll("address at rest") {
			val bounds = app.nodes().firstOrNull { it.role == AccessibleRole.TEXT }?.bounds
			bounds.takeIf { it == last }.also { last = bounds }
		}
		// The buttons are at the end.
		app.clickAt(address.x + 60, address.centerY.toInt())
		app.awaitGone("Reload")
		app.key(KeyEvent.VK_CONTROL, KeyEvent.VK_A)
		app.type(text)
	}

	private fun count(path: String) = server.requests.count { it == path }

	private companion object {
		val TABS = Regex("Tabs: \\d+")
		val app = DesktopDriver()
		val web = File(System.getProperty("user.home"), "web").apply { mkdirs() }
		val server = WebServer(web)
		lateinit var bounds: Rectangle

		@JvmStatic
		@BeforeClass
		fun start() {
			val fill = "position:fixed;inset:0;width:100%;height:100%;border:0;outline:0"
			mapOf(
				"magenta" to "",
				"cyan" to "",
				"link" to "<a href=cyan.html style='$fill'></a>",
				"blank" to "<a href=cyan.html target=_blank style='$fill'></a>",
				"alert" to "<div style='$fill' onclick='alert(\"E2E alert\")'></div>",
				"input" to "<input style='$fill;background:#f0f' oninput='style.background=\"#0ff\";fetch(\"/typed/\"+value)'>",
				"video" to "<video src=video.webm autoplay muted loop style='$fill' onclick='requestFullscreen()'></video>"
			).forEach { (name, body) ->
				val title = name.replaceFirstChar(Char::uppercase)
				val color = if (name == "cyan") "#0ff" else "#f0f"
				// Chromium drops the clicks before the first contentful paint, hence the text.
				web.resolve("$name.html")
					.writeText("<!DOCTYPE html><title>$title</title><body style='background:$color'><p>$title</p>$body")
			}
			Media.webm(web)
			app.start()
			app.await("MEDIA LIBRARIES")
			bounds = app.window.bounds
		}

		@JvmStatic
		@AfterClass
		fun stop() = server.close()

		/** The screen bounds of the JCEF surface, null while it is hidden. */
		fun page(): Rectangle? = app.surfaces("org.cef.").firstNotNullOfOrNull { it }

		/** The center and the corners. */
		fun Rectangle.samples(): List<Point> {
			val inner = Rectangle(this).apply { grow(-10, -10) }
			return listOf(inner.x, inner.maxX.toInt()).flatMap { x ->
				listOf(inner.y, inner.maxY.toInt()).map { y -> Point(x, y) }
			} + center
		}

		fun BufferedImage.colors(area: Rectangle): Set<Int> =
			getRGB(area.x, area.y, area.width, area.height, null, 0, area.width).toSet()
	}
}
