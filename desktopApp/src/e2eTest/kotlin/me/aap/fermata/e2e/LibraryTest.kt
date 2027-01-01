package me.aap.fermata.e2e

import java.awt.Color
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import javax.accessibility.AccessibleRole
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule

/** One app for all the tests, they share the added [library]. */
class LibraryTest {
	@get:Rule
	val rule = app

	@Before
	fun reset() = app.stopPlayback()

	@Test
	fun addFolder() {
		val albums = home.resolve("Albums").apply { resolve("Live").mkdirs() }
		Media.audio(albums, "Studio.mp3")
		Media.audio(albums.resolve("Live"), "Concert.mp3")
		app.addFolder(albums)
		app.clickRow("Albums")
		app.awaitRow("Studio")
		app.clickRow("Live")
		app.awaitRow("Concert")
		assertTrue(app.nodes().none { it.isRow("Studio") })
		app.click("Back")
		app.awaitRow("Studio")
		app.click("Back")
		app.awaitRow("Albums")
		app.await("Add folder")
	}

	@Test
	fun playTrack() {
		open("Music")
		app.clickRow("01 First")
		app.awaitPlaying("01 First")
		app.poll("tags in the panel") {
			app.panel().firstOrNull { it.text.orEmpty().startsWith("E2E Artist · E2E Album") }
		}
		assertTrue(isAudible())
	}

	@Test
	fun nextPrevious() {
		open("Music")
		app.clickRow("01 First")
		app.awaitPlaying("01 First")
		app.click("Next")
		app.awaitPlaying("02 Second")
		app.click("Next")
		app.awaitPlaying("03 Third")
		app.click("Previous")
		app.awaitPlaying("02 Second")
		app.click("Previous")
		app.awaitPlaying("01 First")
	}

	@Test
	fun playVideo() {
		open("Music")
		app.clickRow("04 Clip.mkv")
		app.awaitVideo(Color.RED)
		app.awaitVideo(Color.GREEN)
	}

	@Test
	fun autoAdvance() {
		open("Short")
		app.clickRow("1 Short")
		listOf("1 Short", "2 Short", "3 Short").forEach { app.awaitPlaying(it) }
		app.awaitStopped("3 Short")
	}

	@Test
	fun browseWhilePlaying() {
		open("Music")
		app.clickRow("01 First")
		app.awaitPlaying("01 First")
		listOf("TV" to "Add source", "Search" to "Subtitle", "Settings" to "Playback & Media", "Home" to "MEDIA LIBRARIES")
			.forEach { (tab, content) ->
				app.click(tab)
				app.await(content)
				app.awaitPlaying("01 First")
			}
		app.click("Stop")
		app.awaitStopped("01 First")
		assertFalse(isAudible())
	}

	@Test
	fun playlist() {
		open("Music")
		app.clickRow("01 First", InputEvent.BUTTON3_DOWN_MASK)
		app.click("Add to playlist")
		app.clickRow("03 Third")
		app.click("Add to playlist (2)")
		app.click("New playlist")
		app.type("Mix #1")
		app.click("Create")
		app.awaitGone("Create")
		app.click("Playlists")
		app.clickRow("Mix #1")
		app.clickRow("01 First")
		app.awaitPlaying("01 First")
		app.click("Next")
		app.awaitPlaying("03 Third")
	}

	@Test
	fun search() {
		library
		app.click("Search")
		app.click("search field") { it.role == AccessibleRole.TEXT && it.text == "Search" }
		app.type("needle")
		app.key(KeyEvent.VK_ENTER)
		app.awaitRow("Hidden Needle")
		assertTrue(app.nodes().none { it.isRow("01 First") })
		app.clickRow("Hidden Needle")
		app.awaitPlaying("Hidden Needle")
	}

	@Test
	fun specialNames() {
		open(SPECIAL)
		names.forEach {
			app.clickRow(it)
			app.awaitPlaying(it)
		}
	}

	private companion object {
		const val SPECIAL = "Папка #1 100% 'x'"
		val names = listOf("a b  c", "Песня №1", "c#1", "100%", "%41%2F", "it's \"q\"", "what?&x=1")
		val app = DesktopDriver()
		val home = File(System.getProperty("user.home"))

		/** Added by the first test that needs it. */
		val library by lazy {
			val dir = home.resolve("Library")
			fun folder(name: String) = dir.resolve(name).apply { mkdirs() }
			val music = folder("Music")
			// The positions are resumed, so the tests must not reach the end together.
			listOf("01 First.mp3", "02 Second.flac", "03 Third.ogg").forEach { Media.audio(music, it, 300) }
			Media.video(music, "04 Clip.mkv")
			val short = folder("Short")
			listOf("1 Short.mp3", "2 Short.flac", "3 Short.ogg").forEach { Media.audio(short, it, 7) }
			Media.audio(folder("Deep/Deeper"), "Hidden Needle.mp3")
			val special = folder(SPECIAL)
			names.forEach { Media.audio(special, "$it.mp3") }
			app.addFolder(dir)
		}

		@JvmStatic
		@BeforeClass
		fun start() = app.start()

		fun open(folder: String) {
			library
			app.openRoot("Folders", "Add folder")
			app.clickRow("Library")
			app.clickRow(folder)
		}

		/** Whether the app sends a signal to the private null sink, the only output of the session. */
		fun isAudible(): Boolean {
			val format = arrayOf("--format=s16le", "--rate=48000", "--channels=1")
			// parec never ends by itself; the timeout also ends a blocked read.
			val recorder =
				ProcessBuilder("timeout", "-k", "1", "10", "parec", "-d", "fermata.monitor", *format)
					.redirectError(ProcessBuilder.Redirect.INHERIT)
					.start()
			try {
				// One second.
				val samples = recorder.inputStream.readNBytes(96_000)
				check(samples.size == 96_000) { "Recorded only ${samples.size} bytes" }
				return (samples.indices step 2).any { abs((samples[it + 1].toInt() shl 8) or (samples[it].toInt() and 0xff)) > 500 }
			} finally {
				recorder.destroy()
				recorder.waitFor()
			}
		}
	}
}
