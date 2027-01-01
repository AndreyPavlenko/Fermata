package me.aap.fermata.e2e

import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import javax.accessibility.AccessibleRole
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.Rule

class TypingTest {
	@get:Rule
	val app = DesktopDriver()

	@Test
	fun fastTyping() {
		app.start()
		app.await("MEDIA LIBRARIES")
		app.click("Menu")
		app.click("Play URL")
		app.await("File path or stream URL")
		checkTyping("Play URL")
		app.key(KeyEvent.VK_ESCAPE)

		app.click("Search")
		val field = app.poll("search field") { app.nodes().firstOrNull { it.role == AccessibleRole.TEXT } }
		app.clickAt(field.bounds.centerX.toInt(), field.bounds.centerY.toInt())
		checkTyping("Search")

		app.click("Home")
		app.click("Browser")
		app.click("Search or enter address")
		checkTyping("Browser")
	}

	private fun checkTyping(field: String) {
		val clipboard = Toolkit.getDefaultToolkit().systemClipboard
		for (delay in listOf(30, 10)) {
			val text = "abcdefghijklmnopqrstuvwxyz1234567890abcdefghijklmnopqrstuv$delay"
			app.key(KeyEvent.VK_CONTROL, KeyEvent.VK_A)
			// Use the robot directly: key() settles before each keystroke.
			text.forEach {
				val code = KeyEvent.getExtendedKeyCodeForChar(it.code)
				app.robot.keyPress(code)
				app.robot.keyRelease(code)
				app.robot.delay(delay)
			}
			clipboard.setContents(StringSelection(""), null)
			app.key(KeyEvent.VK_CONTROL, KeyEvent.VK_A)
			app.key(KeyEvent.VK_CONTROL, KeyEvent.VK_C)
			val actual = app.poll("copy from $field") {
				(clipboard.getData(DataFlavor.stringFlavor) as String).ifEmpty { null }
			}
			assertEquals(text, actual, "$field at $delay ms/key")
		}
	}
}
