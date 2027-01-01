package me.aap.fermata.e2e

import java.awt.Color
import java.awt.event.KeyEvent
import java.io.File
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.Before
import org.junit.Rule

class LifecycleTest {
	@get:Rule
	val app = DesktopDriver()
	private val media = File(System.getProperty("user.home"), "media").apply { mkdirs() }
	private val state = listOf("Fermata.cfg", "MediaLib.cfg", "browser.cfg", "secrets.bin").map(app.configDir::resolve) +
		listOf("state.cfg", "registry.bin").map(app.cacheDir::resolve)

	@Before
	fun reset() {
		state.forEach { it.delete() }
	}

	@Test
	fun terminateIdle() = launch(Child.Home)

	@Test
	fun terminatePlaying() = launch(Child.Video, Media.video(media).path)

	@Test
	fun closeWindow() {
		launch(Child.Video, Media.video(media).path) { process ->
			val script = app.cacheDir.resolve("close.js")
			script.writeText(
				"workspace.windowList().find(w => w.pid == ${process.pid()} && w.caption == 'Fermata').closeWindow()"
			)
			fun kwin(path: String, method: String, vararg args: String): String {
				val call = ProcessBuilder("qdbus6", "org.kde.KWin", path, method, *args).redirectErrorStream(true).start()
				if (!call.waitFor(5, SECONDS)) call.destroyForcibly().waitFor()
				val result = call.inputReader().readText().trim()
				check(call.exitValue() == 0) { result }
				return result
			}
			val id = kwin("/Scripting", "org.kde.kwin.Scripting.loadScript", script.path)
			kwin("/Scripting/Script$id", "org.kde.kwin.Script.run")
		}
		assertContains(app.log(), "Desktop window close requested")
	}

	@Test
	fun exitMenu() = launch(Child.Exit)

	@Test
	fun confirmExit() = launch(Child.Back)

	@Test
	fun restart() {
		// Command-line and Play URL items are deliberately transient. Play through Folders instead.
		val file = Media.video(media, "resume.mkv")
		launch(Child.Folder, file.name)
		launch(Child.Resume, file.name)
	}

	@Test
	fun damagedState() {
		state.forEach { it.writeBytes(byteArrayOf(-1, 0, 3, -128)) }
		launch(Child.Home)
	}

	@Test
	fun missingFile() = launch(Child.Missing, media.resolve("absent.mkv").path)

	private fun launch(scenario: Child, vararg args: String, exit: ((Process) -> Unit)? = null) {
		val ready = app.cacheDir.resolve("ready")
		listOf(ready, app.cacheDir.resolve("Fermata.log")).forEach { check(!it.exists() || it.delete()) }
		val process = app.startProcess(scenario.name, *args, entryPoint = Child::class.java)
		val descendants = mutableSetOf<ProcessHandle>()
		try {
			app.poll("$scenario in ${process.pid()}", 40_000) {
				check(process.isAlive) { "Early exit: ${process.exitValue()}" }
				check("Uncaught exception in thread main" !in app.log()) { "Child failed: $scenario, see Fermata.log" }
				descendants.addAll(process.descendants().toList())
				true.takeIf { ready.isFile }
			}
			when {
				exit != null -> exit(process)
				scenario.uiExit -> process.outputStream.use { it.write(1) }
				else -> process.destroy()
			}
			app.poll("shutdown of ${process.pid()}", 10_000) {
				descendants.addAll(process.descendants().toList())
				true.takeUnless { process.isAlive }
			}
			assertEquals(0, process.exitValue())
			val log = app.log()
			assertContains(log, "Player release complete")
			assertFalse(log.contains("timed out", ignoreCase = true))
			assertFalse(File(System.getProperty("e2e.reports"), "hs_err_pid${process.pid()}.log").exists())
			app.poll("descendants $descendants to exit", 2_000) { true.takeIf { descendants.none { it.isAlive } } }
		} finally {
			descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
		}
	}
}

/** Runs inside the child so the accessibility tree and video surface belong to this JVM. */
private enum class Child {
	Home,
	Video,
	Exit,
	Back,
	Folder,
	Resume,
	Missing;

	val uiExit get() = this == Exit || this == Back

	companion object {
		@JvmStatic
		fun main(args: Array<String>) {
			val scenario = valueOf(args.first())
			val app = DesktopDriver()
			if (scenario == Video || scenario == Missing) app.start(args.last()) else app.start()
			when (scenario) {
				Home -> app.await("MEDIA LIBRARIES")

				Video -> app.awaitVideo(Color.RED)

				Exit -> {
					app.click("Menu")
					app.await("Exit")
				}

				Back -> {
					app.await("MEDIA LIBRARIES")
					app.key(KeyEvent.VK_ESCAPE)
					app.await("Exit Fermata?")
				}

				Folder -> {
					app.click("Folders")
					app.await("No folders added yet")
					app.addFolder(File(System.getProperty("user.home"), "media"))
					app.clickRow("media")
					app.clickRow(args.last())
					app.awaitVideo(Color.RED)
					app.awaitVideo(Color.GREEN)
					// Five-second checkpoints are written three seconds later, not at shutdown.
					val library = app.configDir.resolve("MediaLib.cfg")
					app.poll("green checkpoint") {
						library.takeIf { it.isFile }?.readLines()?.firstOrNull {
							it.startsWith("p:") && it.substringAfterLast('=').toLongOrNull() in 10_000L..19_999L
						}
					}
				}

				Resume -> {
					app.click("Home")
					app.await("CONTINUE PLAYING")
					app.click(args.last()) { args.last() in it.text.orEmpty() }
					// Played from the start, it is red for 10 s.
					app.awaitVideo(Color.GREEN, 8_000)
				}

				Missing -> app.await("Playback failed")
			}
			app.cacheDir.resolve("ready").createNewFile()
			if (scenario.uiExit) {
				check(System.`in`.read() == 1)
				if (scenario == Exit) return app.click("Exit")
				// The dialog title and its confirmation button have the same name.
				val confirm = app.nodes().last { it.text == "Exit" }.bounds.center
				app.clickAt(confirm.x, confirm.y)
			}
		}
	}
}
