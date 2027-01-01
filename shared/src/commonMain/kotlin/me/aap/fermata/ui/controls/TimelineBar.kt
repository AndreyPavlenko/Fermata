package me.aap.fermata.ui.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.formatLocal
import me.aap.fermata.playback.Timeline
import me.aap.fermata.ui.theme.tnum

/** Accumulates archive seeks and performs the last one after [DELAY] ms idle, so a burst causes one reopen. */
@Stable
class ArchiveSeek internal constructor(private val scope: CoroutineScope, private val seek: (Long) -> Unit) {
	var target by mutableStateOf<Long?>(null)
		private set
	private var job: Job? = null

	fun position(t: Timeline) = target ?: t.position()

	fun step(t: Timeline, delta: Long) = set(position(t) + delta)

	fun set(time: Long) {
		target = time
		job?.cancel()
		job =
			scope.launch {
				delay(DELAY.milliseconds)
				seek(time)
				target = null
			}
	}

	private companion object {
		const val DELAY = 700L
	}
}

@Composable
fun rememberArchiveSeek(seekTime: (Long) -> Unit): ArchiveSeek {
	val scope = rememberCoroutineScope()
	val seek by rememberUpdatedState(seekTime)
	return remember(scope) { ArchiveSeek(scope) { seek(it) } }
}

/** Program range slider: dragging only previews, [onSeek] is called on release. */
@Composable
fun TimelineBar(
	t: Timeline,
	target: Long?,
	onSeek: (Long) -> Unit,
	modifier: Modifier = Modifier,
	colors: SliderColors = SliderDefaults.colors(),
	textColor: Color = Color.Unspecified,
	onDrag: () -> Unit = {}
) {
	val pos by produceState(t.position(), t) {
		while (true) {
			value = t.position()
			if (!t.running) break
			delay((1000 / t.speed).toLong().coerceAtLeast(50).milliseconds)
		}
	}
	var drag by remember(t) { mutableStateOf<Long?>(null) }
	val p = getPlatform()
	SeekBar(
		{ drag ?: target ?: pos },
		t.start,
		t.end,
		{ formatLocal(it, "HH:mm:ss") },
		{
			drag = it
			onDrag()
		},
		{
			drag?.let(onSeek)
			drag = null
		},
		modifier,
		colors,
		textColor,
		p::formatLocalTime
	)
}

/**
 * Slider with the [end] label at the end. A track ([start] == 0) has the elapsed time label at the start and the
 * standard thumb; a program range has the [start] label and the current [position] label in the thumb.
 * [position] is read outside composition, so its ticks recompose only the position label.
 */
@Composable
fun SeekBar(
	position: () -> Long,
	start: Long,
	end: Long,
	format: (Long) -> String,
	onChange: (Long) -> Unit,
	onFinish: () -> Unit,
	modifier: Modifier = Modifier,
	colors: SliderColors = SliderDefaults.colors(),
	textColor: Color = Color.Unspecified,
	edgeFormat: (Long) -> String = format
) {
	val style = MaterialTheme.typography.labelSmall.tnum
	val pos by rememberUpdatedState(position)
	val change by rememberUpdatedState(onChange)
	val finish by rememberUpdatedState(onFinish)
	val offset = { (pos().coerceIn(start, end) - start).toFloat() }
	val state =
		remember(start, end) {
			SliderState(offset(), trackRange = 0f..(end - start).toFloat().coerceAtLeast(1f))
		}
	LaunchedEffect(state) { snapshotFlow(offset).collect { state.value = it } }
	val track = start == 0L
	val interaction = remember { MutableInteractionSource() }
	Ltr {
		Row(
			modifier.fillMaxWidth(),
			horizontalArrangement = Arrangement.spacedBy(8.dp),
			verticalAlignment = Alignment.CenterVertically
		) {
			if (track) {
				Label({ format(state.value.toLong()) }, style, textColor)
			} else {
				Text(edgeFormat(start), style = style, color = textColor, maxLines = 1, softWrap = false)
			}
			Slider(
				state = state,
				onValueChange = {
					state.value = it
					change(start + it.toLong())
				},
				modifier = Modifier.weight(1f),
				onValueChangeFinished = { finish() },
				colors = colors,
				interactionSource = interaction,
				thumb = {
					if (track) {
						SliderDefaults.Thumb(interaction, colors = colors)
					} else {
						Text(
							format(start + it.value.toLong()),
							style = style,
							color = MaterialTheme.colorScheme.onPrimary,
							fontWeight = FontWeight.SemiBold,
							maxLines = 1,
							softWrap = false,
							modifier =
								Modifier
									.background(MaterialTheme.colorScheme.primary, CircleShape)
									.padding(horizontal = 8.dp, vertical = 2.dp)
						)
					}
				}
			)
			Text(edgeFormat(end), style = style, color = textColor, maxLines = 1, softWrap = false)
		}
	}
}

// Own scope: [text] ticks recompose only this label, not the whole bar.
@Composable
private fun Label(text: () -> String, style: TextStyle, color: Color) =
	Text(text(), style = style, color = color, maxLines = 1, softWrap = false)

/** Media playback controls and progress are never mirrored (Material bidirectionality). */
@Composable
internal fun Ltr(content: @Composable () -> Unit) =
	CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

internal fun formatTime(ms: Long): String {
	val s = ms.coerceAtLeast(0L) / 1000
	val m = s / 60
	val h = m / 60
	return if (h > 0) "%d:%02d:%02d".format(h, m % 60, s % 60) else "%d:%02d".format(m, s % 60)
}
