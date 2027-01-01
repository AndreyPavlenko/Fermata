package me.aap.fermata.ui.controls

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_fast_forward
import fermata.shared.generated.resources.player_mute
import fermata.shared.generated.resources.player_next
import fermata.shared.generated.resources.player_pause
import fermata.shared.generated.resources.player_play
import fermata.shared.generated.resources.player_prev
import fermata.shared.generated.resources.player_retry
import fermata.shared.generated.resources.player_rewind
import fermata.shared.generated.resources.player_stop
import fermata.shared.generated.resources.player_title_unknown
import fermata.shared.generated.resources.player_unmute
import fermata.shared.generated.resources.player_volume
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import me.aap.fermata.addon.ControlAction
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.core.util.monotonicNanos
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.playback.Timeline
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.checkedTonal
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.stringResource

private const val STEP = 10_000L

/** Seek logic of [SeekBlock] and [Transport]; only a [position] reader recomposes on position ticks. */
@Stable
internal class Seek(
	private val service: PlaybackService,
	private val state: State<Player.State>,
	private val tl: State<Timeline?>,
	val archive: ArchiveSeek,
	private val now: State<Long>
) {
	val timeline get() = tl.value

	/** Slider drag preview. */
	var drag by mutableStateOf<Long?>(null)
	val duration by derivedStateOf { state.value.durationMs.coerceAtLeast(0L) }
	val seekable get() = timeline != null || duration > 0L
	val max get() = if (timeline == null && duration > 0L) duration else Long.MAX_VALUE

	fun position() = timeline?.let(archive::position) ?: state.value.run { seekTargetMs ?: currentPositionMs(now.value) }

	/** Progress `0..1` in the track or the archive program, 0 if unknown. Reads the player state, so a draw-phase reader redraws on its ticks. */
	fun fraction(): Float {
		val s = state.value
		val t =
			timeline
				?: return if (duration > 0L) {
					((s.seekTargetMs ?: s.currentPositionMs(now.value)).toFloat() / duration).coerceIn(0f, 1f)
				} else {
					0f
				}
		val len = t.end - t.start
		return if (len > 0L) ((archive.position(t) - t.start).toFloat() / len).coerceIn(0f, 1f) else 0f
	}

	fun seek(ms: Long) {
		if (timeline != null) archive.set(ms) else service.seekTo(ms.coerceIn(0L, max))
	}

	fun step(delta: Long) {
		val t = timeline
		if (t != null) archive.step(t, delta) else seek(position() + delta)
	}
}

@Composable
internal fun rememberSeek(controls: PlayerControls, media: Playable): Seek {
	val service = controls.service
	val timeline = service.timeline.collectAsState()
	val archive = rememberArchiveSeek(service::seekTime)
	val now = rememberPlaybackClock(controls.state)
	return remember(controls, media, archive) { Seek(service, controls.state, timeline, archive, now) }
}

/** [monotonicNanos] ticking only while playing, for [Player.State.currentPositionMs] readers. */
@Composable
internal fun rememberPlaybackClock(state: State<Player.State>): State<Long> {
	val playing by remember(state) { derivedStateOf { state.value.status == Status.Playing } }
	val now = remember { mutableLongStateOf(monotonicNanos()) }
	LaunchedEffect(playing) {
		while (playing) {
			now.longValue = monotonicNanos()
			delay(250)
		}
	}
	return now
}

/** Crossfades on track change; a `primaryContainer` tile with a note when there is no cover. */
@Composable
internal fun PanelCover(cover: ImageBitmap?, size: Dp, shape: Shape, modifier: Modifier = Modifier) =
	Crossfade(cover, modifier.size(size).clip(shape), tween(220), "cover") { c ->
		if (c != null) {
			Image(c, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
		} else {
			Box(
				Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primaryContainer),
				contentAlignment = Alignment.Center
			) {
				Icon(Icons.Filled.MusicNote, null, Modifier.fillMaxSize(0.5f), MaterialTheme.colorScheme.onPrimaryContainer)
			}
		}
	}

