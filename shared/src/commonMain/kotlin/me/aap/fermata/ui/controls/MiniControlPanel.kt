package me.aap.fermata.ui.controls

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_expand
import me.aap.fermata.addon.ControlPanel
import me.aap.fermata.addon.DockState
import me.aap.fermata.addon.PanelSlot
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.Playable
import me.aap.fermata.ui.focusRing
import org.jetbrains.compose.resources.stringResource

/**
 * Fallback dock: a floating card over the other screens, never expandable; the track or the chevron opens
 * [DockState.open]. Stop sits beside play/pause when there is room, else a long press on play/pause stops.
 */
object MiniControlPanel : ControlPanel {
	override val slot get() = PanelSlot.Dock

	override fun accepts(media: Playable, kind: MediaKind) = true

	@Composable
	override fun Content(controls: PlayerControls, media: Playable, dock: DockState?, modifier: Modifier) {
		val info = trackInfo(media)
		val seek = rememberSeek(controls, media)
		val colors = MaterialTheme.colorScheme
		Surface(
			modifier
				.padding(horizontal = 12.dp)
				.navigationBarsPadding()
				.padding(bottom = 8.dp)
				.fillMaxWidth(),
			shape = MaterialTheme.shapes.extraLarge,
			color = colors.surfaceContainerHigh,
			shadowElevation = 6.dp,
			border = BorderStroke(1.dp, colors.outlineVariant)
		) {
			BoxWithConstraints {
				val stop = maxWidth >= 360.dp
				Column {
					Box(
						Modifier
							.padding(horizontal = 24.dp)
							.padding(top = 6.dp)
							.fillMaxWidth()
							.height(3.dp)
							.progress(seek, colors.primary, colors.outlineVariant)
					)
					Row(Modifier.padding(8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
						val shape = MaterialTheme.shapes.large
						val body = Modifier.weight(1f).focusRing(shape).clip(shape)
						// The ring is the track's only focus indicator. A focusable leaf, not a clickable panel: focus
						// search never enters a focusable parent's buttons.
						CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
							Row(
								body
									.then(dock?.let { Modifier.clickable(role = Role.Button, onClick = it.open) } ?: Modifier)
									.padding(4.dp),
								Arrangement.spacedBy(12.dp),
								Alignment.CenterVertically
							) {
								PanelCover(info.cover, 48.dp, MaterialTheme.shapes.medium)
								PanelTitle(info.title, seek.timeline?.title ?: info.subtitle, Modifier.weight(1f))
							}
						}
						if (stop) StopButton(controls, 48, colors.secondaryContainer, colors.onSecondaryContainer)
						PlayButton(controls, Modifier.size(48.dp))
						dock?.let {
							PlayerIconButton(48, it.open, {}) {
								Icon(Icons.Filled.KeyboardArrowUp, stringResource(Res.string.player_expand), tint = colors.onSurfaceVariant)
							}
						}
					}
				}
			}
		}
	}
}
