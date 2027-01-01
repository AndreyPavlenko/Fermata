package me.aap.fermata.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.cast
import fermata.shared.generated.resources.cast_stop
import fermata.shared.generated.resources.close
import fermata.shared.generated.resources.nav_back
import fermata.shared.generated.resources.player_audio_delay
import fermata.shared.generated.resources.player_audio_delay_ms
import fermata.shared.generated.resources.player_audio_options
import fermata.shared.generated.resources.player_audio_track
import fermata.shared.generated.resources.player_live
import fermata.shared.generated.resources.player_no_audio_tracks
import fermata.shared.generated.resources.player_no_video_tracks
import fermata.shared.generated.resources.player_speed
import fermata.shared.generated.resources.player_sub_generate
import fermata.shared.generated.resources.player_sub_generate_failed
import fermata.shared.generated.resources.player_sub_off
import fermata.shared.generated.resources.player_sub_translate
import fermata.shared.generated.resources.player_subtitles
import fermata.shared.generated.resources.player_video_options
import fermata.shared.generated.resources.player_video_scale
import fermata.shared.generated.resources.player_video_scale_16_9
import fermata.shared.generated.resources.player_video_scale_4_3
import fermata.shared.generated.resources.player_video_scale_best_fit
import fermata.shared.generated.resources.player_video_scale_fill
import fermata.shared.generated.resources.player_video_scale_original
import fermata.shared.generated.resources.player_video_scale_stretch
import fermata.shared.generated.resources.player_video_track
import fermata.shared.generated.resources.settings_reset
import fermata.shared.generated.resources.video_close
import fermata.shared.generated.resources.video_error
import fermata.shared.generated.resources.video_retry
import kotlin.math.round
import kotlinx.coroutines.delay
import me.aap.fermata.addon.ControlPanel
import me.aap.fermata.addon.PanelSlot
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.addon.resolve
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.keepScreenOn
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.player.Player
import me.aap.fermata.player.SurfaceContent
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.VideoScale
import me.aap.fermata.player.VideoSurface
import me.aap.fermata.ui.LocalKeyboardMode
import me.aap.fermata.ui.component.LocalBack
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.controls.ActionPill
import me.aap.fermata.ui.controls.CastingLabel
import me.aap.fermata.ui.controls.LocalCaster
import me.aap.fermata.ui.controls.PlainRipple
import me.aap.fermata.ui.controls.SubMenu
import me.aap.fermata.ui.controls.VideoSubtitleOverlay
import me.aap.fermata.ui.controls.actionSize
import me.aap.fermata.ui.controls.label
import me.aap.fermata.ui.controls.subtitleChoices
import me.aap.fermata.ui.controls.trackInfo
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.LocalThemeSpec
import me.aap.fermata.ui.theme.Theme
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Shows [media], opening it is up to the caller. */
@Composable
fun MediaPlayer(
	media: Playable,
	vm: VideoViewModel,
	controls: PlayerControls,
	panels: List<ControlPanel>,
	surfaceContent: SurfaceContent,
	modifier: Modifier = Modifier
) {
	val ui by vm.ui.collectAsStateWithLifecycle()
	val playing by controls.select { it.isPlaying }
	val failed by controls.select { it.status == Player.State.Status.Error }
	val error by controls.select { it.error }
	val kind by controls.kind.collectAsStateWithLifecycle()
	val panel = panels.resolve(PanelSlot.Player, media, kind)
	val video = kind != MediaKind.Audio
	LaunchedEffect(media.id) { vm.showControls() }
	DisposableEffect(playing) {
		keepScreenOn(playing)
		onDispose { keepScreenOn(false) }
	}
	val overlay =
		getPlatform().videoOverlaySupported
	val translationError by vm.playbackService.translationError.collectAsStateWithLifecycle()
	val subtitleError = controls.select { it.subtitleError }.value ?: translationError
	val keyboard = LocalKeyboardMode.current.active
	HandleBack {
		when {
			ui.menu != null -> vm.closeMenu()
			keyboard && ui.controlsVisible -> vm.hideControls()
			ui.fullscreen -> vm.exitFullscreen()
			else -> return@HandleBack false
		}
		true
	}
	BoxWithConstraints(modifier.fillMaxSize()) {
		val optionFocus = remember { FocusRequester() }
		// The options are a right pane where the video keeps enough width, a bottom sheet otherwise.
		val side = maxWidth >= if (overlay) 600.dp else 680.dp
		val sheet =
			Modifier.fillMaxWidth().then(
				if (overlay) {
					Modifier.heightIn(max = maxHeight * 0.55f)
				} else {
					// Docked below the video: at most half of the space they share.
					Modifier.layout { measurable, constraints ->
						val p = measurable.measure(constraints.copy(maxHeight = constraints.maxHeight / 2))
						layout(p.width, p.height) { p.place(0, 0) }
					}
				}
			)
		LaunchedEffect(ui.menu, ui.controlsVisible) {
			if (ui.menu != null) {
				val _ = runCatching { optionFocus.requestFocus() }
			}
		}
		LaunchedEffect(ui.controlsVisible, keyboard) {
			if (ui.controlsVisible && ui.menu == null && keyboard) controls.playFocus.requestFocus()
		}
		val playerInput =
			Modifier.pointerInput(vm) {
				awaitPointerEventScope {
					while (true) {
						val e = awaitPointerEvent(PointerEventPass.Initial)
						if (e.type == PointerEventType.Release || e.changes.any { it.pressed }) vm.keepControls()
					}
				}
			}
		val shown = ui.menu != null || ui.controlsVisible
		// Swapped with a preview by activatePip: the surfaces follow, the pipelines play on.
		val main by vm.player.collectAsStateWithLifecycle()
		val surface: @Composable () -> Unit = {
			if (video) {
				VideoSurface(
					surfaceContent,
					main,
					Modifier.fillMaxSize(),
					onClick = vm::onVideoClick,
					onDoubleClick = vm::toggleFullscreen,
					onScroll = vm::onVideoScroll
				)
			}
		}
		val top: @Composable () -> Unit = { if (shown) TopStrip(media, controls, overlay) }
		val deck: @Composable () -> Unit = {
			// Low enough for the compact panel: a docked sheet and the video need the height.
			val docked = !overlay && !side && ui.menu != null
			if (shown) panel?.Content(controls, media, null, if (docked) Modifier.heightIn(max = 400.dp) else Modifier)
		}
		val pips: @Composable ColumnScope.() -> Unit = {
			if (ui.pipPlayers.isNotEmpty()) {
				PipStrip(ui.pipPlayers, vm, surfaceContent, Modifier.align(Alignment.End).padding(8.dp))
			}
		}
		val pane: @Composable () -> Unit = {
			ui.menu?.let {
				VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
				VideoOptions(it, optionFocus, vm, Modifier.width(360.dp).fillMaxHeight())
			}
		}
		val bottomSheet: @Composable () -> Unit = { if (!side) ui.menu?.let { VideoOptions(it, optionFocus, vm, sheet) } }
		if (overlay) {
			Box(Modifier.fillMaxSize().then(playerInput)) {
				surface()
				if (video) VideoSubtitleOverlay(vm.playbackService)
				CastingLabel(Modifier.align(Alignment.Center))
				Column(Modifier.fillMaxSize()) {
					top()
					SubtitleErrorLabel(subtitleError, Modifier.align(Alignment.CenterHorizontally))
					pips()
					// Options live inside the weighted middle slot so top() and deck() always keep their natural height.
					Box(Modifier.weight(1f).fillMaxWidth()) {
						if (side) {
							Row(Modifier.align(Alignment.CenterEnd).fillMaxHeight()) { pane() }
						} else {
							Box(Modifier.align(Alignment.BottomCenter)) { bottomSheet() }
						}
					}
					deck()
				}
				if (failed) {
					Box(
						Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)),
						contentAlignment = Alignment.Center
					) {
						PlaybackError(error, vm::retry, controls.stop, Modifier.padding(16.dp).widthIn(max = 420.dp))
					}
				}
			}
		} else {
			// The heavyweight video surface paints over anything it overlaps: the chrome and the options are docked
			// around it, never over it (AGENTS.md "Desktop native surfaces").
			Row(Modifier.fillMaxSize().then(playerInput)) {
				Column(Modifier.weight(1f).fillMaxHeight()) {
					top()
					SubtitleErrorLabel(subtitleError, Modifier.align(Alignment.CenterHorizontally))
					CastingLabel(Modifier.align(Alignment.CenterHorizontally))
					pips()
					Column(Modifier.weight(1f).fillMaxWidth()) {
						Box(Modifier.weight(1f).fillMaxWidth()) { surface() }
						bottomSheet()
					}
					deck()
					if (failed) {
						PlaybackError(error, vm::retry, controls.stop, Modifier.fillMaxWidth().padding(12.dp))
					}
				}
				if (side) pane()
			}
		}
	}
}

