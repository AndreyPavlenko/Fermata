package me.aap.fermata.app

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class DockMode { Hidden, Bar, Bottom, End }

/** Placement of the dock panel in a [width] x [height] window; only an [expandable] panel goes large. */
fun dockMode(width: Dp, height: Dp, visible: Boolean, expandable: Boolean) = when {
	!visible -> DockMode.Hidden
	!expandable -> DockMode.Bar
	width > height -> if (width >= 680.dp) DockMode.End else DockMode.Bar
	height >= 456.dp -> DockMode.Bottom
	else -> DockMode.Bar
}
