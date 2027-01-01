@file:Suppress("JAVA_MODULE_DOES_NOT_EXPORT_PACKAGE")

package me.aap.fermata.e2e

import androidx.compose.runtime.Recomposer
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.LockSupport
import javax.accessibility.Accessible
import javax.accessibility.AccessibleRole
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import me.aap.fermata.JVMPlatform
import me.aap.fermata.main
import org.hamcrest.SelfDescribing
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import sun.awt.SunToolkit

data class Node(val text: String?, val description: String?, val role: AccessibleRole, val bounds: Rectangle)

/** Use as a JUnit rule. One in-process launch per class; process launches can share the same profile. */
class DesktopDriver : TestWatcher() {
	val configDir: File = JVMPlatform.configDirPath.toFile().apply { mkdirs() }
	val cacheDir: File = JVMPlatform.cacheDirPath.toFile().apply { mkdirs() }
	val robot: Robot by lazy { Robot() }
	private var child: Process? = null

	@Volatile private var failure: Throwable? = null

	fun start(vararg args: String) {
		thread(name = "desktop-main") {
			try {
				main(arrayOf(*args))
				failure = IllegalStateException("App exited")
			} catch (e: Throwable) {
				failure = e
			}
		}
		// main must load the bundled GLib before AWT initializes fontconfig.
		poll("startup", 30_000) { runCatching { JVMPlatform.requestExit }.getOrNull() }
	}

	/** An optional test entry point can drive the app's accessibility tree inside the child. */
	fun startProcess(vararg args: String, entryPoint: Class<*>? = null): Process {
		check(child?.isAlive != true)
		val classpath = buildList {
			add(System.getProperty("e2e.classpath"))
			if (entryPoint != null) {
				listOf(entryPoint, TestWatcher::class.java, SelfDescribing::class.java).forEach {
					add(File(it.protectionDomain.codeSource.location.toURI()).path)
				}
			}
		}
		return ProcessBuilder(
			"${System.getProperty("java.home")}/bin/java",
			"--enable-native-access=ALL-UNNAMED",
			"--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
			"-XX:ErrorFile=$reports/hs_err_pid%p.log",
			"-De2e.reports=$reports",
			"-De2e.child=true",
			"-Djava.library.path=${System.getProperty("java.library.path")}",
			"-Duser.home=${System.getProperty("user.home")}",
			"-cp",
			classpath.joinToString(File.pathSeparator),
			entryPoint?.name ?: "me.aap.fermata.MainKt",
			*args
		).inheritIO().redirectInput(ProcessBuilder.Redirect.PIPE).start().also { child = it }
	}

	fun nodes(): List<Node> {
		val snapshot = FutureTask {
			buildList {
				fun visit(item: Accessible) {
					val ctx = item.accessibleContext ?: return
					val component = ctx.accessibleComponent
					val point = component?.locationOnScreen
					if (point != null && !component.bounds.isEmpty) {
						add(Node(ctx.accessibleName, ctx.accessibleDescription, ctx.accessibleRole, Rectangle(point, component.size)))
					}
					repeat(ctx.accessibleChildrenCount) { ctx.getAccessibleChild(it)?.let(::visit) }
				}
				Window.getWindows().filter { it.isShowing }.forEach(::visit)
			}
		}
		EventQueue.invokeLater(snapshot)
		return snapshot.get(5, SECONDS)
	}

	fun await(text: String, timeoutMs: Long = 15_000): Node =
		poll(text, timeoutMs) { nodes().firstOrNull { it.text == text || it.description == text } }

	fun awaitGone(text: String, timeoutMs: Long = 15_000) {
		poll("$text to disappear", timeoutMs) { true.takeIf { nodes().none { it.text == text || it.description == text } } }
	}

	fun click(text: String, count: Int = 1) = click(text, count) { it.text == text || it.description == text }

	/** For the nodes whose text may change before the click, e.g. when the metadata is loaded. */
	fun click(target: String, count: Int = 1, button: Int = InputEvent.BUTTON1_DOWN_MASK, match: (Node) -> Boolean) {
		fun find() = poll(target) { nodes().firstOrNull(match) }
		find()
		// It may still be moving.
		settle()
		val bounds = find().bounds
		clickAt(bounds.centerX.toInt(), bounds.centerY.toInt(), count, button)
	}

	fun clickAt(x: Int, y: Int, count: Int = 1, button: Int = InputEvent.BUTTON1_DOWN_MASK) {
		settle()
		robot.mouseMove(x, y)
		repeat(count) {
			robot.mousePress(button)
			robot.mouseRelease(button)
		}
	}

	/** Presses [codes] in order and releases them in reverse. */
	fun key(vararg codes: Int) {
		fun press(index: Int) {
			val code = codes.getOrNull(index) ?: return
			robot.keyPress(code)
			try {
				press(index + 1)
			} finally {
				robot.keyRelease(code)
			}
		}
		settle()
		press(0)
	}

