package me.aap.fermata.ui.controls

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.playback.Timeline
import me.aap.fermata.player.SubCue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.test.testPlaybackService
import me.aap.fermata.ui.component.MediaSelection
import me.aap.fermata.ui.component.PagedList
import me.aap.fermata.ui.component.isXmlIcon

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class ControlsLogicTest {
	private class Provider(val meta: Map<String, MediaMeta>) : MediaProvider {
		override val name = "Album"
		override val scheme = "t"

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String): Media? = null

		override suspend fun meta(m: Media) = meta[m.name]
	}

	private class Track(override val name: String, override val parent: Browsable) : Playable {
		override suspend fun url() = ""
	}

	private fun meta(subtitle: String? = null, artist: String? = null, album: String? = null, title: String? = null) =
		MediaMeta(title, artist, album, 0L, null, false, subtitle)

	private lateinit var service: PlaybackService

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
		service = testPlaybackService()
	}

	@AfterTest
	fun tearDown() {
		service.release()
		Dispatchers.resetMain()
	}

	@Test
	fun formatTimeSwitchesToHours() {
		assertEquals("0:00", formatTime(999))
		assertEquals("1:05", formatTime(65_000))
		assertEquals("59:59", formatTime(3_599_000))
		assertEquals("1:00:01", formatTime(3_601_000))
	}

	@Test
	fun archiveSeekDebouncesBurstIntoLastTarget() = runTest {
		val seeks = mutableListOf<Long>()
		val seek = ArchiveSeek(backgroundScope, seeks::add)
		seek.set(1_000)
		advanceTimeBy(500)
		seek.set(2_000)
		advanceTimeBy(699)
		runCurrent()
		assertEquals(emptyList(), seeks)
		assertEquals(2_000L, seek.target)
		advanceTimeBy(2)
		runCurrent()
		assertEquals(listOf(2_000L), seeks)
		assertNull(seek.target)
	}

	@Test
	fun archiveSeekStepsFromPendingTarget() = runTest {
		val seeks = mutableListOf<Long>()
		val seek = ArchiveSeek(backgroundScope, seeks::add)
		val tl = Timeline(0L, 100_000L, "", 50_000L, 0L, 1f, running = false, live = false)
		seek.step(tl, 10_000)
		seek.step(tl, 10_000)
		assertEquals(70_000L, seek.position(tl))
	}

	@Test
	fun pagedListLoadsPagesOnceAndEvictsEldest() = runTest {
		val loads = mutableListOf<Int>()
		val list =
			PagedList(1_000) { offset, limit ->
				loads += offset
				List(limit) { offset + it }
			}
		assertEquals(150, list.get(150))
		assertEquals(199, list.get(199))
		assertEquals(listOf(100), loads)
		(0..5).forEach { list.get(it * PagedList.PAGE) }
		list.get(0) // the least recently used page was evicted
		assertEquals(listOf(100, 0, 200, 300, 400, 500, 0), loads)
		assertNull(PagedList(1) { _, _ -> listOf("a") }.get(1))
	}

	@Test
	fun mediaSelectionMatchesById() {
		val p = Provider(emptyMap())
		val a = Track("a", p)
		val sel = MediaSelection({})
		assertFalse(sel.active)
		sel.select(a)
		sel.select(Track("a", p))
		assertEquals(1, sel.items.size)
		sel.toggle(Track("b", p))
		assertTrue(Track("b", p) in sel)
		sel.toggle(Track("a", p))
		assertFalse(a in sel)
		sel.clear()
		assertFalse(sel.active)
	}

	@Test
	fun isXmlIconSkipsBomAndWhitespace() {
		assertTrue(isXmlIcon(" \n<vector/>".encodeToByteArray()))
		assertFalse(isXmlIcon(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte())))
		assertFalse(isXmlIcon(ByteArray(0)))
	}

	@Test
	fun trackInfoFallsBackOnBlankSubtitle() = runComposeUiTest {
		val p =
			Provider(
				mapOf(
					"blank" to meta(subtitle = "", artist = "Artist", album = " "),
					"sub" to meta(subtitle = "Sub", artist = "Artist", title = "Title"),
					"none" to meta(subtitle = " ", title = "None")
				)
			)
		val tracks = p.meta.keys.map { Track(it, p) }
		val infos = mutableMapOf<String, TrackInfo>()
		setContent { tracks.forEach { infos[it.name] = trackInfo(it) } }
		waitUntil {
			infos["blank"]?.subtitle == "Artist" && infos["sub"]?.title == "Title" && infos["none"]?.title == "None"
		}
		assertEquals("blank", infos.getValue("blank").title)
		assertEquals("Sub", infos.getValue("sub").subtitle)
		assertEquals("Album", infos.getValue("none").subtitle)
	}

	@Test
	fun subtitlesShownOnlyForRegisteredList() = runComposeUiTest {
		val np = NowPlaying(service, mutableStateOf(null), mutableStateOf(false), mutableStateOf(false))
		val shown = mutableMapOf<String?, Boolean>()
		setContent {
			CompositionLocalProvider(LocalNowPlaying provides np) {
				listOf("a", "b", null).forEach { shown[it] = subtitlesShown(it) }
			}
		}
		assertEquals(mapOf("a" to false, "b" to false, null to false), shown.toMap())
		np.subtitleLists += "a"
		waitForIdle()
		assertEquals(mapOf("a" to true, "b" to false, null to false), shown.toMap())
	}

	@Test
	fun pairCuesAlignsOverlapsAndFindsActiveRow() {
		val a = listOf(SubCue(0, 0, 1000, "intro"), SubCue(0, 2000, 4000, "hello"), SubCue(0, 5000, 7000, "end"))
		val b = listOf(SubCue(1, 2100, 3900, "hallo"), SubCue(1, 4100, 4800, "gap"), SubCue(1, 5000, 6500, "ende"))
		val rows = pairCues(a, b)
		assertEquals(
			listOf("intro" to null, "hello" to "hallo", null to "gap", "end" to "ende"),
			rows.map { it.first?.text to it.second?.text }
		)
		assertEquals(0, rows.activeRowAt(500))
		assertEquals(-1, rows.activeRowAt(1500))
		assertEquals(1, rows.activeRowAt(2050))
		assertEquals(2, rows.activeRowAt(4500))
		assertEquals(3, rows.activeRowAt(6800))
		assertEquals(-1, rows.activeRowAt(7000))
	}
}