/** Back, the live badge, the title and the current video stream; a scrim over the video where it is an [overlay]. */
@Composable
private fun TopStrip(media: Playable, controls: PlayerControls, overlay: Boolean) {
	val spec = LocalThemeSpec.current
	// Over the video, light theme text would be unreadable.
	Theme(spec, overlay || spec.isDark()) {
		val colors = MaterialTheme.colorScheme
		Row(
			Modifier
				.fillMaxWidth()
				.background(
					if (overlay) {
						Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent))
					} else {
						SolidColor(colors.surfaceContainer)
					}
				).statusBarsPadding()
				.padding(horizontal = 16.dp, vertical = 8.dp),
			Arrangement.spacedBy(12.dp),
			Alignment.CenterVertically
		) {
			LocalBack.current?.let {
				val shape = MaterialTheme.shapes.medium
				PlainRipple {
					FilledTonalIconButton(it, Modifier.focusRing(shape).size(actionSize()), shape = shape) {
						Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.nav_back))
					}
				}
			}
			val timeline by controls.service.timeline.collectAsStateWithLifecycle()
			if (media.live && timeline?.live != false) {
				Tag("● " + stringResource(Res.string.player_live), colors.errorContainer, colors.onErrorContainer)
			}
			Text(
				trackInfo(media).title,
				Modifier.weight(1f),
				colors.onSurface,
				style = MaterialTheme.typography.titleMedium,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis
			)
			if (LocalCarKeyboard.current == null) {
				val stream by controls.select { it.videoTracks.getOrNull(it.videoTrack) }
				stream?.let { Tag(it, colors.surfaceContainerHighest, colors.onSurfaceVariant) }
			}
		}
	}
}