@Composable
internal fun PanelTitle(
	title: String,
	subtitle: String?,
	modifier: Modifier = Modifier,
	style: TextStyle = MaterialTheme.typography.titleMedium,
	subtitleStyle: TextStyle = MaterialTheme.typography.bodySmall,
	subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
	lines: Int = 1,
	centered: Boolean = false,
	marquee: Boolean = false,
	extra: @Composable () -> Unit = {}
) {
	val align = if (centered) TextAlign.Center else null
	Column(modifier, horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
		Text(
			title.ifBlank { stringResource(Res.string.player_title_unknown) },
			if (marquee) Modifier.basicMarquee() else Modifier,
			color = MaterialTheme.colorScheme.onSurface,
			style = style,
			textAlign = align,
			maxLines = lines,
			overflow = if (marquee) TextOverflow.Clip else TextOverflow.Ellipsis
		)
		if (!subtitle.isNullOrBlank()) {
			Text(
				subtitle,
				color = subtitleColor,
				style = subtitleStyle,
				textAlign = align,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis
			)
		}
		extra()
	}
}

/** Archive [TimelineBar] or [SeekBar], nothing if not seekable. */
@Composable
internal fun SeekBlock(
	seek: Seek,
	modifier: Modifier = Modifier,
	colors: SliderColors = SliderDefaults.colors(),
	textColor: Color = Color.Unspecified,
	onDrag: () -> Unit = {}
) {
	// The slider never finishes a drag it is disposed in (panel collapsed, controls hidden): drop the stale preview.
	DisposableEffect(seek) { onDispose { seek.drag = null } }
	val tl = seek.timeline
	if (tl != null) {
		TimelineBar(tl, seek.archive.target, seek.archive::set, modifier, colors, textColor, onDrag)
	} else if (seek.duration > 0L) {
		SeekBar(
			{ seek.drag ?: seek.position() },
			0L,
			seek.duration,
			::formatTime,
			{
				seek.drag = it
				onDrag()
			},
			{
				seek.drag?.let(seek::seek)
				seek.drag = null
			},
			modifier,
			colors,
			textColor
		)
	}
}

/**
 * Prev, -10s, stop if [stop], play/pause, +10s, next. Prev/next long press seeks, ±10s only if [seekButtons].
 * Play/pause is the only primary button, the secondary-container stop is no accidental target.
 * [onUse] is called on long presses and seeks.
 */
@Composable
internal fun Transport(
	controls: PlayerControls,
	seek: Seek,
	size: Int,
	tint: Color,
	seekButtons: Boolean,
	stop: Boolean,
	arrangement: Arrangement.Horizontal,
	modifier: Modifier = Modifier,
	play: DpSize = DpSize(56.dp, 56.dp),
	onUse: () -> Unit = {}
) = Ltr {
	Row(modifier.fillMaxWidth(), arrangement, Alignment.CenterVertically) {
		SkipButtons(controls, seek, false, size, tint, seekButtons, onUse)
		if (stop) {
			StopButton(
				controls,
				56,
				MaterialTheme.colorScheme.secondaryContainer,
				MaterialTheme.colorScheme.onSecondaryContainer
			)
		}
		PlayButton(controls, Modifier.size(play))
		SkipButtons(controls, seek, true, size, tint, seekButtons, onUse)
	}
}

/** Previous and -10s, or +10s and next if [forward]; previous/next only if there is more than one track. */
@Composable
internal fun SkipButtons(
	controls: PlayerControls,
	seek: Seek,
	forward: Boolean,
	size: Int,
	tint: Color,
	seekButtons: Boolean,
	onUse: () -> Unit = {}
) {
	val hasPrev by controls.hasPrev
	val hasNext by controls.hasNext
	val step = if (forward) STEP else -STEP
	val skip: @Composable () -> Unit = {
		if (hasPrev || hasNext) {
			val has = if (forward) hasNext else hasPrev
			val go = if (forward) controls.next else controls.previous
			SeekButton(size, seek, if (seek.seekable) step else 0L, onUse, { if (has) go() }) {
				SkipIcon(
					if (forward) Icons.Filled.SkipNext else Icons.Filled.SkipPrevious,
					stringResource(if (forward) Res.string.player_next else Res.string.player_prev),
					tint,
					has
				)
			}
		}
	}
	val jump: @Composable () -> Unit = {
		if (seekButtons && seek.seekable) {
			SeekButton(size, seek, step, onUse, { seek.step(step) }) {
				Icon(
					if (forward) Icons.Filled.Forward10 else Icons.Filled.Replay10,
					stringResource(if (forward) Res.string.player_fast_forward else Res.string.player_rewind),
					tint = tint
				)
			}
		}
	}
	if (forward) {
		jump()
		skip()
	} else {
		skip()
		jump()
	}
}