	/**
	 * Waits for the previous input and the animations it started: a field may still be gaining focus and a closing
	 * dialog can swallow clicks intended for the window underneath it.
	 */
	fun settle() {
		// Endless animations always have pending work, but also frequent frames, so the wait is bounded.
		val deadline = System.nanoTime() + MILLISECONDS.toNanos(SETTLE_MS)
		// JBR's realSync timeout excludes its initial EDT barrier. Never hold the input Robot while waiting.
		val idle = synchronized(sync) {
			pending?.takeUnless { it.isDone } ?: sync.submit {
				(Toolkit.getDefaultToolkit() as SunToolkit).realSync(SETTLE_MS)
			}.also { pending = it }
		}
		try {
			idle.get(deadline - System.nanoTime(), NANOSECONDS)
		} catch (_: TimeoutException) {
			return
		}
		while (Recomposer.runningRecomposers.value.any { it.hasPendingWork } && System.nanoTime() < deadline) {
			LockSupport.parkNanos(MILLISECONDS.toNanos(5))
		}
	}

	/** Types printable ASCII into the focused field; the private session has the US layout. */
	fun type(text: String) = text.forEach {
		val shifted = SHIFTED.indexOf(it)
		val code = KeyEvent.getExtendedKeyCodeForChar((if (shifted < 0) it else UNSHIFTED[shifted]).code)
		if (shifted >= 0 || it.isUpperCase()) key(KeyEvent.VK_SHIFT, code) else key(code)
	}

	/** The whole virtual output, including the GStreamer and JCEF surfaces. */
	fun screen(): BufferedImage {
		val file = File.createTempFile("screen", ".png")
		try {
			capture(file)
			return ImageIO.read(file)
		} finally {
			file.delete()
		}
	}

	/** The Fermata.log of the app so far, "" if absent. */
	fun log(): String = cacheDir.resolve("Fermata.log").takeIf { it.isFile }?.readText().orEmpty()

	/** The showing main app window. */
	val window: Window
		get() = poll("window") { Window.getWindows().firstOrNull { it.isShowing && it is Frame && it.title == "Fermata" } }

	private fun capture(file: File) {
		val process = ProcessBuilder("spectacle", "-b", "-n", "-f", "-o", file.path).inheritIO().start()
		if (!process.waitFor(10, SECONDS)) process.destroyForcibly().waitFor()
		check(process.exitValue() == 0 && file.length() > 0) { "Spectacle failed" }
	}

	/** Returns the first non-null result of [probe]; fails after [timeoutMs] or as soon as the app fails. */
	fun <T : Any> poll(target: String, timeoutMs: Long = 15_000, probe: () -> T?): T {
		val deadline = System.nanoTime() + MILLISECONDS.toNanos(timeoutMs)
		do {
			failure?.let { throw it }
			probe()?.let { return it }
			LockSupport.parkNanos(MILLISECONDS.toNanos(50))
		} while (System.nanoTime() < deadline)
		val visible = runCatching { nodes().mapNotNull { it.text ?: it.description } }
		error("Timed out waiting for $target after $timeoutMs ms: ${visible.getOrElse { "Snapshot failed: $it" }}")
	}

	override fun failed(e: Throwable, description: Description) {
		val dir = File(reports, "${description.className}/${description.methodName}").apply { mkdirs() }
		val screenshot = dir.resolve("screen.png")
		val log = dir.resolve("Fermata.log")
		println("Failure artifacts: $screenshot, $log")
		screenshot.delete()
		runCatching { capture(screenshot) }.onFailure(e::addSuppressed)
		runCatching { cacheDir.resolve(log.name).copyTo(log, overwrite = true) }.onFailure(e::addSuppressed)
	}

	override fun finished(description: Description) {
		child?.let {
			it.destroy()
			if (!it.waitFor(10, SECONDS)) it.destroyForcibly().waitFor()
		}
	}

	@OptIn(ExperimentalPathApi::class)
	private companion object {
		const val SETTLE_MS = 500L
		val sync = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory())
		var pending: Future<*>? = null
		const val SHIFTED = "~!@#$%^&*()_+{}|:\"<>?"
		const val UNSHIFTED = "`1234567890-=[]\\;',./"
		val reports = File(checkNotNull(System.getProperty("e2e.reports")) { "Run with :desktopApp:e2eTest" })

		init {
			// forkEvery = 1: reset once per class, not between process restarts.
			val home = File(System.getenv("XDG_RUNTIME_DIR"), "app")
			check(home.path == System.getProperty("user.home"))
			if (!java.lang.Boolean.getBoolean("e2e.child")) {
				home.toPath().deleteRecursively()
				check(home.mkdir())
			}
		}
	}
}
