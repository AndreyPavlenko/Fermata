package me.aap.fermata.e2e

import java.awt.event.KeyEvent
import kotlin.test.Test
import org.junit.Rule

/** Separate from [NavigationTest]: the played media would add tiles and change the focus order. */
class KeyboardTest {
	@get:Rule
	val app = DesktopDriver()

	@Test
	fun navigate() {
		app.start()
		app.await("MEDIA LIBRARIES")
		// Tab enters the tiles, the arrows move between them.
		repeat(2) { app.key(KeyEvent.VK_TAB) }
		app.key(KeyEvent.VK_RIGHT)
		app.key(KeyEvent.VK_ENTER)
		app.await("Add source")
		app.key(KeyEvent.VK_ESCAPE)
		app.await("MEDIA LIBRARIES")
		app.key(KeyEvent.VK_ESCAPE)
		app.await("Exit Fermata?")
		app.key(KeyEvent.VK_ESCAPE)
		app.awaitGone("Exit Fermata?")
		app.await("MEDIA LIBRARIES")
	}
}
