package me.aap.fermata.addons.browser.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import me.aap.fermata.addons.browser.data.BrowserTabs
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession
import me.aap.fermata.web.WebState

internal class PageSession : WebSession() {
	var attached = 0
	var size = IntSize.Zero
	val loads = mutableListOf<String>()

	fun setError(error: String?) = update { WebState(error = error) }

	override fun load(url: String) {
		loads += url
	}

	override fun back() = Unit

	override fun forward() = Unit

	override fun reload() = Unit

	override fun exitFullscreen() = Unit

	override fun addScript(source: String): () -> Unit = {}

	override fun evaluate(source: String) = Unit

	@Composable
	override fun Content(modifier: Modifier) {
		DisposableEffect(Unit) {
			attached++
			onDispose {}
		}
		Box(modifier.onSizeChanged { size = it })
	}
}

internal class PageEngine(private val session: WebSession) : WebEngine {
	override var requestFilter: RequestFilter? = null

	override fun createSession(headless: Boolean) = session

	override fun clearOrigin(origin: String) = Unit
}

@OptIn(ExperimentalTestApi::class)
class BrowserErrorTest {
	@Test
	fun desktopPageStaysAttachedBehindError() = runComposeUiTest {
		installTestPlatform()
		val page = PageSession()
		val browser = BrowserTabs(PageEngine(page))
		browser.started += browser.open()
		setContent { MaterialTheme { BrowserScreen(browser) {} } }
		waitForIdle()
		val full = page.size
		assertNotEquals(IntSize.Zero, full)

		page.setError("ERR_NAME_NOT_RESOLVED")
		waitForIdle()
		assertEquals(IntSize.Zero, page.size)

		page.setError(null)
		waitForIdle()
		assertEquals(full, page.size)
		assertEquals(1, page.attached)
	}
}
