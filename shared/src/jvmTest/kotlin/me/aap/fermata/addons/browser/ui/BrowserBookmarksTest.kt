package me.aap.fermata.addons.browser.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import me.aap.fermata.addons.browser.data.BrowserTabs
import me.aap.fermata.core.prefs.browserPrefs
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class)
class BrowserBookmarksTest {
	private val a = Bookmark("https://a.test", "Page A")
	private val b = Bookmark("https://b.test", "Page B")
	private val page = PageSession()
	private val browser = BrowserTabs(PageEngine(page))

	private val stored: List<Bookmark>
		get() = browserPrefs.entries()["bookmarksJson"]?.let { Json.decodeFromString<List<Bookmark>>(it) }.orEmpty()

	/** Through the private property: it caches its value, so a write to the store may go unnoticed. */
	private fun store(json: String) {
		Class
			.forName("me.aap.fermata.addons.browser.ui.BrowserScreenKt")
			.getDeclaredMethod("setBookmarksJson", String::class.java)
			.apply { isAccessible = true }
			.invoke(null, json)
	}

	private fun store(vararg bookmarks: Bookmark) {
		store(Json.encodeToString(bookmarks.toList()))
	}

	private fun ComposeUiTest.showStart() {
		browser.open()
		setContent { MaterialTheme { BrowserScreen(browser) {} } }
	}

	private fun ComposeUiTest.showPage(item: Bookmark) {
		page.preset(item.url, item.title)
		if (page !in browser.started) browser.started += page
		waitForIdle()
	}

	private fun ComposeUiTest.star() = onNodeWithContentDescription("Bookmark this page")

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		store()
	}

	@AfterTest
	fun tearDown() = store()

	@Test
	fun starTogglesBookmarkOfCurrentPage() = runComposeUiTest {
		showStart()
		showPage(a)
		star().assertIsOff().performClick().assertIsOn()
		assertEquals(listOf(a), stored)

		star().performClick().assertIsOff()
		assertEquals(emptyList(), stored)
	}

	@Test
	fun retitledPageIsStillBookmarked() = runComposeUiTest {
		showStart()
		showPage(a)
		star().performClick()
		showPage(b)
		star().assertIsOff().performClick()
		assertEquals(listOf(a, b), stored)

		// The star now removes, so the URL cannot be added again.
		showPage(a.copy(title = "New title"))
		star().assertIsOn().performClick()
		assertEquals(listOf(b), stored)
	}

	@Test
	fun storedDuplicatesAreShownOnce() = runComposeUiTest {
		store(a, a.copy(title = "Copy"), b)
		showStart()
		onNodeWithText(a.title).assertExists()
		onNodeWithText(b.title).assertExists()
		onNodeWithText("Copy").assertDoesNotExist()
	}

	@Test
	fun tileRemovesOnlyItsBookmark() = runComposeUiTest {
		store(a, b)
		showStart()
		onAllNodesWithContentDescription("Remove bookmark")[0].performClick()
		onNodeWithText(a.title).assertDoesNotExist()
		onNodeWithText(b.title).assertExists()
		assertEquals(listOf(b), stored)
	}

	@Test
	fun tileOpensItsUrl() = runComposeUiTest {
		store(a, b)
		showStart()
		onNodeWithText(b.title).performClick()
		waitForIdle()
		assertEquals(listOf(b.url), page.loads)
		assertEquals(1, page.attached)
	}

	@Test
	fun corruptBookmarksAreTreatedAsEmpty() = runComposeUiTest {
		store("[{\"url\":")
		showStart()
		onNodeWithText("No bookmarks").assertExists()

		showPage(a)
		star().performClick().assertIsOn()
		assertEquals(listOf(a), stored)
	}
}
