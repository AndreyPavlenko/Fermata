package me.aap.fermata.ui.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_audio_options
import fermata.shared.generated.resources.player_fullscreen
import fermata.shared.generated.resources.player_fullscreen_exit
import fermata.shared.generated.resources.player_sub_track
import fermata.shared.generated.resources.player_video_options
import me.aap.fermata.addon.ControlPanel
import me.aap.fermata.addon.DockState
import me.aap.fermata.addon.PanelSlot
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.Playable
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.player.VideoMenu
import me.aap.fermata.ui.player.VideoUiState
import me.aap.fermata.ui.player.VideoViewModel
import me.aap.fermata.ui.theme.LocalThemeSpec
import me.aap.fermata.ui.theme.Theme
import org.jetbrains.compose.resources.stringResource

/** Controls of the video player; [vm] drives the video-only menus. */
class VideoControlPanel(private val vm: VideoViewModel) : ControlPanel {
	override val slot get() = PanelSlot.Player

	override fun accepts(media: Playable, kind: MediaKind) = true

	@Composable
	override fun Content(controls: PlayerControls, media: Playable, dock: DockState?, modifier: Modifier) {
		val ui by vm.ui.collectAsState()
		BoxWithConstraints(modifier.fillMaxWidth()) {
			val spec = LocalThemeSpec.current
			// Fullscreen controls lie on a black gradient over the video: light theme text would be unreadable.
			Theme(spec, ui.fullscreen || spec.isDark()) { Panel(controls, media, ui, maxWidth, maxHeight) }
		}
	}

	@Composable
	private fun Panel(controls: PlayerControls, media: Playable, ui: VideoUiState, width: Dp, height: Dp) {
		val videoFocus = remember { FocusRequester() }
		val audioFocus = remember { FocusRequester() }
		val subtitleFocus = remember { FocusRequester() }
		val castFocus = remember { FocusRequester() }
		val video by controls.select { it.videoTracks.isNotEmpty() }
		val subOn by controls.select { it.subTrack != null }
		val previous = remember { mutableStateOf<VideoMenu?>(null) }
		// A menu button gets the focus back when its menu closes.
		LaunchedEffect(ui.menu, ui.controlsVisible) {
			if (ui.menu == null && ui.controlsVisible) {
				when (previous.value) {
					VideoMenu.Video -> videoFocus
					VideoMenu.Audio -> audioFocus
					VideoMenu.Subtitle -> subtitleFocus
					VideoMenu.Cast -> castFocus
					null -> null
				}?.requestFocus()
			}
			previous.value = ui.menu
		}
		val info = trackInfo(media)
		val seek = rememberSeek(controls, media)
		val colors = MaterialTheme.colorScheme
		// Cast, Audio & Speed, video stream, subtitles and fullscreen: one tonal family (AGENTS.md "Player action groups").
		val actions: @Composable () -> Unit = {
			CastButton(video, Modifier.focusRequester(castFocus), vm::showCastMenu, ui.menu == VideoMenu.Cast)
			ActionIconButton(ui.menu == VideoMenu.Audio, vm::showAudioMenu, Modifier.focusRequester(audioFocus)) {
				Icon(Icons.Filled.Audiotrack, stringResource(Res.string.player_audio_options))
			}
			ActionIconButton(ui.menu == VideoMenu.Video, vm::showVideoMenu, Modifier.focusRequester(videoFocus)) {
				Icon(Icons.Filled.HighQuality, stringResource(Res.string.player_video_options))
			}
			ActionIconButton(subOn || ui.menu == VideoMenu.Subtitle, vm::showSubMenu, Modifier.focusRequester(subtitleFocus)) {
				Icon(Icons.Filled.ClosedCaption, stringResource(Res.string.player_sub_track))
			}
			ActionIconButton(ui.fullscreen, vm::toggleFullscreen) {
				Icon(
					if (ui.fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
					stringResource(if (ui.fullscreen) Res.string.player_fullscreen_exit else Res.string.player_fullscreen)
				)
			}
		}
		val wide = width >= 600.dp
		val compact = height < 420.dp
		val compactActions = compact && width >= 480.dp
		val car = LocalCarKeyboard.current != null
		val gap = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
		Column(
			Modifier
				.fillMaxWidth()
				.background(
					Brush.verticalGradient(
						if (ui.fullscreen) {
							listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))
						} else {
							listOf(colors.surfaceContainer, colors.surfaceContainerLow)
						}
					)
				).navigationBarsPadding()
				.padding(horizontal = 16.dp, vertical = if (compact) 8.dp else 12.dp),
			Arrangement.spacedBy(4.dp)
		) {
			if (!compact) {
				Row(Modifier.fillMaxWidth(), gap, Alignment.CenterVertically) {
					info.cover?.let { PanelCover(it, 48.dp, MaterialTheme.shapes.small, Modifier.padding(end = 4.dp)) }
					PanelTitle(info.title, seek.timeline?.title ?: info.subtitle, Modifier.weight(1f))
					if (wide) actions()
				}
			}
			if ((!compact && !wide) || (compact && !compactActions)) {
				Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), gap, Alignment.CenterVertically) {
					actions()
				}
			}
			SeekBlock(
				seek,
				colors = SliderDefaults.colors(inactiveTrackColor = colors.surfaceContainerHighest),
				textColor = colors.onSurfaceVariant,
				onDrag = vm::showControls
			)
			// The desktop volume takes the last quarter, the transport stays centered in the middle half.
			val volume = !getPlatform().isAndroid && !compactActions && width >= 720.dp
			val btn = if (car) 56 else 48
			val play = if (car) DpSize(64.dp, 56.dp) else DpSize(56.dp, 56.dp)
			val transportGap = if (compactActions) 8.dp else 12.dp
			val seekRoom = play.width + (btn * 4).dp + transportGap * 4
			val stopRoom = seekRoom + 56.dp + transportGap
			Row(
				Modifier.fillMaxWidth(),
				if (compactActions) Arrangement.spacedBy(12.dp) else Arrangement.Start,
				Alignment.CenterVertically
			) {
				if (volume) Spacer(Modifier.weight(1f))
				BoxWithConstraints(Modifier.weight(if (volume) 2f else 1f)) {
					Transport(
						controls,
						seek,
						btn,
						colors.onSurface,
						seekButtons = maxWidth >= seekRoom,
						stop = maxWidth >= stopRoom,
						arrangement = Arrangement.spacedBy(
							transportGap,
							if (compactActions) Alignment.Start else Alignment.CenterHorizontally
						),
						play = play,
						onUse = vm::showControls
					)
				}
				if (compactActions) {
					Row(Modifier.horizontalScroll(rememberScrollState()), gap, Alignment.CenterVertically) { actions() }
				}
				if (volume) VolumeRow(controls, Modifier.weight(1f))
			}
		}
	}
}
