package me.aap.fermata.ui.controls

import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_collapse
import fermata.shared.generated.resources.player_collapsed
import fermata.shared.generated.resources.player_expand
import fermata.shared.generated.resources.player_expanded
import fermata.shared.generated.resources.player_live
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import me.aap.fermata.addon.ControlAction
import me.aap.fermata.addon.ControlPanel
import me.aap.fermata.addon.DockState
import me.aap.fermata.addon.PanelSlot
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.Playable
import me.aap.fermata.media.mediaKind
import me.aap.fermata.player.Player.State.Status
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.stringResource

/**
 * The docked audio panel: a bar when the dock is not expandable, else the large panel. In portrait the large
 * panel morphs from the bar by [DockState.drag]; in landscape it is a side panel (see [audioMetrics]).
 * [actions] fill its action row, sorted by [ControlAction.order].
 */
class AudioControlPanel(private val actions: State<List<ControlAction>>) : ControlPanel {
	override val slot get() = PanelSlot.Dock

	override fun accepts(media: Playable, kind: MediaKind) = kind == MediaKind.Audio

	@Composable
	override fun Content(controls: PlayerControls, media: Playable, dock: DockState?, modifier: Modifier) =
		BoxWithConstraints(modifier) {
			val car = LocalCarKeyboard.current != null
			val side = dock?.side?.takeIf { dock.expandable }
			val m = remember(maxWidth, maxHeight, side, car) { audioMetrics(maxWidth, maxHeight, side, car) }
			val error by controls.select { s -> s.error.takeIf { s.status == Status.Error } }
			val info = trackInfo(media)
			val p = Panel(controls, media, info, accent(info.cover), rememberSeek(controls, media), error, actions.value, m, car)
			val corner = CornerSize(0)
			val extraLarge = MaterialTheme.shapes.extraLarge
			val end = side == DockState.Side.End
			val sheet: Sheet = { outer, content ->
				if (end) {
					p.SideSheet(dock, content)
				} else {
					Surface(
						outer.fillMaxWidth(),
						extraLarge.copy(bottomStart = corner, bottomEnd = corner),
						MaterialTheme.colorScheme.surfaceContainer,
						content = content
					)
				}
			}
			when (m.form) {
				AudioForm.Morph -> p.Morph(dock, sheet)
				AudioForm.Stacked -> sheet(Modifier) { p.Stacked() }
				AudioForm.Columns -> sheet(Modifier) { p.Columns() }
			}
		}
}

/** The panel background; the modifier goes outermost. */
private typealias Sheet = @Composable (Modifier, @Composable () -> Unit) -> Unit

private enum class Part {
	Handle,
	Body,
	Cover,
	Title,
	BarTitle,
	Collapse,
	Seek,
	Prev,
	Next,
	BarPrev,
	BarStop,
	BarNext,
	Play,
	Actions,
	Progress
}