@Composable
internal fun StopButton(
	controls: PlayerControls,
	size: Int,
	container: Color,
	tint: Color,
	modifier: Modifier = Modifier
) = PlayerIconButton(size, controls.stop, controls.stop, containerColor = container, modifier = modifier) {
	Icon(Icons.Filled.Stop, stringResource(Res.string.player_stop), Modifier.size((size * 4 / 7).dp), tint)
}

/** Play/pause; a spinner after 300 ms of buffering; retry on error. The [modifier] size wins over the default 56 dp. */
@Composable
internal fun PlayButton(controls: PlayerControls, modifier: Modifier = Modifier, focusable: Boolean = true) {
	val service = controls.service
	val status by controls.select { it.status }
	val buffering by produceState(false, status) {
		if (status == Status.Buffering) delay(300)
		value = status == Status.Buffering
	}
	val onPrimary = MaterialTheme.colorScheme.onPrimary
	PlayerIconButton(
		56,
		{ if (status == Status.Error) service.retry() else controls.playPause() },
		controls.stop,
		containerColor = MaterialTheme.colorScheme.primary,
		modifier = if (focusable) modifier.focusRequester(controls.playFocus) else modifier,
		onLongClickLabel = stringResource(Res.string.player_stop)
	) {
		if (buffering) CircularProgressIndicator(Modifier.fillMaxHeight(0.85f).aspectRatio(1f), onPrimary, 2.dp)
		AnimatedContent(
			when (status) {
				Status.Error -> Icons.Filled.Refresh
				Status.Playing, Status.Buffering -> Icons.Filled.Pause
				else -> Icons.Filled.PlayArrow
			},
			Modifier.fillMaxSize(0.5f),
			{ fadeIn(tween(150)) togetherWith fadeOut(tween(150)) },
			Alignment.Center,
			"play_pause_icon"
		) { icon ->
			val description =
				when (icon) {
					Icons.Filled.Refresh -> Res.string.player_retry
					Icons.Filled.Pause -> Res.string.player_pause
					else -> Res.string.player_play
				}
			Icon(icon, stringResource(description), Modifier.fillMaxSize(), onPrimary)
		}
	}
}

/** A thin progress line; the position is read in the draw phase only. */
internal fun Modifier.progress(seek: Seek, color: Color, track: Color) = drawBehind {
	val radius = CornerRadius(size.height / 2)
	drawRoundRect(track, cornerRadius = radius)
	val f = seek.fraction()
	if (f > 0f) drawRoundRect(color, Offset.Zero, Size(size.width * f, size.height), radius)
}

/** Mute toggle (restoring the previous level), volume slider and percentage of the player volume. */
@Composable
internal fun VolumeRow(controls: PlayerControls, modifier: Modifier = Modifier) =
	Row(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
		val service = controls.service
		val volume by controls.select { it.volume }
		var restore by remember { mutableFloatStateOf(1f) }
		val colors = MaterialTheme.colorScheme
		val muted = volume == 0f
		PlayerIconButton(40, {
			if (!muted) restore = volume
			service.setVolume(if (muted) restore else 0f)
		}, {}) {
			Icon(
				if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
				stringResource(if (muted) Res.string.player_unmute else Res.string.player_mute),
				tint = colors.onSurfaceVariant
			)
		}
		val label = stringResource(Res.string.player_volume)
		Slider(
			remember { SliderState(volume) }.apply { value = volume },
			service::setVolume,
			Modifier.weight(1f).semantics { contentDescription = label },
			colors = SliderDefaults.colors(inactiveTrackColor = colors.outlineVariant)
		)
		Text(
			"${(volume * 100).roundToInt()}%",
			Modifier.widthIn(min = 40.dp),
			colors.onSurfaceVariant,
			style = MaterialTheme.typography.labelMedium.tnum,
			textAlign = TextAlign.End,
			maxLines = 1
		)
	}

/** The height of the player's action group buttons; enlarged in the car. */
@Composable
internal fun actionSize(): Dp = if (LocalCarKeyboard.current != null) 56.dp else 48.dp

/**
 * [actions] and, when there is room, stop: one centered group of tonal buttons, horizontally scrollable when it
 * does not fit. Built-in actions use [ActionIconButton] or a tonal pill, so the group reads as one family.
 */
