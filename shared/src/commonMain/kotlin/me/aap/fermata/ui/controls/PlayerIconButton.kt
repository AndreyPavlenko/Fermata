package me.aap.fermata.ui.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Click, and seek by [step] every 250 ms from [position] while long pressed. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.repeatableSeek(
	position: () -> Long,
	step: Long,
	maxPosition: Long,
	onClick: () -> Unit,
	onSeek: (Long) -> Unit,
	interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
	indication: Indication? = LocalIndication.current,
	onLongClickLabel: String? = null
): Modifier {
	val scope = rememberCoroutineScope()
	val currentPosition by rememberUpdatedState(position)
	val currentMax by rememberUpdatedState(maxPosition)
	val currentSeek by rememberUpdatedState(onSeek)
	var repeat: Job? by remember { mutableStateOf(null) }
	LaunchedEffect(interactionSource) {
		interactionSource.interactions.collect {
			if (it is PressInteraction.Release || it is PressInteraction.Cancel) {
				repeat?.cancel()
				repeat = null
			}
		}
	}
	DisposableEffect(interactionSource) { onDispose { repeat?.cancel() } }
	return combinedClickable(
		interactionSource = interactionSource,
		indication = indication,
		role = Role.Button,
		onClick = onClick,
		onLongClickLabel = onLongClickLabel,
		onLongClick = {
			repeat?.cancel()
			val start = currentPosition()
			repeat =
				scope.launch {
					var target = start
					while (true) {
						val next =
							if (step < 0) {
								(target + step).coerceAtLeast(0L)
							} else if (target >= currentMax - step) {
								currentMax
							} else {
								target + step
							}
						if (next == target) break
						target = next
						currentSeek(target)
						delay(250)
					}
				}
		}
	)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlayerIconButton(
	size: Int,
	onClick: () -> Unit,
	onLongClick: () -> Unit,
	seekPosition: () -> Long = { 0L },
	seekStep: Long = 0L,
	maxPosition: Long = Long.MAX_VALUE,
	onSeek: (Long) -> Unit = {},
	shape: Shape = CircleShape,
	containerColor: Color = Color.Transparent,
	modifier: Modifier = Modifier,
	onLongClickLabel: String? = null,
	content: @Composable () -> Unit
) {
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val isPressed by interactionSource.collectIsPressedAsState()

	// Press and hover are drawn by the background below, the ripple draws only the focus ring.
	val focus =
		ripple(
			focusRingShape = shape,
			enablePressIndication = false,
			enableHoverIndication = false,
			enableDragIndication = false
		)

	// M3 state layer: content color over the container, 10% pressed, 8% hovered.
	val layer =
		when {
			isPressed -> 0.10f
			isHovered -> 0.08f
			else -> 0f
		}
	val bg =
		if (layer ==
			0f
		) {
			containerColor
		} else {
			contentColorFor(containerColor).copy(alpha = layer).compositeOver(containerColor)
		}
	// Filled buttons shrink a bit while pressed.
	val scale by animateFloatAsState(if (isPressed && containerColor != Color.Transparent) 0.94f else 1f, label = "press")

	Box(
		modifier =
			modifier
				.graphicsLayer {
					scaleX = scale
					scaleY = scale
				}.size(size.dp)
				.clip(shape)
				.then(if (bg != Color.Transparent) Modifier.background(bg) else Modifier)
				.hoverable(interactionSource)
				.then(
					if (seekStep != 0L) {
						Modifier.repeatableSeek(
							seekPosition,
							seekStep,
							maxPosition,
							onClick,
							onSeek,
							interactionSource,
							focus,
							onLongClickLabel
						)
					} else {
						Modifier.combinedClickable(
							interactionSource = interactionSource,
							indication = focus,
							role = Role.Button,
							onClick = onClick,
							onLongClickLabel = onLongClickLabel,
							onLongClick = onLongClick
						)
					}
				),
		contentAlignment = Alignment.Center
	) {
		content()
	}
}