private class Panel(
	val controls: PlayerControls,
	val media: Playable,
	val info: TrackInfo,
	val accent: Color,
	val seek: Seek,
	val error: String?,
	val actions: List<ControlAction>,
	val m: AudioMetrics,
	val car: Boolean
) {
	@Composable
	fun Title(
		large: Boolean,
		modifier: Modifier = Modifier,
		lines: Int = 1,
		centered: Boolean = false,
		marquee: Boolean = false
	) {
		val type = MaterialTheme.typography
		PanelTitle(
			info.title,
			error ?: seek.timeline?.title ?: info.subtitle,
			modifier,
			if (large) type.titleLarge else type.titleSmall,
			if (large) type.bodyMedium else type.bodySmall,
			if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
			lines,
			centered,
			marquee
		) {
			if (large) {
				CastingLabel(Modifier)
				FormatPill()
			}
		}
	}

	/** The codec of the audio track, else the file extension, in a hairline pill; nothing if unknown. */
	@Composable
	private fun FormatPill() {
		val codec by controls.select { s ->
			s.audioTracks
				.find { it.index == s.audioTrack }
				?.codec
				.orEmpty()
		}
		val format = codec.ifEmpty { mediaKind(media.name)?.let { media.name.substringAfterLast('.') }.orEmpty() }
		if (format.isNotEmpty()) {
			val colors = MaterialTheme.colorScheme
			Text(
				format.uppercase(),
				Modifier
					.padding(top = 8.dp)
					.border(1.dp, colors.outlineVariant, CircleShape)
					.padding(horizontal = 10.dp, vertical = 2.dp),
				colors.onSurfaceVariant,
				style = MaterialTheme.typography.labelSmall.tnum,
				maxLines = 1
			)
		}
	}

	/** The seek bar, or the `LIVE` chip for a playing stream without archive. */
	@Composable
	fun SeekArea(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
		val colors = MaterialTheme.colorScheme
		if (seek.seekable) {
			SeekBlock(
				seek,
				colors = SliderDefaults.colors(inactiveTrackColor = colors.outlineVariant),
				textColor = colors.onSurfaceVariant
			)
		} else if (controls.select { it.isPlaying }.value) {
			Text(
				stringResource(Res.string.player_live),
				Modifier.background(colors.error, CircleShape).padding(horizontal = 8.dp, vertical = 2.dp),
				colors.onError,
				style = MaterialTheme.typography.labelMedium
			)
		}
	}

	@Composable
	fun TransportRow(modifier: Modifier = Modifier) = Transport(
		controls,
		seek,
		m.button,
		MaterialTheme.colorScheme.onSurfaceVariant,
		m.seekButtons,
		false,
		Arrangement.SpaceEvenly,
		modifier,
		m.play
	)

	/** The cover shrinks to what the controls leave; the volume row is pinned to the bottom on desktop. */
	@Composable
	fun Stacked() = Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
		Column(Modifier.weight(1f), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
			PanelCover(
				info.cover,
				m.cover,
				MaterialTheme.shapes.large,
				Modifier
					.weight(1f, false)
					.sizeIn(maxWidth = m.cover, maxHeight = m.cover)
					.aspectRatio(1f, true)
					.halo(accent)
			)
			Title(true, lines = m.titleLines, centered = true)
			SeekArea()
			TransportRow()
			ActionRow(controls, media, actions)
		}
		if (!getPlatform().isAndroid) {
			HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
			VolumeRow(controls)
		}
	}

	@Composable
	fun Columns() = Row(Modifier.fillMaxSize().padding(16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
		if (m.cover > 0.dp) PanelCover(info.cover, m.cover, MaterialTheme.shapes.large, Modifier.halo(accent))
		Column(Modifier.weight(1f).fillMaxHeight(), Arrangement.SpaceEvenly) {
			Title(false, marquee = !car)
			SeekArea(Modifier.height(40.dp))
			TransportRow(Modifier.height(m.transport))
			ActionRow(controls, media, actions)
		}
	}

	/**
	 * The bar ([dock] not expandable), the large portrait panel (side [DockState.Side.End]), or the bar morphing into
	 * it by [DockState.drag]. All parts are composed once; the drag offset is read only in measure and placement.
	 */
	@Composable
	fun Morph(dock: DockState?, sheet: Sheet) {
		val large = dock?.expandable == true
		val drag = dock?.drag?.takeIf { large && dock.side == DockState.Side.Bottom }
		val bar = drag != null || !large
		val barH: Int
		val fullH: Int
		with(LocalDensity.current) {
			barH = m.bar.roundToPx()
			fullH = m.height.roundToPx()
		}
		val range = (fullH - barH).toFloat()
		val fraction = { drag?.fraction(range) ?: if (large) 1f else 0f }
		if (drag != null) drag.anchor(range)
		// The scaffold gets the settled height, so the list relayouts once per settle; meanwhile the sheet overlays it.
		val settled =
			if (drag == null) {
				Modifier
			} else {
				Modifier.layout { measurable, constraints ->
					val p = measurable.measure(constraints)
					val h = p.height - lerp(barH, fullH, fraction()) + if (drag.settledValue) fullH else barH
					layout(p.width, h) { p.place(0, h - p.height) }
				}
			}
		val expanded = drag?.settledValue ?: large
		val animate = rememberAnimate(drag)
		val colors = MaterialTheme.colorScheme
		val tint = colors.onSurfaceVariant
		// The parts mirror in RTL, the transport does not: the slot at the start of play gets the forward buttons.
		val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
		var root =
			Modifier.fillMaxWidth().then(
				if (dock?.side ==
					DockState.Side.Bottom
				) {
					Modifier.navigationBarsPadding()
				} else {
					Modifier
				}
			)
		if (drag != null) root = root.then(dragModifier(drag, Orientation.Vertical, expanded, animate))
		val content: @Composable () -> Unit = {
			if (drag != null) {
				Box(Modifier.layoutId(Part.Handle).size(32.dp, 4.dp).background(tint.copy(alpha = 0.4f), CircleShape))
				PlayerIconButton(48, { animate(false) }, {}, modifier = Modifier.layoutId(Part.Collapse)) {
					Icon(Icons.Filled.KeyboardArrowDown, stringResource(Res.string.player_collapse), tint = tint)
				}
			}
			if (bar) {
				// A focusable leaf, not a clickable panel: focus search never enters a focusable parent's buttons.
				Box(
					Modifier
						.layoutId(Part.Body)
						.semantics { contentDescription = info.title }
						.clickable { if (drag != null) animate(true) else dock?.open?.invoke() }
				)
				Title(false, Modifier.layoutId(Part.BarTitle))
				if (m.barButtons > 0) {
					val time = m.barButtons > 1
					Ltr {
						Row(Modifier.layoutId(Part.BarPrev), verticalAlignment = Alignment.CenterVertically) {
							if (time && !rtl) TimeLabel()
							SkipButtons(controls, seek, rtl, m.barButton, tint, time)
							if (time && rtl) TimeLabel()
						}
						Row(Modifier.layoutId(Part.BarNext), verticalAlignment = Alignment.CenterVertically) {
							if (rtl) SubtitleButton(controls, Modifier.padding(start = 8.dp))
							SkipButtons(controls, seek, !rtl, m.barButton, tint, time)
							if (!rtl) SubtitleButton(controls, Modifier.padding(start = 8.dp))
						}
					}
				}
				StopButton(
					controls,
					m.barButton,
					colors.secondaryContainer,
					colors.onSecondaryContainer,
					Modifier.layoutId(Part.BarStop)
				)
				if (seek.seekable) {
					Box(Modifier.layoutId(Part.Progress).progress(seek, colors.primary, colors.primary.copy(alpha = 0.24f)))
				}
			}
			PanelCover(
				info.cover,
				m.barCover,
				if (large) MaterialTheme.shapes.large else MaterialTheme.shapes.medium,
				Modifier.layoutId(Part.Cover).then(if (large) Modifier.halo(accent) { fade(fraction(), 0.5f, 1f) } else Modifier)
			)
			PlayButton(controls, Modifier.layoutId(Part.Play))
			if (large) {
				Title(true, Modifier.layoutId(Part.Title), m.titleLines)
				SeekArea(Modifier.layoutId(Part.Seek))
				Ltr {
					Row(Modifier.layoutId(Part.Prev), verticalAlignment = Alignment.CenterVertically) {
						SkipButtons(controls, seek, rtl, m.button, tint, m.seekButtons)
					}
					Row(Modifier.layoutId(Part.Next), verticalAlignment = Alignment.CenterVertically) {
						SkipButtons(controls, seek, !rtl, m.button, tint, m.seekButtons)
					}
				}
				ActionRow(controls, media, actions, Modifier.layoutId(Part.Actions))
			}
		}
		sheet(settled) {
			Layout(content, root) { measurables, constraints ->
				val parts = measurables.associateBy { it.layoutId as Part }
				val w = constraints.maxWidth
				val f = fraction()
				val placeParts = layoutGeometry(m, w, f, parts)
				layout(w, lerp(barH, fullH, f)) { placeParts(this) }
			}
		}
	}

	/**
	 * The end panel: [content] at full width, or the mini column of the buttons. A swipe toward the end edge
	 * morphs between them; the list gets the settled width, so it relayouts once per settle.
	 */
	@Composable
	fun SideSheet(dock: DockState?, content: @Composable () -> Unit) {
		val drag = dock?.drag
		val full: Int
		val mini: Int
		with(LocalDensity.current) {
			full = m.width.roundToPx()
			mini = m.bar.roundToPx()
		}
		val range = (full - mini).toFloat()
		if (drag != null) drag.anchor(range)
		val fraction = { drag?.fraction(range) ?: 1f }
		val animate = rememberAnimate(drag)
		val tint = MaterialTheme.colorScheme.onSurfaceVariant
		val settled =
			Modifier.layout { measurable, constraints ->
				val p = measurable.measure(constraints)
				val w = if (drag?.settledValue ?: true) full else mini
				layout(w, p.height) { p.placeRelative(w - p.width, 0) }
			}
		var root = Modifier.fillMaxHeight()
		if (drag != null) root = root.then(dragModifier(drag, Orientation.Horizontal, drag.settledValue, animate))
		Surface(settled.fillMaxHeight(), RectangleShape, MaterialTheme.colorScheme.surfaceContainer) {
			Layout(
				{
					content()
					MiniButtons(animate, tint)
					if (drag != null) Box(Modifier.size(4.dp, 32.dp).background(tint.copy(alpha = 0.4f), CircleShape))
					VerticalDivider()
				},
				root
			) { measurables, c ->
				val f = fraction()
				val w = lerp(mini, full, f)
				val h = c.maxHeight
				val fp = measurables[0].measure(Constraints.fixed(full, h))
				val mp = measurables[1].measure(Constraints.fixed(mini, h))
				val hp = if (drag != null) measurables[2].measure(Constraints()) else null
				val dp = measurables.last().measure(Constraints.fixedHeight(h))
				val large = fade(f, 0.5f, 1f)
				val small = 1f - fade(f, 0f, 0.3f)
				layout(w, h) {
					if (large > 0f) {
						fp.placeRelativeWithLayer(w - full, 0) { alpha = large }
						hp?.placeRelativeWithLayer(6.dp.roundToPx(), (h - hp.height) / 2) { alpha = large }
					}
					if (small > 0f) mp.placeRelativeWithLayer(w - mini, 0) { alpha = small }
					dp.placeRelative(0, 0)
				}
			}
		}
	}

	@Composable
	private fun MiniButtons(animate: (Boolean) -> Unit, tint: Color) {
		Column(Modifier.fillMaxSize().padding(vertical = 8.dp), Arrangement.SpaceEvenly, Alignment.CenterHorizontally) {
			PlayerIconButton(m.barButton, { animate(true) }, {}) {
				Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(Res.string.player_expand), tint = tint)
			}
			SkipButtons(controls, seek, false, m.barButton, tint, false)
			// The full panel's play button owns the focus requester.
			PlayButton(controls, focusable = false)
			SkipButtons(controls, seek, true, m.barButton, tint, false)
		}
	}

	@Composable
	private fun rememberAnimate(drag: AnchoredDraggableState<Boolean>?): (Boolean) -> Unit {
		val scope = rememberCoroutineScope()
		return { to ->
			drag?.let {
				scope.launch {
					it.animateTo(to, tween(320))
					if (to) controls.playFocus.requestFocus()
				}
			}
		}
	}

	@Composable
	private fun TimeLabel() {
		if (seek.timeline == null && seek.duration > 0L) {
			Text(
				"${formatTime(seek.position())} / ${formatTime(seek.duration)}",
				Modifier.padding(end = 8.dp),
				MaterialTheme.colorScheme.onSurfaceVariant,
				style = MaterialTheme.typography.labelMedium
			)
		}
	}
}