@Composable
internal fun ActionRow(
	controls: PlayerControls,
	media: Playable,
	actions: List<ControlAction>,
	modifier: Modifier = Modifier
) {
	val size = actionSize()
	SubcomposeLayout(modifier.fillMaxWidth()) { constraints ->
		val loose = constraints.copy(minWidth = 0, minHeight = 0)
		val row =
			subcompose(0) {
				Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
					actions.forEach { key(it.id) { it.content(controls, media) } }
				}
			}.first().measure(loose)
		val stopX = row.width + 8.dp.roundToPx()
		// Composed only when it fits: an unplaced button would stay in the semantics tree.
		val stop =
			if (stopX + size.roundToPx() > constraints.maxWidth) {
				null
			} else {
				subcompose(1) {
					PlainRipple {
						val shape = MaterialTheme.shapes.medium
						FilledTonalIconButton(controls.stop, Modifier.focusRing(shape).size(size), shape = shape) {
							Icon(Icons.Filled.Stop, stringResource(Res.string.player_stop))
						}
					}
				}.first().measure(loose)
			}
		val height = maxOf(row.height, stop?.height ?: 0)
		layout(constraints.maxWidth, constraints.constrainHeight(height)) {
			val x = (constraints.maxWidth - (stop?.let { stopX + it.width } ?: row.width)) / 2
			row.placeRelative(x, (height - row.height) / 2)
			stop?.placeRelative(x + stopX, (height - stop.height) / 2)
		}
	}
}

/** A tonal icon button of the player's action groups, [checked] (menu open or feature on) in [checkedTonal]. */
@Composable
internal fun ActionIconButton(
	checked: Boolean,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	content: @Composable () -> Unit
) = PlainRipple {
	val shape = MaterialTheme.shapes.medium
	val (container, tint) = MaterialTheme.colorScheme.checkedTonal
	FilledTonalIconToggleButton(
		checked,
		{ onClick() },
		modifier.focusRing(shape).size(actionSize()),
		shape = shape,
		colors =
			IconButtonDefaults.filledTonalIconToggleButtonColors(
				// The default is the ambient color: that of the light app theme in the dark fullscreen panel.
				contentColor = MaterialTheme.colorScheme.onSurface,
				checkedContainerColor = container,
				checkedContentColor = tint
			),
		content = content
	)
}

/** The text sibling of [ActionIconButton]: a tonal pill, [checked] in [checkedTonal]. */
@Composable
internal fun ActionPill(
	label: String,
	checked: Boolean,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	description: String? = null
) = PlainRipple {
	val (container, tint) = MaterialTheme.colorScheme.checkedTonal
	val shape = MaterialTheme.shapes.medium
	FilledTonalButton(
		onClick,
		modifier
			.focusRing(shape)
			.height(actionSize())
			.widthIn(max = 160.dp)
			.then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
		shape = shape,
		colors =
			if (checked) {
				ButtonDefaults.filledTonalButtonColors(container, tint)
			} else {
				ButtonDefaults.filledTonalButtonColors()
			},
		contentPadding = PaddingValues(horizontal = 16.dp)
	) {
		Text(label, style = MaterialTheme.typography.labelLarge.tnum, maxLines = 1, overflow = TextOverflow.Ellipsis)
	}
}

/** Plain ripple for [content] drawing its own [focusRing]: no second, ripple focus ring. */
@Composable
internal fun PlainRipple(content: @Composable () -> Unit) =
	CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration, content = content)

@Composable
private fun SeekButton(
	size: Int,
	seek: Seek,
	step: Long,
	onUse: () -> Unit,
	onClick: () -> Unit,
	content: @Composable () -> Unit
) = PlayerIconButton(
	size,
	onClick,
	onUse,
	seek::position,
	step,
	seek.max,
	{
		onUse()
		seek.seek(it)
	},
	onLongClickLabel =
		if (step ==
			0L
		) {
			null
		} else {
			stringResource(if (step > 0) Res.string.player_fast_forward else Res.string.player_rewind)
		},
	content = content
)

@Composable
private fun SkipIcon(icon: ImageVector, description: String, tint: Color, enabled: Boolean) =
	Icon(icon, description, Modifier.size(28.dp), tint.copy(alpha = if (enabled) tint.alpha else 0.4f))
