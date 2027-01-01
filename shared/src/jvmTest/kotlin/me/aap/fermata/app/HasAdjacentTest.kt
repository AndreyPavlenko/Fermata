package me.aap.fermata.app

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class)
class HasAdjacentTest {
	private class Track(override val name: String, override val parent: Browsable) : Playable {
		override suspend fun url() = ""
	}

	private object Root : MediaProvider {
		override val name = "root"
		override val scheme = "adjacent"
		var tracks = listOf("a", "b").map { Track(it, this) }

		override suspend fun children() = tracks

		override suspend fun get(id: String): Media? = null

		override suspend fun meta(m: Media) = null
	}

	@Test
	fun followsReorderedList() = runComposeUiTest {
		installTestPlatform()
		val last = Root.tracks.last()
		var prev = false
		var next = false
		setContent {
			prev = rememberHasAdjacent(last, false).value
			next = rememberHasAdjacent(last, true).value
		}
		runOnIdle {
			assertTrue(prev)
			assertFalse(next)
			Root.tracks = Root.tracks.reversed()
			MediaLib.changed()
		}
		runOnIdle {
			assertFalse(prev)
			assertTrue(next)
		}
	}
}