/**
 * The most saturated mid-luminance color of a 7 x 7 cover sample, else `primary` for a missing, grey, near-black or
 * near-white cover (no glare in dark mode).
 */
@Composable
private fun accent(cover: ImageBitmap?): Color {
	val primary = MaterialTheme.colorScheme.primary
	return remember(cover, primary) {
		val chroma = { c: Color -> maxOf(c.red, c.green, c.blue) - minOf(c.red, c.green, c.blue) }
		val px = IntArray(1)
		cover
			?.let { c ->
				// Hardware bitmaps cannot be read.
				runCatching {
					(1..7).flatMap { y ->
						(1..7).map { x ->
							c.readPixels(px, c.width * x / 8, c.height * y / 8, 1, 1)
							Color(px[0])
						}
					}
				}.getOrNull()
			}?.filter { it.luminance() in 0.08f..0.8f }
			?.maxByOrNull(chroma)
			?.takeIf { chroma(it) > 0.15f } ?: primary
	}
}

/** A soft radial [color] glow around the content, [alpha] read in the draw phase. */
private fun Modifier.halo(color: Color, alpha: () -> Float = { 1f }) = drawWithCache {
	val r = size.maxDimension
	val brush =
		Brush.radialGradient(
			0f to color.copy(alpha = 0.45f),
			0.55f to color.copy(alpha = 0.16f),
			1f to Color.Transparent,
			radius = r
		)
	onDrawBehind { drawCircle(brush, r, alpha = alpha()) }
}

