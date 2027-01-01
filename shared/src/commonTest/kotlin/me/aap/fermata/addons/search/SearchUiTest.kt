package me.aap.fermata.addons.search

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.addons.search.ui.SearchScreen
import me.aap.fermata.media.ExternalMedia
import me.aap.fermata.media.Media
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class SearchUiTest {
	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
	}

	private val owner =
		object : ViewModelStoreOwner {
			override val viewModelStore = ViewModelStore()
		}

	@AfterTest
	fun tearDown() {
		owner.viewModelStore.clear()
		Dispatchers.resetMain()
	}

	private val good =
		object : SearchProvider {
			override val id = "good"
			override val title = "Good"

			override fun search(text: String): Flow<Media> = flow { emit(ExternalMedia("/good.mp4")) }
		}

	private val bad =
		object : SearchProvider {
			override val id = "bad"
			override val title = "Bad"

			override fun search(text: String): Flow<Media> = flow<Media> { throw IllegalStateException("boom") }
		}

	@Test
	fun showsResultsOfWorkingProviderUiTest() = runComposeUiTest {
		setContent {
			CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
				SearchScreen(MutableStateFlow(listOf(good, bad)), MutableStateFlow(null)) {}
			}
		}
		onNodeWithText("Good").performClick()
		onAllNodesWithText("Search").onLast().performClick()
		waitUntilExactlyOneExists(hasText("good.mp4"))
	}

	@Test
	fun failingProviderShowsEmptyStateUiTest() = runComposeUiTest {
		setContent {
			CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
				SearchScreen(MutableStateFlow(listOf(good, bad)), MutableStateFlow(null)) {}
			}
		}
		onNodeWithText("Bad").performClick()
		onAllNodesWithText("Search").onLast().performClick()
		waitUntilExactlyOneExists(hasText("Nothing found"))
	}
}
