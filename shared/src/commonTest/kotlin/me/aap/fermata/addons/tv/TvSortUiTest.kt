package me.aap.fermata.addons.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.dp
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addons.tv.data.TvMediaProvider
import me.aap.fermata.addons.tv.data.provider.TvChannel
import me.aap.fermata.addons.tv.data.provider.TvGroup
import me.aap.fermata.addons.tv.data.provider.TvSort
import me.aap.fermata.addons.tv.data.provider.TvSortBy
import me.aap.fermata.addons.tv.data.provider.TvSortReverse
import me.aap.fermata.addons.tv.data.provider.TvSource
import me.aap.fermata.addons.tv.data.provider.orderTvChildren
import me.aap.fermata.addons.tv.ui.TvScreen
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.route
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TvSortUiTest {
	private lateinit var registration: AutoCloseable
	private val added = mutableListOf<TvSource>()

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
		registration = MediaLib.register(TvMediaProvider, listed = false)
	}

	@AfterTest
	fun tearDown() {
		added.forEach { src ->
			MediaPrefs.reset(src, TvSortBy)
			MediaPrefs.reset(src, TvSortReverse)
			TvMediaProvider.remove(src)
		}
		added.clear()
		registration.close()
		Dispatchers.resetMain()
	}

	private fun addSource(uid: String, name: String, m3u: String): TvSource.M3u {
		val p = getPlatform()
		val file = p.cacheDirPath / "$uid-src.m3u"
		p.fileSystem.write(file) { writeUtf8(m3u) }
		return TvSource.M3u(uid, name, file.toString(), emptyList()).also {
			TvMediaProvider.add(it)
			added += it
		}
	}

	private fun channel(name: String, parent: Browsable) = object : TvChannel(name, parent) {}

	@Test
	fun naturalOrderAndReverseForGroupsAndChannels() {
		val src = TvSource.M3u("s-order", "Src", "", emptyList())
		val groups = listOf(TvGroup("Group 10", src), TvGroup("group 2", src), TvGroup("Group 1", src))
		val channels = listOf(channel("Ch 10", src), channel("ch 2", src), channel("Ch 1", src))

		assertEquals(
			listOf("Group 10", "group 2", "Group 1", "Ch 10", "ch 2", "Ch 1"),
			orderTvChildren(groups, channels, TvSort.Original, false).map { it.name }
		)
		assertEquals(
			listOf("Group 1", "group 2", "Group 10", "Ch 1", "ch 2", "Ch 10"),
			orderTvChildren(groups, channels, TvSort.Original, true).map { it.name }
		)
		assertEquals(
			listOf("Group 1", "group 2", "Group 10", "Ch 1", "ch 2", "Ch 10"),
			orderTvChildren(groups, channels, TvSort.Name, false).map { it.name }
		)
		assertEquals(
			listOf("Group 10", "group 2", "Group 1", "Ch 10", "ch 2", "Ch 1"),
			orderTvChildren(groups, channels, TvSort.Name, true).map { it.name }
		)
	}

	@Test
	fun wideScreenShowsSortButtonAndSortsNaturally() = runComposeUiTest {
		val src =
			addSource(
				"sort-wide",
				"WideTV",
				"""
				#EXTM3U
				#EXTINF:-1,Ch 10
				http://example.org/10
				#EXTINF:-1,Ch 2
				http://example.org/2
				#EXTINF:-1,Ch 1
				http://example.org/1
				""".trimIndent()
			)
		setContent {
			Box(Modifier.size(800.dp, 600.dp)) {
				TvScreen(src.route(), {}, {})
			}
		}
		waitUntilExactlyOneExists(hasText("Ch 10"))
		waitUntilExactlyOneExists(hasText("Ch 2"))
		waitUntilExactlyOneExists(hasText("Ch 1"))

		fun assertOrder(first: String, second: String, third: String) {
			val y1 = onNodeWithText(first).getUnclippedBoundsInRoot().top
			val y2 = onNodeWithText(second).getUnclippedBoundsInRoot().top
			val y3 = onNodeWithText(third).getUnclippedBoundsInRoot().top
			assertTrue(y1 < y2 && y2 < y3, "Expected $first ($y1) < $second ($y2) < $third ($y3)")
		}

		assertOrder("Ch 10", "Ch 2", "Ch 1")

		onNodeWithContentDescription("Sort").performClick()
		onNodeWithText("Sort by").assertExists()
		onNodeWithText("Original").assertIsSelected()
		onNodeWithText("Name").assertIsNotSelected()
		onNodeWithText("Reverse").assertIsOff()

		onNodeWithText("Name").performClick()
		waitForIdle()
		onNodeWithText("Name").assertIsSelected()
		assertOrder("Ch 1", "Ch 2", "Ch 10")

		onNodeWithText("Reverse").performClick()
		waitForIdle()
		onNodeWithText("Reverse").assertIsOn()
		assertOrder("Ch 10", "Ch 2", "Ch 1")

		onNodeWithText("Original").performClick()
		waitForIdle()
		assertOrder("Ch 1", "Ch 2", "Ch 10")
	}

	@Test
	fun narrowScreenHidesSortInMenu() = runComposeUiTest {
		val src =
			addSource(
				"sort-narrow",
				"NarrowTV",
				"""
				#EXTM3U
				#EXTINF:-1,Ch 10
				http://example.org/10
				#EXTINF:-1,Ch 2
				http://example.org/2
				""".trimIndent()
			)
		setContent {
			Box(Modifier.size(360.dp, 640.dp)) {
				TvScreen(src.route(), {}, {})
			}
		}
		waitUntilExactlyOneExists(hasText("Ch 10"))
		onNodeWithContentDescription("Sort").assertDoesNotExist()
		onNodeWithContentDescription("Menu").performClick()
		onNodeWithText("Sort").performClick()
		onNodeWithText("Sort by").assertExists()
		onNodeWithText("Name").performClick()
		waitForIdle()
		assertEquals(TvSort.Name, MediaPrefs[src, TvSortBy])
	}

	@Test
	fun repeatedSourceNamesGetSuffix() = runComposeUiTest {
		val first = addSource("same-1", "Same", "#EXTM3U")
		val second = addSource("same-2", "Same", "#EXTM3U")
		val third = addSource("same-3", "Other", "#EXTM3U")
		setContent {
			Box(Modifier.size(800.dp, 600.dp)) {
				TvScreen(TvMediaProvider.route(), {}, {})
			}
		}
		waitUntilExactlyOneExists(hasText("Same"))
		waitUntilExactlyOneExists(hasText("Same (2)"))

		TvMediaProvider.update(first.copy(name = "Other"))
		assertEquals(
			listOf("Other (2)", "Same (2)", "Other"),
			listOf(first, second, third).map { TvMediaProvider.source(it.uid)?.name }
		)
	}

	@Test
	fun formRefusesTakenName() = runComposeUiTest {
		addSource("taken", "Taken", "#EXTM3U")
		setContent {
			Box(Modifier.size(800.dp, 600.dp)) {
				TvScreen(TvRoute.M3uForm(), {}, {})
			}
		}
		val error = "A source with this name already exists"
		onNodeWithText("Playlist URL or file *").performTextInput("http://example.org/Taken")
		onNodeWithText(error).assertExists()
		onNodeWithText("Save").assertIsNotEnabled()

		onNodeWithText("Name").performTextInput("Free")
		onNodeWithText(error).assertDoesNotExist()
		onNodeWithText("Save").assertIsEnabled()

		onNodeWithText("Name").performTextReplacement(" Taken ")
		onNodeWithText(error).assertExists()
		onNodeWithText("Save").assertIsNotEnabled()
	}

	@Test
	fun addedSourceIsShownInLongFilteredList() = runComposeUiTest {
		repeat(30) { addSource("long-$it", "Long $it", "#EXTM3U") }
		TvMediaProvider.added = null
		var route by mutableStateOf<Route>(TvMediaProvider.route())
		setContent {
			val saved = rememberSaveableStateHolder()
			Box(Modifier.size(800.dp, 600.dp)) {
				saved.SaveableStateProvider(route.toString()) { TvScreen(route, { route = it }, {}) }
			}
		}

		fun add(name: String) {
			route = TvRoute.M3uForm()
			waitUntilExactlyOneExists(hasText("Save"))
			onNodeWithText("Playlist URL or file *").performTextReplacement("http://example.org/$name")
			onNodeWithText("Save").performClick()
			added += TvMediaProvider.sources.value.last()
			waitUntilExactlyOneExists(hasText(name))
			onNodeWithText(name).assertIsDisplayed()
		}

		waitUntilExactlyOneExists(hasText("Long 0"))
		add("New")

		onNodeWithContentDescription("Filter").performClick()
		onNode(hasSetTextAction()).performTextInput("Long")
		waitForIdle()
		add("Other")
	}

	@Test
	fun rootScreenHasNoSortAction() = runComposeUiTest {
		setContent {
			Box(Modifier.size(800.dp, 600.dp)) {
				TvScreen(TvMediaProvider.route(), {}, {})
			}
		}
		waitForIdle()
		onNodeWithContentDescription("Sort").assertDoesNotExist()
	}
}