/** 0 = the bar, 1 = the large panel of the [range] px drag. */
private fun AnchoredDraggableState<Boolean>.fraction(range: Float): Float {
	val o = offset
	return if (o.isNaN()) (if (currentValue) 1f else 0f) else (1f - o / range).coerceIn(0f, 1f)
}

/** Anchors the collapsed position [range] px from the expanded one. */
@Composable
private fun AnchoredDraggableState<Boolean>.anchor(range: Float) = SideEffect {
	if (anchors.positionOf(false) != range) {
		updateAnchors(
			DraggableAnchors {
				true at 0f
				false at range
			}
		)
	}
}

/** The swipe that settles a [DockState.drag] panel, with its state and expand/collapse action for accessibility. */
@Composable
private fun dragModifier(
	drag: AnchoredDraggableState<Boolean>,
	orientation: Orientation,
	expanded: Boolean,
	animate: (Boolean) -> Unit
): Modifier {
	val state = stringResource(if (expanded) Res.string.player_expanded else Res.string.player_collapsed)
	val action = stringResource(if (expanded) Res.string.player_collapse else Res.string.player_expand)
	return Modifier
		.semantics {
			stateDescription = state
			customActions =
				listOf(
					CustomAccessibilityAction(action) {
						animate(!expanded)
						true
					}
				)
		}.anchoredDraggable(
			drag,
			orientation,
			flingBehavior = AnchoredDraggableDefaults.flingBehavior(drag, { it * 0.3f }, spring(1f, 500f))
		)
}

