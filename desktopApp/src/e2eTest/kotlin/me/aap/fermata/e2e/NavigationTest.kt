package me.aap.fermata.e2e

import java.awt.Color
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.io.File
import javax.accessibility.AccessibleRole
import kotlin.test.Test
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, they share the added [library]. */
class NavigationTest {
	@get:Rule
	val rule = app

	@Before
	fun reset() {
		app.closePlayer()
		app.resize(bounds)
		app.stopPlayback()
		app.click("Home")
		app.await("MEDIA LIBRARIES")
	}

	@Test
	fun crumbLevels() {
		openMusic()
		crumb("Library")
		app.awaitRow("Music")
		app.clickRow("Music")
		app.awaitRow(CLIP)
		// The first level is collapsed in a narrow window.
		app.click("Earlier levels")
		crumb("Folders")
		app.await("Add folder")
	}

	@Test
	fun folderCrumbResetsBack() {
		openMusic()
		crumb("Library")
		app.awaitRow("Music")
		crumb("Folders")
		awaitRoot("Add folder")
	}

	@Test
	fun playlistCrumbResetsBack() {
		openMusic()
		app.clickRow(TRACK, InputEvent.BUTTON3_DOWN_MASK)
		app.click("Add to playlist")
		app.click("Add to playlist (1)")
		app.click("New playlist")
		app.type("Mix")
		app.click("Create")
		app.awaitGone("Create")
		app.click("Playlists")
		app.clickRow("Mix")
		app.awaitRow(TRACK)
		crumb("Playlists")
		awaitRoot("Mix")
	}

	@Test
	fun tvCrumbResetsBack() {
		val list = home.resolve("tv.m3u")
		list.writeText("#EXTM3U\n#EXTINF:-1,Channel\n${Media.video(home, "channel.mkv").path}\n")
		app.addTvSource("Local TV", list.path)
		app.clickRow("Local TV")
		app.awaitRow("Channel")
		crumb("TV")
		awaitRoot("Add source")
	}

	@Test
	fun narrowWindow() = playIn(Dimension(400, 600), emptyList())

	@Test
	fun wideWindow() = playIn(Dimension(1500, 850), listOf("Folders", "Library"))

	private fun playIn(size: Dimension, crumbs: List<String>) {
		app.resize(Rectangle(bounds.location, size))
		awaitInside("Folders", "TV", "Browser")
		openMusic()
		awaitInside(TRACK, CLIP, "Menu")
		app.poll("crumbs $crumbs") {
			val shown = app.nodes().filter { it.role == AccessibleRole.PUSH_BUTTON }.map { it.text }
			true.takeIf { listOf("Folders", "Library").filter { it in shown } == crumbs }
		}
		app.clickRow(TRACK)
		app.awaitPlaying(TRACK)
		awaitInside(TRACK, "Previous", "Pause", "Next", "Stop", nodes = app::panel)
		app.clickRow(CLIP)
		app.awaitVideo(Color.RED)
		app.showControls()
		awaitInside("Pause", "Fullscreen")
		app.poll("video inside the window") { app.video()?.takeIf(app.window.bounds::contains) }
	}

	/** The window contains [items] completely, and none of them overlaps another one. */
	private fun awaitInside(vararg items: String, nodes: () -> List<Node> = app::nodes) {
		app.poll("${items.toList()} inside the window") {
			val shown = nodes()
			val bounds = items.map { item -> shown.firstOrNull { it.isRow(item) || it.description == item }?.bounds }
			val window = app.window.bounds
			true.takeIf {
				bounds.all { it != null && window.contains(it) } &&
					bounds.withIndex().none { (i, a) -> bounds.drop(i + 1).any { a!!.intersects(it!!) } }
			}
		}
	}

	/** Clicks the level [title] in the top bar; the rail has the same titles. */
	private fun crumb(title: String) = app.click("crumb $title") { it.text == title && it.role != AccessibleRole.PAGE_TAB }

	/** The first screen has no level to go back to. */
	private fun awaitRoot(row: String) {
		app.awaitRow(row)
		app.awaitGone("Back", 5_000)
	}

	private companion object {
		const val TRACK = "01 First"
		const val CLIP = "clip.mkv"
		val app = DesktopDriver()
		val home = File(System.getProperty("user.home"))
		lateinit var bounds: Rectangle

		/** Added by the first test that needs it. */
		val library by lazy {
			val music = home.resolve("Library/Music").apply { mkdirs() }
			Media.audio(music, "$TRACK.mp3", 300)
			Media.video(music, CLIP)
			app.addFolder(home.resolve("Library"))
		}

		@JvmStatic
		@BeforeClass
		fun start() {
			app.start()
			app.await("MEDIA LIBRARIES")
			bounds = app.window.bounds
		}

		fun openMusic() {
			library
			app.openRoot("Folders", "Add folder")
			app.clickRow("Library")
			app.clickRow("Music")
			app.awaitRow(CLIP)
		}
	}
}
