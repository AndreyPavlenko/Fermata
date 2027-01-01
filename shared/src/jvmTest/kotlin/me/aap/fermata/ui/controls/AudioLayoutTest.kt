package me.aap.fermata.ui.controls

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.aap.fermata.addon.DockState.Side

class AudioLayoutTest {
	@Test
	fun portrait() {
		audioMetrics(400.dp, 800.dp, Side.Bottom, false).run {
			assertEquals(AudioForm.Morph, form)
			assertEquals(Dp.Unspecified, width)
			assertEquals(160.dp, cover)
			assertEquals(392.dp, height)
			assertEquals(2, titleLines)
			assertEquals(DpSize(96.dp, 72.dp), play)
			assertEquals(1, barButtons)
		}
		assertEquals(124.dp, audioMetrics(400.dp, 560.dp, Side.Bottom, false).cover)
		audioMetrics(320.dp, 480.dp, Side.Bottom, false).run {
			assertEquals(72.dp, cover)
			assertEquals(1, titleLines)
			assertEquals(DpSize(72.dp, 72.dp), play)
			assertEquals(0, barButtons)
		}
	}

	@Test
	fun landscape() {
		audioMetrics(1280.dp, 800.dp, Side.End, false).run {
			assertEquals(AudioForm.Stacked, form)
			assertEquals(480.dp, width)
			assertEquals(432.dp, cover)
		}
		audioMetrics(1000.dp, 480.dp, Side.End, false).run {
			assertEquals(AudioForm.Morph, form)
			assertEquals(400.dp, width)
			assertEquals(160.dp, cover)
		}
		audioMetrics(1600.dp, 340.dp, Side.End, false).run {
			assertEquals(AudioForm.Columns, form)
			assertEquals(640.dp, width)
			assertEquals(308.dp, cover)
			assertEquals(true, seekButtons)
		}
		// The cover leaves exactly the full transport row: 80 + 4 * 48 dp.
		audioMetrics(1080.dp, 344.dp, Side.End, false).run {
			assertEquals(540.dp, width)
			assertEquals(220.dp, cover)
			assertEquals(true, seekButtons)
			assertEquals(64.dp, transport)
		}
		// No room for the cover, nor for the ±10s buttons: 112 + 4 * 76 > 368 dp.
		audioMetrics(800.dp, 340.dp, Side.End, true).run {
			assertEquals(AudioForm.Columns, form)
			assertEquals(400.dp, width)
			assertEquals(0.dp, cover)
			assertEquals(false, seekButtons)
			assertEquals(DpSize(112.dp, 88.dp), play)
			assertEquals(96.dp, transport)
		}
	}

	@Test
	fun bar() {
		audioMetrics(800.dp, 400.dp, null, true).run {
			assertEquals(AudioForm.Morph, form)
			assertEquals(92.dp, bar)
			assertEquals(72.dp, barCover)
			assertEquals(76, barButton)
			assertEquals(2, barButtons)
		}
	}

	@Test
	fun transportFitsPanelWidth() {
		listOf(
			Triple(800.dp, 600.dp, Side.End to false),
			Triple(1280.dp, 800.dp, Side.End to false),
			Triple(320.dp, 640.dp, Side.Bottom to false),
			Triple(384.dp, 854.dp, Side.Bottom to false),
			Triple(800.dp, 480.dp, Side.End to true),
			Triple(1280.dp, 480.dp, Side.End to true)
		).forEach { (w, h, opts) ->
			val (side, car) = opts
			val m = audioMetrics(w, h, side, car)
			val panelW = if (m.width.isSpecified) m.width else w
			val overhead = if (m.form == AudioForm.Stacked) 48.dp else 16.dp
			val buttons = if (m.seekButtons) 4 else 2
			val needed = m.play.width + (m.button * buttons).dp
			assertTrue(needed <= panelW - overhead, "$w x $h ($side, car=$car): $needed > ${panelW - overhead}")
		}
	}
}