private fun lerp(a: Int, b: Int, f: Float) = (a + (b - a) * f).roundToInt()

/** Fades: in by `f = 0.3` for the bar parts, out over `0.5..1` for the large ones, titles crossfade around 0.5. */
private fun fade(f: Float, from: Float, to: Float) = ((f - from) / (to - from)).coerceIn(0f, 1f)

/** The bounds of the [Panel.Morph] parts at fraction [f]: the bar ones lerped to the large ones. */
private fun MeasureScope.layoutGeometry(
	m: AudioMetrics,
	w: Int,
	f: Float,
	parts: Map<Part, Measurable>
): (Placeable.PlacementScope) -> Unit {
	fun Part.loose(max: Int) = parts[this]?.measure(Constraints(maxWidth = max.coerceAtLeast(0)))

	fun Part.fixed(width: Int, height: Int) =
		parts[this]?.measure(Constraints.fixed(width.coerceAtLeast(0), height.coerceAtLeast(0)))

	val pad0 = AudioGaps.barPad.roundToPx()
	val pad = AudioGaps.pad.roundToPx()
	val row = (m.bar - if (Part.Progress in parts) AudioGaps.progress else 0.dp).roundToPx()
	val top = AudioGaps.handle.roundToPx()
	val c0 = m.barCover.roundToPx()
	val c = m.cover.roundToPx()
	val inner = w - 2 * pad
	val seekY = top + c + AudioGaps.cover.roundToPx()
	val transportY = seekY + (AudioGaps.seek + AudioGaps.small).roundToPx()
	val transport = m.transport.roundToPx()
	val gap = 8.dp.roundToPx()

	// Bar: [body: cover title] [prev] [stop] play [next]
	val barNext = Part.BarNext.loose(w)
	val barPrev = Part.BarPrev.loose(w)
	val bp = m.barButton.dp.roundToPx()
	val playX0 = w - pad0 - (barNext?.width ?: 0) - bp
	val title0 = pad0 + c0 + 12.dp.roundToPx()
	val stopW = bp + gap
	val avail = playX0 - (barPrev?.width ?: 0) - gap - title0
	val barStop = if (avail - stopW >= 96.dp.roundToPx()) Part.BarStop.fixed(bp, bp) else null
	val stopSlot = if (barStop != null) stopW else 0
	val bodyW = playX0 - stopSlot - (barPrev?.width ?: 0)
	// Large: cover, title, collapse; seek; [prev] play [next]; actions
	val pw = m.play.width.roundToPx()
	val ph = m.play.height.roundToPx()
	val collapse = Part.Collapse.loose(w)
	val title1 = pad + c + AudioGaps.cover.roundToPx()

	val playW = lerp(bp, pw, f)
	val playH = lerp(bp, ph, f)
	val playX = lerp(playX0, (w - pw) / 2, f)
	val playY = lerp((row - bp) / 2, transportY + (transport - ph) / 2, f)
	val coverSize = lerp(c0, c, f)
	val barTitle = Part.BarTitle.loose(bodyW - gap - title0)
	val title = Part.Title.loose(w - pad - title1 - (collapse?.let { it.width + gap } ?: 0))
	val titleX = lerp(title0, title1, f)
	val titleCy = lerp(row / 2, top + c / 2, f)

	val handle = Part.Handle.loose(w)
	val body = Part.Body.fixed(bodyW, row)
	val progress = Part.Progress.fixed(w - 2 * pad0, 4.dp.roundToPx())
	val cover = Part.Cover.fixed(coverSize, coverSize)
	val play = Part.Play.fixed(playW, playH)
	val seek = Part.Seek.fixed(inner, AudioGaps.seek.roundToPx())
	val prev = Part.Prev.loose(w)
	val next = Part.Next.loose(w)
	val actions = Part.Actions.fixed(inner, AudioGaps.actions.roundToPx())

	val bar = 1f - fade(f, 0f, 0.3f)
	val extra = fade(f, 0.5f, 1f)
	val playCy = playY + playH / 2
	return {
		with(it) {
			fun Placeable?.at(x: Int, y: Int, alpha: Float = 1f) {
				if (this != null && alpha > 0f) placeRelativeWithLayer(x, y) { this.alpha = alpha }
			}
			body.at(0, 0, bar)
			progress.at(pad0, row + 2.dp.roundToPx(), bar)
			barPrev.at(playX0 - stopSlot - (barPrev?.width ?: 0), (row - (barPrev?.height ?: 0)) / 2, bar)
			barStop.at(playX0 - stopSlot, (row - (barStop?.height ?: 0)) / 2, bar)
			barNext.at(playX0 + bp, (row - (barNext?.height ?: 0)) / 2, bar)
			handle.at((w - (handle?.width ?: 0)) / 2, (top - (handle?.height ?: 0)) / 2, extra)
			collapse.at(w - pad - (collapse?.width ?: 0), top, extra)
			cover.at(lerp(pad0, pad, f), lerp((row - c0) / 2, top, f))
			barTitle.at(titleX, titleCy - (barTitle?.height ?: 0) / 2, 1f - fade(f, 0.4f, 0.6f))
			title.at(titleX, titleCy - (title?.height ?: 0) / 2, fade(f, 0.4f, 0.6f))
			seek.at(pad, seekY, extra)
			prev.at(playX - gap - (prev?.width ?: 0), playCy - (prev?.height ?: 0) / 2, extra)
			next.at(playX + playW + gap, playCy - (next?.height ?: 0) / 2, extra)
			play.at(playX, playY)
			actions.at(pad, transportY + transport + AudioGaps.small.roundToPx(), extra)
		}
	}
}
