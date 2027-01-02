package me.aap.fermata.auto.addons.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cached
import androidx.compose.material.icons.rounded.DirectionsBoat
import androidx.compose.material.icons.rounded.DirectionsRailway
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.ForkLeft
import androidx.compose.material.icons.rounded.ForkRight
import androidx.compose.material.icons.rounded.Merge
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Straight
import androidx.compose.material.icons.rounded.TurnLeft
import androidx.compose.material.icons.rounded.TurnRight
import androidx.compose.material.icons.rounded.TurnSharpLeft
import androidx.compose.material.icons.rounded.TurnSharpRight
import androidx.compose.material.icons.rounded.TurnSlightLeft
import androidx.compose.material.icons.rounded.TurnSlightRight
import androidx.compose.material.icons.rounded.UTurnLeft
import androidx.compose.material.icons.rounded.UTurnRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.aap.fermata.ui.theme.tnum

/**
 * Looks like the card of Google Maps. At [x] and [y] percent of the free space, below the speed camera alert if
 * [alert] is shown: it may be as wide as the screen. The [chip] is small, with only the maneuver and the distance.
 */
@Composable
internal fun NavOverlay(hint: NavHint?, chip: Boolean, alert: Boolean, x: Int, y: Int) {
	if (hint == null) return
	val type = MaterialTheme.typography
	// The height of SpeedCamOverlay: 8 dp margin, 12 dp paddings, up to four lines of 84 sp, and an 8 dp gap.
	val top = if (alert) with(LocalDensity.current) { 40.dp + 84.sp.toDp().coerceAtLeast(56.dp) } else 8.dp
	Box(
		Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp, top, 8.dp, 8.dp),
		BiasAlignment(x / 50f - 1, y / 50f - 1)
	) {
		if (chip) return@Box Chip(hint)
		// Not a Card, which takes the touches of what is below.
		Row(
			Modifier
				.widthIn(max = 300.dp)
				.shadow(4.dp, MaterialTheme.shapes.medium)
				.background(CardColor)
				.padding(4.dp)
				.semantics(mergeDescendants = true) {},
			Arrangement.spacedBy(4.dp),
			Alignment.CenterVertically
		) {
			Box(contentAlignment = Alignment.TopCenter) {
				if (hint.rerouting) {
					Icon(Icons.Rounded.Cached, "Rerouting", Modifier.size(64.dp), Color.White)
					Icon(Icons.Rounded.Navigation, null, Modifier.align(Alignment.Center).size(28.dp), Color.White)
					return@Box
				}
				Icon(maneuverIcon(hint.maneuver), null, Modifier.size(64.dp), Color.White)
				if (hint.exit > 0 && hint.maneuver in ROUNDABOUT) {
					// Centered in the ring.
					Text(
						hint.exit.toString(),
						Modifier.height(53.dp).wrapContentHeight(),
						Color.White,
						style = type.titleLarge,
						fontWeight = FontWeight.Bold
					)
				}
			}
			if (hint.rerouting) return@Row
			Column(Modifier.padding(top = 4.dp, end = 12.dp, bottom = 4.dp)) {
				hint.distance?.let {
					Text(
						it,
						color = Color.White,
						style = type.headlineLarge.tnum.copy(textDirection = TextDirection.Content),
						overflow = TextOverflow.Ellipsis,
						maxLines = 1
					)
				}
				hint.road?.let {
					Text(
						it,
						color = Color.White,
						style = type.titleLarge,
						overflow = TextOverflow.Ellipsis,
						maxLines = 2
					)
				}
			}
		}
	}
}

/** Between the maneuvers: the next one and its distance, in a line. */
@Composable
private fun Chip(hint: NavHint) = Row(
	Modifier
		.shadow(4.dp, MaterialTheme.shapes.medium)
		.background(CardColor)
		.padding(8.dp)
		.semantics(mergeDescendants = true) {},
	Arrangement.spacedBy(8.dp),
	Alignment.CenterVertically
) {
	Icon(maneuverIcon(hint.maneuver), null, Modifier.size(28.dp), Color.White)
	hint.distance?.let {
		Text(
			it,
			color = Color.White,
			style = MaterialTheme.typography.titleLarge.tnum.copy(textDirection = TextDirection.Content),
			maxLines = 1
		)
	}
}

/** Of Google Maps, in any theme. */
private val CardColor = Color(0xFF006D6F)

/** `androidx.car.app.navigation.model.Maneuver.TYPE_DEPART`. */
internal const val DEPART = 1

/** `TYPE_ROUNDABOUT_*`. */
private val ROUNDABOUT = 30..35

/** An arrow with a dashed tail, as in Google Maps. */
private val DepartIcon =
	ImageVector
		.Builder("Depart", 24.dp, 24.dp, 24f, 24f)
		.path(stroke = SolidColor(Color.Black), strokeLineWidth = 2.5f, strokeLineCap = StrokeCap.Round) {
			moveTo(7f, 9f)
			lineTo(12f, 4f)
			lineTo(17f, 9f)
		}.path(stroke = SolidColor(Color.Black), strokeLineWidth = 2.5f) {
			moveTo(12f, 4f)
			verticalLineTo(14f)
			moveTo(12f, 15.5f)
			verticalLineTo(17.5f)
			moveTo(12f, 19f)
			verticalLineTo(21f)
		}.build()

/** The Material ones point to an exit on one side, which may be the wrong one. This has room for the exit number. */
private val RoundaboutIcon =
	ImageVector
		.Builder("Roundabout", 24.dp, 24.dp, 24f, 24f)
		.path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f) {
			moveTo(12f, 23f)
			verticalLineTo(18f)
			arcToRelative(8f, 8f, 0f, true, true, 0f, -16f)
			arcToRelative(8f, 8f, 0f, true, true, 0f, 16f)
			moveTo(1f, 10f)
			horizontalLineTo(4f)
			moveTo(20f, 10f)
			horizontalLineTo(23f)
		}.build()

/**
 * Of `androidx.car.app.navigation.model.Maneuver.TYPE_*`. Ramps are slight turns: the Material ramp icons look like a
 * merge from the opposite side.
 */
internal fun maneuverIcon(type: Int): ImageVector = when (type) {
	DEPART -> DepartIcon
	2, 36 -> Icons.Rounded.Straight
	3, 5, 13, 15, 21, 23 -> Icons.Rounded.TurnSlightLeft
	4, 6, 14, 16, 22, 24 -> Icons.Rounded.TurnSlightRight
	7 -> Icons.Rounded.TurnLeft
	8 -> Icons.Rounded.TurnRight
	9, 17 -> Icons.Rounded.TurnSharpLeft
	10, 18 -> Icons.Rounded.TurnSharpRight
	11, 19 -> Icons.Rounded.UTurnLeft
	12, 20 -> Icons.Rounded.UTurnRight
	25 -> Icons.Rounded.ForkLeft
	26 -> Icons.Rounded.ForkRight
	27, 28, 29 -> Icons.Rounded.Merge
	in ROUNDABOUT -> RoundaboutIcon
	37 -> Icons.Rounded.DirectionsBoat
	38 -> Icons.Rounded.DirectionsRailway
	in 39..42 -> Icons.Rounded.Flag
	else -> Icons.Rounded.Navigation
}