@Composable
private fun Tag(text: String, container: Color, content: Color) = Text(
	text,
	Modifier.background(container, MaterialTheme.shapes.extraSmall).padding(horizontal = 8.dp, vertical = 2.dp),
	content,
	style = MaterialTheme.typography.labelMedium.tnum,
	maxLines = 1
)

@Composable
private fun SubtitleErrorLabel(message: String?, modifier: Modifier) {
	var visible by remember(message) { mutableStateOf(message != null) }
	LaunchedEffect(message) {
		delay(5000)
		visible = false
	}
	if (visible && message != null) {
		Text(
			stringResource(Res.string.player_sub_generate_failed, message),
			modifier.padding(8.dp).background(MaterialTheme.colorScheme.surface).padding(8.dp),
			color = MaterialTheme.colorScheme.onSurface
		)
	}
}

@Composable
internal fun PlaybackError(message: String?, onRetry: () -> Unit, onClose: () -> Unit, modifier: Modifier) {
	val focus = remember { FocusRequester() }
	LaunchedEffect(Unit) { focus.requestFocus() }
	val colors = MaterialTheme.colorScheme
	Surface(
		modifier = modifier,
		shape = MaterialTheme.shapes.large,
		color = colors.surfaceContainerHigh,
		border = BorderStroke(1.dp, colors.outlineVariant)
	) {
		Column(
			Modifier.padding(24.dp),
			horizontalAlignment = Alignment.CenterHorizontally,
			verticalArrangement = Arrangement.spacedBy(8.dp)
		) {
			Text(
				stringResource(Res.string.video_error),
				color = colors.onSurface,
				style = MaterialTheme.typography.titleMedium
			)
			message?.let {
				Text(
					it,
					color = colors.onSurfaceVariant,
					style = MaterialTheme.typography.bodyMedium,
					textAlign = TextAlign.Center,
					maxLines = 4,
					overflow = TextOverflow.Ellipsis
				)
			}
			Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
				Button(
					onClick = onRetry,
					modifier = Modifier.focusRing(ButtonDefaults.shape).focusRequester(focus)
				) { Text(stringResource(Res.string.video_retry)) }
				OutlinedButton(
					onClick = onClose,
					modifier = Modifier.focusRing(ButtonDefaults.shape)
				) { Text(stringResource(Res.string.video_close)) }
			}
		}
	}
}

