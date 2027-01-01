package me.aap.fermata.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

typealias SurfaceContent = @Composable (Player, Modifier, (() -> Unit)?, (() -> Unit)?, ((Float) -> Unit)?) -> Unit

@Composable
fun VideoSurface(
	surfaceContent: SurfaceContent,
	player: Player,
	modifier: Modifier = Modifier,
	onClick: (() -> Unit)? = null,
	onDoubleClick: (() -> Unit)? = null,
	onScroll: ((delta: Float) -> Unit)? = null
) = surfaceContent(player, modifier, onClick, onDoubleClick, onScroll)
