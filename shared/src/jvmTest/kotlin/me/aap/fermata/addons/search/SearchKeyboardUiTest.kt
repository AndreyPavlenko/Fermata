package me.aap.fermata.addons.search

import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.addons.search.ui.SearchScreen
import me.aap.fermata.media.Media
import me.aap.fermata.test.installTestPlatform

/** Not in SearchUiTest: the insets can be set only on the JVM. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class, InternalComposeUiApi::class)
class SearchKeyboardUiTest {
	private val owner =
		object : ViewModelStoreOwner {
			override val viewModelStore = ViewModelStore()
		}

	private val provider =
		object : SearchProvider {
			override val id = "filters"
			override val title = "Filters"

			@Composable
			override fun Filters(onSearch: () -> Unit) = repeat(6) { OutlinedTextField("", {}, label = { Text("Field $it") }) }

			override fun search(text: String): Flow<Media> = emptyFlow()
		}

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
	}

	@AfterTest
	fun tearDown() {
		owner.viewModelStore.clear()
		Dispatchers.resetMain()
	}

	@Test
	fun focusedFieldMovesAboveKeyboardUiTest() = runComposeUiTest {
		var keyboard by mutableIntStateOf(0)
		val insets =
			object : PlatformWindowInsets {
				override val ime = PlatformInsets(getBottom = { keyboard })
			}
		setContent {
			CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalPlatformWindowInsets provides insets) {
				SearchScreen(MutableStateFlow(listOf(provider)), MutableStateFlow(null)) {}
			}
		}
		val field = onNodeWithText("Field 5")
		val visible = onRoot().getUnclippedBoundsInRoot().bottom - 400.dp
		field.performClick()
		field.assertIsFocused().assertIsDisplayed()
		assertTrue(field.getUnclippedBoundsInRoot().top > visible, "The keyboard would not cover the field")

		// The keyboard opens after the focus. The density is 1.
		keyboard = 400
		waitForIdle()
		field.assertIsFocused()
		assertTrue(field.getUnclippedBoundsInRoot().bottom <= visible + 1.dp, "The keyboard covers the field")
	}
}