internal fun VideoScale.label(): StringResource = when (this) {
	VideoScale.BestFit -> Res.string.player_video_scale_best_fit
	VideoScale.Fill -> Res.string.player_video_scale_fill
	VideoScale.Stretch -> Res.string.player_video_scale_stretch
	VideoScale.Original -> Res.string.player_video_scale_original
	VideoScale.Ratio4x3 -> Res.string.player_video_scale_4_3
	VideoScale.Ratio16x9 -> Res.string.player_video_scale_16_9
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoOptions(menu: VideoMenu, focus: FocusRequester, vm: VideoViewModel, modifier: Modifier) = PlainRipple {
	val service = vm.playbackService
	val gs by service.state.collectAsStateWithLifecycle()
	val whisperProgress by service.whisperProgress.collectAsStateWithLifecycle()
	val translateProgress by service.translateProgress.collectAsStateWithLifecycle()
	val videoScale by vm.videoScale.collectAsStateWithLifecycle()
	val colors = MaterialTheme.colorScheme
	Column(modifier.background(colors.surfaceContainerHigh)) {
		Row(
			Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
			verticalAlignment = Alignment.CenterVertically
		) {
			Text(
				stringResource(
					when (menu) {
						VideoMenu.Video -> Res.string.player_video_options
						VideoMenu.Audio -> Res.string.player_audio_options
						VideoMenu.Subtitle -> Res.string.player_subtitles
						VideoMenu.Cast -> Res.string.cast
					}
				),
				Modifier.weight(1f),
				colors.onSurface,
				style = MaterialTheme.typography.titleMedium
			)
			if (menu == VideoMenu.Audio) {
				OutlinedButton({
					vm.setSpeed(1f)
					vm.setAudioDelay(0)
				}, Modifier.focusRing(ButtonDefaults.outlinedShape), gs.speed != 1f || gs.audioDelayMs != 0L) {
					Icon(Icons.Filled.Refresh, null, Modifier.size(ButtonDefaults.IconSize))
					Spacer(Modifier.width(ButtonDefaults.IconSpacing))
					Text(stringResource(Res.string.settings_reset))
				}
			}
			IconButton(vm::closeMenu, Modifier.focusRing(CircleShape)) {
				Icon(Icons.Filled.Close, stringResource(Res.string.close))
			}
		}
		HorizontalDivider(color = colors.outlineVariant)
		Column(
			Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
			Arrangement.spacedBy(8.dp)
		) {
			when (menu) {
				VideoMenu.Video -> {
					Heading(stringResource(Res.string.player_video_scale))
					FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
						VideoScale.entries.forEachIndexed { index, scale ->
							VideoOption(
								stringResource(scale.label()),
								videoScale == scale,
								if (index == 0) Modifier.focusRequester(focus) else Modifier
							) { vm.setVideoScale(scale) }
						}
					}
					Heading(stringResource(Res.string.player_video_track), Modifier.padding(top = 8.dp))
					if (gs.videoTracks.isEmpty()) {
						Text(
							stringResource(Res.string.player_no_video_tracks),
							color = colors.onSurfaceVariant
						)
					}
					FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
						if (gs.videoTracks.isNotEmpty() && gs.audioTracks.isNotEmpty()) {
							VideoOption(stringResource(Res.string.player_sub_off), gs.videoTrack == -1) {
								vm.setVideoTrack(-1)
								vm.closeMenu()
							}
						}
						gs.videoTracks.forEachIndexed { index, label ->
							VideoOption(label, gs.videoTrack == index) {
								vm.setVideoTrack(index)
								vm.closeMenu()
							}
						}
					}
				}

				VideoMenu.Audio -> {
					Heading(stringResource(Res.string.player_audio_track))
					if (gs.audioTracks.isEmpty()) {
						Text(
							stringResource(Res.string.player_no_audio_tracks),
							color = colors.onSurfaceVariant
						)
					}
					Column(Modifier.selectableGroup(), Arrangement.spacedBy(8.dp)) {
						gs.audioTracks.forEachIndexed { i, t ->
							val on = gs.audioTrack == t.index
							val shape = MaterialTheme.shapes.medium
							val fg = if (on) colors.onPrimaryContainer else colors.onSurface
							Row(
								Modifier
									.fillMaxWidth()
									.then(if (i == 0) Modifier.focusRequester(focus) else Modifier)
									.focusRing(shape)
									.clip(shape)
									.background(if (on) colors.primaryContainer else colors.surfaceContainer)
									.border(1.dp, if (on) colors.primary else colors.outlineVariant, shape)
									.selectable(on, role = Role.RadioButton) { vm.setAudioTrack(t.index) }
									.padding(horizontal = 16.dp, vertical = 10.dp),
								verticalAlignment = Alignment.CenterVertically
							) {
								Column(Modifier.weight(1f)) {
									Text(
										t.name.ifEmpty { t.lang }.ifEmpty { "#${t.index + 1}" },
										color = fg,
										style = MaterialTheme.typography.bodyLarge,
										maxLines = 1,
										overflow = TextOverflow.Ellipsis
									)
									listOfNotNull(t.lang.takeIf { t.name.isNotEmpty() }, t.codec)
										.filter { it.isNotEmpty() }
										.joinToString(" · ")
										.takeIf { it.isNotEmpty() }
										?.let { Text(it, color = fg.copy(alpha = 0.75f), style = MaterialTheme.typography.bodySmall, maxLines = 1) }
								}
								RadioButton(on, null)
							}
						}
					}
					val speed = gs.speed
					Heading(stringResource(Res.string.player_speed, speed.toString()), Modifier.padding(top = 8.dp))
					FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
						listOf(0.75f, 1f, 1.25f, 1.5f, 2f).forEachIndexed { i, p ->
							VideoOption(
								"$p×",
								speed == p,
								if (i == 0 &&
									gs.audioTracks.isEmpty()
								) {
									Modifier.focusRequester(focus)
								} else {
									Modifier
								}
							) {
								vm.setSpeed(p)
							}
						}
					}
					val step = { d: Float -> vm.setSpeed((round((speed + d) * 20) / 20f).coerceIn(0.25f, 5f)) }
					Stepper("−0.05", "$speed×", "+0.05", { step(-0.05f) }, { step(0.05f) })
					Heading(stringResource(Res.string.player_audio_delay), Modifier.padding(top = 8.dp))
					val delayState =
						remember(gs.uri, gs.audioDelayMs) {
							SliderState(gs.audioDelayMs.toFloat().coerceIn(-MAX_DELAY, MAX_DELAY), trackRange = -MAX_DELAY..MAX_DELAY)
						}
					// Bipolar: the active track grows from the neutral center (0ms) to the thumb.
					val sliderColors = SliderDefaults.colors()
					Slider(
						state = delayState,
						onValueChange = { delayState.value = it },
						onValueChangeFinished = { vm.setAudioDelay(delayState.value.toLong()) },
						colors = sliderColors,
						track = { s ->
							Canvas(Modifier.fillMaxWidth().height(16.dp)) {
								val r = size.height / 2
								val center = size.width / 2
								val frac = s.coercedValueAsFraction
								val x = r + (size.width - size.height) * frac
								drawLine(
									sliderColors.inactiveTrackColor,
									Offset(r, r),
									Offset(size.width - r, r),
									size.height,
									StrokeCap.Round
								)
								drawLine(sliderColors.activeTrackColor, Offset(center, r), Offset(x, r), size.height)
								drawLine(
									colors.onSurfaceVariant.copy(alpha = 0.5f),
									Offset(center, 2.dp.toPx()),
									Offset(
										center,
										size.height - 2.dp.toPx()
									),
									2.dp.toPx(),
									StrokeCap.Round
								)
							}
						}
					)
					Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
						val max = MAX_DELAY.toInt()
						listOf("−$max", "0", "+$max").forEach {
							Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall.tnum)
						}
					}
					val shift = { d: Long ->
						vm.setAudioDelay((gs.audioDelayMs + d).coerceIn(-MAX_DELAY.toLong(), MAX_DELAY.toLong()))
					}
					Stepper("−50", stringResource(Res.string.player_audio_delay_ms, delayState.value.toLong()), "+50", {
						shift(-50)
					}, { shift(50) })
				}

				VideoMenu.Subtitle -> {
					// Submenus of Generate and Translate, shown in place of the tracks.
					var sub by remember { mutableStateOf<SubMenu?>(null) }
					LaunchedEffect(sub) {
						if (sub != null) {
							val _ = runCatching { focus.requestFocus() }
						}
					}
					val choices = subtitleChoices(service) { m -> sub = m }
					sub?.let {
						Text(
							it.title,
							Modifier.padding(bottom = 6.dp),
							color = MaterialTheme.colorScheme.onSurfaceVariant,
							style = MaterialTheme.typography.labelMedium
						)
					}
					FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
						sub?.let { m ->
							m.labels.forEachIndexed { i, l ->
								VideoOption(l, i == m.checked, if (i == 0) Modifier.focusRequester(focus) else Modifier) { m.pick(i) }
							}
							return@FlowRow
						}
						val shown = { track: TrackId -> gs.subTrack == track || gs.subTrack2 == track }
						val translated = gs.subTrack?.isTranslated == true || gs.subTrack2?.isTranslated == true
						val progress = { label: String, percent: Int? -> percent?.let { "$label ($it%)" } ?: label }
						VideoOption(
							stringResource(Res.string.player_sub_off),
							gs.subTrack == null,
							Modifier.focusRequester(focus)
						) {
							vm.setSubTracks(null)
							vm.closeMenu()
						}
						VideoOption(
							progress(stringResource(Res.string.player_sub_generate), whisperProgress),
							shown(TrackId.Generated)
						) {
							if (shown(TrackId.Generated)) vm.toggleSubTrack(TrackId.Generated) else choices.generate()
						}
						VideoOption(progress(stringResource(Res.string.player_sub_translate), translateProgress), translated) {
							if (translated) service.hideTranslation() else choices.translate()
						}
						gs.subTracks.forEachIndexed { i, track ->
							// Options keep the menu open so a second track can be paired.
							VideoOption(track.label(i), shown(track.id)) { vm.toggleSubTrack(track.id) }
						}
					}
				}

				VideoMenu.Cast -> {
					val caster = LocalCaster.current
					if (caster != null) {
						val devices by caster.devices.collectAsStateWithLifecycle()
						val target by caster.target.collectAsStateWithLifecycle()
						FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
							target?.let { t ->
								VideoOption(
									stringResource(Res.string.cast_stop, t.name),
									false,
									Modifier.focusRequester(focus)
								) {
									caster.cast(null)
									vm.closeMenu()
								}
							}
							(if (gs.videoTracks.isNotEmpty()) devices.filter { it.video } else devices)
								.filter { it.id != target?.id }
								.forEachIndexed { index, device ->
									VideoOption(
										device.name,
										false,
										if (index == 0 && target == null) Modifier.focusRequester(focus) else Modifier
									) {
										caster.cast(device)
										vm.closeMenu()
									}
								}
						}
					}
				}
			}
		}
	}
}

