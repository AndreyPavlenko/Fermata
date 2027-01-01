package me.aap.fermata.ui.controls

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.min
import me.aap.fermata.addon.DockState

internal enum class AudioForm {
	/** The bar, or the bar morphing into the large portrait panel. */
	Morph,

	/** Landscape, tall: centered cover over the controls. */
	Stacked,

	/** Landscape, short (phone, car): cover column and controls column. */
	Columns
}

/** Sizes of the [AudioControlPanel]; [width] is [Dp.Unspecified] for the full width. */
@Immutable
internal data class AudioMetrics(
	val form: AudioForm,
	val width: Dp,
	/** The large cover, 0 = none. */
	val cover: Dp,
	val titleLines: Int,
	val play: DpSize,
	/** Prev, next, ±10s, dp. */
	val button: Int,
	val seekButtons: Boolean,
	val transport: Dp,
	/** The large panel without the insets, [form] [AudioForm.Morph] only. */
	val height: Dp,
	/** The bar height, or the mini panel width on the end side. */
	val bar: Dp,
	val barCover: Dp,
	/** Bar buttons, dp. */
	val barButton: Int,
	/** 0: play; 1: and prev, next; 2: and ±10s, time. */
	val barButtons: Int
)

/** The vertical spacing of the large portrait panel. */
internal object AudioGaps {
	val handle = 20.dp
	val cover = 16.dp
	val seek = 48.dp
	val small = 4.dp
	val actions = 48.dp
	val bottom = 12.dp
	val pad = 20.dp
	val barPad = 12.dp
	val progress = 12.dp
}

/**
 * The [AudioControlPanel] layout in a [width] x [height] window: the bar if [side] is null, else the large panel
 * (portrait if [DockState.Side.Bottom]). [car] enlarges the touch targets.
 */
internal fun audioMetrics(width: Dp, height: Dp, side: DockState.Side?, car: Boolean): AudioMetrics {
	val button = if (car) 76 else 56
	val play =
		if (car) {
			DpSize(112.dp, 88.dp)
		} else if (width < 360.dp) {
			DpSize(72.dp, 72.dp)
		} else {
			DpSize(96.dp, 72.dp)
		}
	val transport = max(80.dp, play.height + 8.dp)
	val fixed = AudioGaps.run { handle + cover + seek + small + transport + small + actions + bottom }
	val bar = if (car) 92.dp else 76.dp
	val barCover = if (car) 72.dp else 48.dp
	val barButton = if (car) 76 else 48
	val barButtons =
		when {
			width < 360.dp -> 0
			width < 600.dp -> 1
			else -> 2
		}
	val morph = { w: Dp, c: Dp, form: AudioForm ->
		val panelW = if (w.isSpecified) w else width
		val compact = !car && panelW < 360.dp
		val b = if (compact) 48 else button
		val p = if (compact) DpSize(72.dp, 72.dp) else play
		// Stacked uses 24 dp padding on each side; Morph places prev/next 8 dp from play with no horizontal pad.
		val overhead = if (form == AudioForm.Stacked) 48.dp else 16.dp
		AudioMetrics(
			form,
			w,
			c,
			if (form == AudioForm.Stacked || c >= 96.dp) 2 else 1,
			p,
			b,
			panelW - overhead >= p.width + (b * 4).dp,
			transport,
			fixed + c,
			bar,
			barCover,
			barButton,
			barButtons
		)
	}
	if (side != DockState.Side.End) {
		val c = (height - max(204.dp, height * 0.3f) - fixed).coerceAtMost(min(168.dp, width * 0.4f)).coerceAtLeast(72.dp)
		return morph(Dp.Unspecified, c, AudioForm.Morph)
	}
	// The list keeps at least 360 dp.
	val maxPanel = width - 360.dp
	if (height >= 360.dp) {
		val w = (width * 0.4f).coerceIn(320.dp, 480.dp).coerceAtMost(maxPanel)
		return if (height >= 560.dp) {
			morph(w, min(w - 48.dp, height - 312.dp), AudioForm.Stacked)
		} else {
			morph(w, (height - 252.dp).coerceIn(72.dp, 160.dp), AudioForm.Morph)
		}
	}
	val w = (width * 0.5f).coerceIn(400.dp, 640.dp).coerceAtMost(maxPanel)
	val p = if (car) play else DpSize(80.dp, 56.dp)
	val b = if (car) button else 48
	// Panel.Columns: 16 dp padding and gap; the cover takes what the full transport row leaves.
	val inner = w - 32.dp
	val transportW = p.width + (b * 4).dp
	val c = min(height - 32.dp, inner - 16.dp - transportW)
	val cover = if (c < 96.dp) 0.dp else c
	val column = if (cover == 0.dp) inner else inner - 16.dp - cover
	return AudioMetrics(
		AudioForm.Columns,
		w,
		cover,
		1,
		p,
		b,
		column >= transportW,
		p.height + 8.dp,
		0.dp,
		bar,
		barCover,
		barButton,
		barButtons
	)
}
