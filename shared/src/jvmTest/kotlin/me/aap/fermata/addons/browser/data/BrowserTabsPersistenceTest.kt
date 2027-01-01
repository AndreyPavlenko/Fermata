package me.aap.fermata.addons.browser.data

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession

private class FakeSession : WebSession() {
	val loads = mutableListOf<String>()

	override fun load(url: String) {
		loads += url
		preset(url, "Title of $url")
	}

	override fun back() = Unit

	override fun forward() = Unit

	override fun reload() = Unit

	override fun exitFullscreen() = Unit

	override fun addScript(source: String): () -> Unit = {}

	override fun evaluate(source: String) = Unit

	@Composable
	override fun Content(modifier: Modifier) = Unit
}

private object FakeEngine : WebEngine {
	override var requestFilter: RequestFilter? = null

	override fun createSession(headless: Boolean): WebSession = FakeSession()

	override fun clearOrigin(origin: String) = Unit
}

class BrowserTabsPersistenceTest {
	@Test
	fun restoresTabsWithoutLoadingUntilDisplayed() = runBlocking {
		installTestPlatform()
		val before = BrowserTabs(FakeEngine)
		before.openInitial()
		before.load(before.tabs[0], "https://a.test")
		before.open()
		before.load(before.tabs[1], "https://b.test")
		before.open() // A blank tab is not saved.
		before.active = before.tabs[1]
		val saving = launch { before.persist() }
		delay(200)
		saving.cancel()

		val after = BrowserTabs(FakeEngine)
		after.openInitial()
		assertEquals(listOf("https://a.test", "https://b.test"), after.tabs.map { it.state.value.url })
		assertEquals(
			"Title of https://a.test",
			after.tabs[0]
				.state.value.title
		)
		assertSame(after.tabs[1], after.active)
		assertEquals(after.tabs.toList(), after.listed)

		val shown = after.tabs[1] as FakeSession
		after.resume(shown)
		after.resume(shown)
		assertEquals(listOf("https://b.test"), shown.loads)
		assertEquals(emptyList(), (after.tabs[0] as FakeSession).loads)

		// Closing every tab must not bring the saved ones back.
		after.tabs.toList().forEach(after::close)
		after.openInitial()
		assertEquals(listOf(""), after.tabs.map { it.state.value.url })
	}
}
