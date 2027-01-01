package me.aap.fermata.addons.browser.data

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession
import me.aap.fermata.web.WebState

private class StubSession : WebSession() {
	var backs = 0
	var exits = 0
	var reloads = 0

	fun setState(canGoBack: Boolean, fullscreen: Boolean) =
		update { WebState(canGoBack = canGoBack, fullscreen = fullscreen) }

	override fun load(url: String) = Unit

	override fun back() {
		backs++
	}

	override fun forward() = Unit

	override fun reload() {
		reloads++
	}

	override fun exitFullscreen() {
		exits++
	}

	override fun addScript(source: String): () -> Unit = {}

	override fun evaluate(source: String) = Unit

	@Composable
	override fun Content(modifier: Modifier) = Unit
}

private class StubEngine : WebEngine {
	override var requestFilter: RequestFilter? = null
	val sessions = mutableListOf<StubSession>()

	override fun createSession(headless: Boolean): WebSession = StubSession().also { sessions += it }

	override fun clearOrigin(origin: String) = Unit
}

class BrowserTabsBackTest {
	private val engine = StubEngine()
	private lateinit var tabs: BrowserTabs
	private lateinit var page: StubSession

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		tabs = BrowserTabs(engine)
		page = tabs.open() as StubSession
		tabs.active = page
	}

	@Test
	fun rootWithoutHistoryIsNotConsumed() {
		assertFalse(tabs.back())
		assertEquals(0, page.backs)
	}

	@Test
	fun fullscreenExitsBeforeHistory() {
		page.setState(canGoBack = true, fullscreen = true)
		assertTrue(tabs.back())
		assertEquals(1, page.exits)
		assertEquals(0, page.backs, "history must not step back while fullscreen")
	}

	@Test
	fun tabOverviewClosesBeforeHistory() {
		page.setState(canGoBack = true, fullscreen = false)
		tabs.showTabs = true
		assertTrue(tabs.back())
		assertFalse(tabs.showTabs)
		assertEquals(0, page.backs, "history must not step back while tab overview is shown")
	}

	@Test
	fun stepsBackInPageHistory() {
		page.setState(canGoBack = true, fullscreen = false)
		assertTrue(tabs.back())
		assertEquals(1, page.backs)
	}

	@Test
	fun desktopModeAppliesToAllTabsAndReloadsActive() {
		tabs.load(page, "https://a.com")
		val second = tabs.open() as StubSession
		try {
			tabs.desktopMode = true
			assertTrue(page.desktopMode && second.desktopMode)
			assertEquals(0, second.reloads, "an unstarted tab has nothing to reload")
			tabs.load(second, "https://b.com")
			tabs.desktopMode = true
			assertEquals(0, second.reloads, "an unchanged mode must not reload")
			tabs.desktopMode = false
			assertFalse(page.desktopMode || second.desktopMode)
			assertEquals(1, second.reloads)
			assertEquals(0, page.reloads, "a background tab must keep its page")
			tabs.desktopMode = true
			assertTrue(tabs.open().desktopMode)
		} finally {
			tabs.desktopMode = false
		}
	}

	@Test
	fun noActiveTabIsNotConsumed() {
		tabs.active = null
		assertFalse(tabs.back())
	}
}
