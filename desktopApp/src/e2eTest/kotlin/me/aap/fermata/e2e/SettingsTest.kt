package me.aap.fermata.e2e

import java.awt.Color
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import javax.accessibility.AccessibleRole
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, each one starts at the settings root. */
class SettingsTest {
	@get:Rule
	val rule = app

	@Before
	fun reset() {
		app.stopPlayback()
		openSettings()
	}

	@Test
	fun screens() {
		val start = app.log().length
		page("Theme", "Midnight") { page("New theme", "Accent color", "Edit theme") }
		page("Audio", "Audio track selector")
		page("Subtitles", "Subtitle track selector") {
			page("Generator", "Recognition engine")
			page("Translator", "The model is downloaded on first use.")
		}
		page("Chromecast", "Pass through 4K")
		page("Downloads", "No downloads")
		page("Key bindings", "Media stop")
		page("Services", "Speech recognition") {
			page("Speech recognition", "Language")
			page("Text to speech")
		}
		page("Network", "Host")
		page("Log", "Search")
		page("Licenses", "https://github.com/AndreyPavlenko/Fermata")
		page("Addons", "Folders") {
			page("AI Agent", "Provider")
			page("Install from repository", "Add repository", "Repositories")
			page("Create addon", "Entry URL")
			page("Addons folder", "Local Storage", "Select Folder")
		}
		assertEquals(emptyList(), app.log().drop(start).lines().filter { "][E][" in it })
	}

	@Test
	fun mediaSettings() {
		openTrack()
		app.clickRow(TRACK, InputEvent.BUTTON3_DOWN_MASK)
		// The rail has the same title.
		app.click("Settings item") { it.text == "Settings" && it.role != AccessibleRole.PAGE_TAB }
		val scope = "Applies to $TRACK.mp3"
		app.await(scope)
		// The folder is still shown during the transition.
		app.poll("media settings") { true.takeIf { title() == "$TRACK.mp3" } }
		page("Subtitles", scope) {
			page("Generator", scope)
			page("Translator", scope)
		}
		app.click("Back")
		app.awaitRow(TRACK)
	}

	@Test
	fun theme() {
		val prefs = app.configDir.resolve("Fermata.cfg")
		select("AMOLED") { it == Color.BLACK }
		select("Midnight") { it != Color.BLACK && it.red < 40 && it.green < 40 && it.blue < 40 }
		val light = select("Daylight") { minOf(it.red, it.green, it.blue) > 240 }
		app.poll("stored theme") { true.takeIf { prefs.isFile && "Light" in prefs.readText() } }
		// A second app with the same profile shows what a restart would. It opens at the same place.
		val own = app.window.bounds.apply { x = app.screen().width - width }
		app.resize(own)
		// The rule stops it.
		app.startProcess()
		app.poll("the theme in a new process", 40_000) {
			val screen = app.screen()
			val pixels =
				(0 until screen.height step 4).sumOf { y ->
					(0 until screen.width step 4).count { x -> !own.contains(x, y) && screen.getRGB(x, y) == light.rgb }
				}
			true.takeIf { pixels > 2_000 }
		}
	}

	@Test
	fun addonSwitch() {
		listOf("TV" to true, "Felex" to false).forEach { (addon, enabled) ->
			listOf(!enabled, enabled).forEach { on ->
				openSettings()
				open("Addons")
				app.reveal(addon)
				app.click("$addon switch") { it.role == AccessibleRole.CHECK_BOX && it.text == addon }
				if (addon == "Felex" && on) page(addon, "Dictionaries folder")
				app.click("Home")
				app.await("MEDIA LIBRARIES")
				app.poll<Boolean>("$addon tile: $on") {
					true.takeIf { app.nodes().any { it.role == AccessibleRole.PUSH_BUTTON && it.text == addon } == on }
				}
			}
		}
	}

	@Test
	fun keyBinding() {
		open("Key bindings")
		app.reveal("P")
		app.clickRow("P")
		app.reveal("Click")
		app.clickRow("Click")
		app.click("Play / pause")
		app.awaitRow("Click, Play / pause")
		openTrack()
		app.clickRow(TRACK)
		app.awaitPlaying(TRACK)
		app.key(KeyEvent.VK_P)
		app.await("Play")
		app.key(KeyEvent.VK_P)
		app.awaitPlaying(TRACK)
	}

	private fun openSettings() {
		app.click("Settings tab") { it.text == "Settings" && it.role == AccessibleRole.PAGE_TAB }
		app.poll("settings root") { true.takeIf { title() == "Settings" } }
		app.reveal("Theme")
	}

	private fun open(row: String) {
		app.reveal(row)
		app.clickRow(row)
	}

	/** Opens [row], a screen titled [title] with a row or text [content], runs [inner] there and returns. */
	private fun page(row: String, content: String? = null, title: String = row, inner: () -> Unit = {}) {
		val parent = title()
		open(row)
		app.poll("screen $title") { true.takeIf { title() == title } }
		if (content != null) app.awaitRow(content)
		inner()
		app.click("Back")
		app.poll("return from $title to $parent") { true.takeIf { title() == parent } }
	}

	/** The heading beside Back. */
	private fun title(): String? {
		val nodes = app.nodes()
		val back = nodes.firstOrNull { it.text == "Back" }?.bounds ?: return null
		return nodes
			.filter { it.role == AccessibleRole.LABEL && it.bounds.x > back.maxX }
			.filter { it.bounds.centerY in back.minY..back.maxY }
			.minByOrNull { it.bounds.x }
			?.text
	}

	private fun select(theme: String, match: (Color) -> Boolean): Color {
		app.click(theme)
		return app.poll("$theme colors") {
			// The empty margin at the right edge.
			val point = app.window.bounds.run { Point(maxX.toInt() - 8, centerY.toInt()) }
			Color(app.screen().getRGB(point.x, point.y)).takeIf(match)
		}
	}

	private fun openTrack() {
		folder
		app.openRoot("Folders", "Add folder")
		app.clickRow("Library")
		app.awaitRow(TRACK)
	}

	private companion object {
		const val TRACK = "01 First"
		val app = DesktopDriver()
		val folder by lazy {
			val dir = File(System.getProperty("user.home"), "Library").apply { mkdirs() }
			Media.audio(dir, "$TRACK.mp3", 300)
			app.addFolder(dir)
		}

		@JvmStatic
		@BeforeClass
		fun start() = app.start()
	}
}
