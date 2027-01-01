package me.aap.fermata.addons.playlists

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addons.playlists.ui.PlaylistsScreen
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.playlist.PlaylistProvider
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class PlaylistsUiTest {
	private lateinit var registration: AutoCloseable

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
		registration = MediaLib.register(PlaylistProvider, listed = false)
	}

	@AfterTest
	fun tearDown() {
		registration.close()
		Dispatchers.resetMain()
	}

	@Test
	fun emptyRootShowsHint() = runComposeUiTest {
		setContent { PlaylistsScreen(PlaylistProvider.id) {} }
		waitUntilExactlyOneExists(hasText("No playlists yet"))
		onNodeWithText("Long-press an item in Folders or TV to add it").assertExists()
	}

	@Test
	fun confirmedRemoveDeletesPlaylist() = runComposeUiTest {
		PlaylistProvider.add("Mix", emptyList())
		setContent { PlaylistsScreen(PlaylistProvider.id) {} }
		waitUntilExactlyOneExists(hasText("Mix"))
		onNodeWithContentDescription("Remove").performClick()
		waitUntilExactlyOneExists(hasText("Remove \"Mix\" from the list?"))
		onAllNodesWithText("Remove").filterToOne(hasClickAction()).performClick()
		waitUntilDoesNotExist(hasText("Mix"))
		onNodeWithText("No playlists yet").assertExists()
	}
}