private const val MAX_DELAY = 3000f

@Composable
private fun Heading(text: String, modifier: Modifier = Modifier) =
	Text(text, modifier, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge.tnum)

/** [minus] and [plus] pills around the [value]. */
@Composable
private fun Stepper(minus: String, value: String, plus: String, onMinus: () -> Unit, onPlus: () -> Unit) = Row(
	Modifier
		.fillMaxWidth()
		.border(
			1.dp,
			MaterialTheme.colorScheme.outlineVariant,
			MaterialTheme.shapes.medium
		).padding(4.dp),
	verticalAlignment = Alignment.CenterVertically
) {
	ActionPill(minus, false, onMinus)
	Text(
		value,
		Modifier.weight(1f),
		MaterialTheme.colorScheme.onSurface,
		style = MaterialTheme.typography.titleSmall.tnum,
		textAlign = TextAlign.Center,
		maxLines = 1
	)
	ActionPill(plus, false, onPlus)
}

@Composable
private fun VideoOption(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
	FilterChip(
		selected = selected,
		onClick = onClick,
		modifier = modifier.focusRing(FilterChipDefaults.shape),
		label = { Text(label) },
		leadingIcon =
			if (selected) {
				{ Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }
			} else {
				null
			}
	)
}

@Composable
private fun PipStrip(pips: List<Player>, vm: VideoViewModel, surfaceContent: SurfaceContent, modifier: Modifier) {
	LazyRow(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
		items(pips) { pip ->
			val ps by pip.state.collectAsStateWithLifecycle()
			Box(
				Modifier
					.size(width = 120.dp, height = 68.dp)
					.clip(MaterialTheme.shapes.extraSmall)
					.background(Color.Black)
					.clickable { vm.activatePip(pip) }
			) {
				VideoSurface(surfaceContent, pip, Modifier.fillMaxSize())
				if (!ps.isPlaying) {
					Icon(
						Icons.Filled.PlayCircle,
						null,
						tint = MaterialTheme.colorScheme.onSurface.copy(0.7f),
						modifier = Modifier.align(Alignment.Center)
					)
				}
			}
		}
	}
}
