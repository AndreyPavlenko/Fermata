package me.aap.fermata.ui.component

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.service.MediaProgram
import me.aap.fermata.core.util.formatLocal
import me.aap.fermata.media.Archived
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.media.Segment
import me.aap.fermata.media.Span
import me.aap.fermata.nav.BackHandlers
import me.aap.fermata.nav.LocalBackHandlers
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.ui.controls.TrackInfo
import me.aap.fermata.ui.controls.trackInfo

@OptIn(ExperimentalTestApi::class)
class MediaRowUiTest {
	private object Root : MediaProvider {
		override val name = "root"
		override val scheme = "t"

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String): Media? = null

		private val now = Clock.System.now().toEpochMilliseconds()
		val program = MediaProgram(now - 1_800_000L, now + 900_000L, "News")

		override suspend fun meta(m: Media) = when (m.name) {
			"Match" -> MediaMeta("Match", null, null, 0L, null, true, "Src / Sports / Arena · 20:50 - 23:00")

			"Arte" -> MediaMeta("Arte", null, null, 0L, null, true, program = program)

			"Tagged" -> MediaMeta(
				"Tagged",
				"Primary Artist; Feat One; Feat Two",
				"Big Album",
				180_000L,
				null,
				false,
				"Primary Artist, Feat One, Feat Two · Big Album · 03:00"
			)

			"Split" -> MediaMeta("Split", "Main; Feat", "Stop; Go", 180_000L, null, false)

			else -> MediaMeta(null, null, null, 324_000L, null, false)
		}
	}

	private object Track : Playable {
		override val name = "song.flac"
		override val parent: Browsable = Root

		override suspend fun url() = ""
	}

	private val program = Root.program

	private val channel =
		object : Archived {
			override val name = "Arte"
			override val parent: Browsable = Root
			override val live = true

			override suspend fun url() = ""

			override suspend fun archiveWindow() = 0L

			override suspend fun program(time: Long): Span? = null

			override suspend fun archive(start: Long) = Segment("", start, start)
		}

	@BeforeTest
	fun setUp() = installTestPlatform()

	private fun ComposeUiTest.titleWeight(): FontWeight? {
		waitForIdle()
		val layout = mutableListOf<TextLayoutResult>()
		check(
			onNodeWithText("song.flac", useUnmergedTree = true)
				.fetchSemanticsNode()
				.config[SemanticsActions.GetTextLayoutResult]
				.action!!(layout)
		)
		return layout
			.single()
			.layoutInput.style.fontWeight
	}

	@Test
	fun playingTitleIsBold() = runComposeUiTest {
		setContent { MediaRow(Track, false, {}, playing = true) }
		assertEquals(FontWeight.Bold, titleWeight())
	}

	@Test
	fun idleTitleIsNotBold() = runComposeUiTest {
		setContent { MediaRow(Track, false, {}) }
		assertNotEquals(FontWeight.Bold, titleWeight())
	}

	@Test
	fun wideRowShowsDurationWithoutCodec() = runComposeUiTest {
		setContent { MediaRow(Track, false, {}, wide = true) }
		waitUntilExactlyOneExists(hasText("05:24"))
		onNodeWithText("FLAC").assertDoesNotExist()
	}

	@Test
	fun narrowRowHidesDuration() = runComposeUiTest {
		setContent { MediaRow(Track, false, {}) }
		waitForIdle()
		onNodeWithText("05:24").assertDoesNotExist()
	}

	@Test
	fun mediaCountFormatsItems() = runComposeUiTest {
		setContent { Text(mediaCount(listOf(Root, Track))!!) }
		waitUntilExactlyOneExists(hasText("2 items"))
	}

	@Test
	fun liveChannelShowsBadgeProgramRangeAndProgress() = runComposeUiTest {
		setContent { MediaRow(channel, false, {}, wide = true) }
		val range = "${formatLocal(program.start, "HH:mm")} – ${formatLocal(program.end, "HH:mm")}"
		waitUntilExactlyOneExists(hasText(range))
		onNodeWithText("LIVE").assertExists()
		onNodeWithText("News · ").assertExists()
		onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertExists()
		// Live media have no codec nor duration.
		onNodeWithText("05:24").assertDoesNotExist()
	}

	@Test
	fun liveProgramResultShowsSubtitleInsteadOfDuplicatingTitle() = runComposeUiTest {
		val found =
			object : Playable {
				override val name = "Match"
				override val parent: Browsable = Root
				override val live = true

				override suspend fun url() = ""
			}
		setContent { MediaRow(found, false, {}, wide = true) }
		waitUntilExactlyOneExists(hasText("Src / Sports / Arena · 20:50 - 23:00"))
		onAllNodesWithText("Match").assertCountEquals(1)
		onNodeWithText("LIVE").assertExists()
	}

	@Test
	fun folderRowShowsOverflowMenuButtonAndOpensItemMenu() = runComposeUiTest {
		val sub =
			object : Browsable {
				override val name = "Albums"
				override val parent: Browsable = Root

				override suspend fun children() = emptyList<Media>()
			}
		val selection = MediaSelection({})
		setContent { MediaList(Root, {}, children = Result.success(listOf(sub)), selection = selection) }
		waitUntilExactlyOneExists(hasText("Albums"))
		onNodeWithContentDescription("More options").assertExists().performClick()
		onNodeWithText("Add to playlist").assertExists()
	}

	@Test
	fun checkboxTogglesSelection() = runComposeUiTest {
		val selection = MediaSelection({})
		selection.select(Track)
		setContent { MediaList(Root, {}, Modifier.testTag("list"), Result.success(listOf(Track)), selection = selection) }
		val y = onNodeWithText("song.flac", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center.y
		onNodeWithTag("list").performTouchInput { click(Offset(right - 40f, y)) }
		runOnIdle { assertFalse(selection.active) }
	}

	@Test
	fun backCancelsSelectionBeforeLeaving() = runComposeUiTest {
		val handlers = BackHandlers()
		val selection = MediaSelection({})
		selection.select(Track)
		setContent {
			CompositionLocalProvider(LocalBackHandlers provides handlers) {
				if (selection.active) AddToPlaylistBar(selection)
			}
		}
		runOnIdle { assertTrue(handlers.handle()) }
		runOnIdle {
			assertFalse(selection.active)
			assertFalse(handlers.handle())
		}
	}

	private class Item(override val name: String, override val title: String = name) : Playable {
		override val parent: Browsable = Root

		override suspend fun url() = ""
	}

	/** The name of a playlist entry is an id. */
	@Test
	fun titleIsShownWithoutMetaTitle() = runComposeUiTest {
		var info: TrackInfo? = null
		setContent {
			val item = remember { Item("file://media/normal.mp4", "normal.mp4") }
			info = trackInfo(item)
			MediaRow(item, false, {})
		}
		waitForIdle()
		onNodeWithText("normal.mp4").assertExists()
		assertEquals("normal.mp4", info?.title)
	}

	@Test
	fun albumWithSemicolonIsNotTruncated() = runComposeUiTest {
		setContent { MediaRow(Item("Split"), false, {}) }
		waitUntilExactlyOneExists(hasText("Main · Stop; Go · 03:00"))
	}

	@Test
	fun scrollbarDragReachesBothEnds() = runComposeUiTest {
		val items = List(100) { Item("Item $it") }
		setContent { MediaList(Root, {}, Modifier.testTag("list"), Result.success(items)) }
		waitUntilExactlyOneExists(hasText("Item 0"))
		onNodeWithTag("list").performMouseInput {
			moveTo(Offset(right - 4f, 10f))
			press()
			moveTo(Offset(right - 4f, bottom - 1f))
		}
		waitUntilExactlyOneExists(hasText("Item 99"))
		onNodeWithText("Item 99").assertIsDisplayed()
		onNodeWithTag("list").performMouseInput {
			moveTo(Offset(right - 4f, 10f))
			release()
		}
		waitUntilExactlyOneExists(hasText("Item 0"))
	}

	@Test
	fun newParentInstanceKeepsChildrenWhileReloading() = runComposeUiTest {
		val gate = CompletableDeferred<Unit>()

		class Dir(private val child: String, private val ready: suspend () -> Unit = {}) : Browsable {
			override val name = "dir"
			override val parent: Browsable = Root

			override suspend fun children(): List<Media> {
				ready()
				return listOf(Item(child))
			}
		}
		var dir by mutableStateOf(Dir("Old"))
		setContent { Text(rememberChildren(dir)?.getOrNull()?.single()?.name ?: "Loading") }
		waitUntilExactlyOneExists(hasText("Old"))
		dir = Dir("New") { gate.await() }
		waitForIdle()
		onNodeWithText("Old").assertExists()
		gate.complete(Unit)
		waitUntilExactlyOneExists(hasText("New"))
	}

	@Test
	fun carModePrioritizesPrimaryArtistWithBodyMedium() = runComposeUiTest {
		val fakeCarKeyboard =
			object : SoftwareKeyboardController {
				override fun show() {}

				override fun hide() {}
			}
		var expectedSize = TextUnit.Unspecified
		setContent {
			expectedSize = MaterialTheme.typography.bodyMedium.fontSize
			CompositionLocalProvider(LocalCarKeyboard provides fakeCarKeyboard) {
				MediaRow(Item("Tagged"), false, {})
			}
		}
		waitUntilExactlyOneExists(hasText("Primary Artist"))
		onNodeWithText("Big Album", substring = true).assertDoesNotExist()
		val layout = mutableListOf<TextLayoutResult>()
		check(
			onNodeWithText("Primary Artist", useUnmergedTree = true)
				.fetchSemanticsNode()
				.config[SemanticsActions.GetTextLayoutResult]
				.action!!(layout)
		)
		assertEquals(expectedSize, layout.single().layoutInput.style.fontSize)
	}
}
