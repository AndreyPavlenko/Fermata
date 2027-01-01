package me.aap.fermata.ui.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.SubtitleScale
import me.aap.fermata.player.TrackId

/**
 * Text subtitles over the video view (Android only: on desktop the native surface paints over Compose): primary
 * white at the bottom of the letterboxed video, secondary yellow above it. Bitmap tracks are rendered by the player.
 * Not interactive, so gestures reach the video surface.
 */
@Composable
internal fun VideoSubtitleOverlay(service: PlaybackService, modifier: Modifier = Modifier) {
	// Casting: the receiver shows them, not this screen.
	val remote by service.remotePlayer.collectAsStateWithLifecycle()
	if (remote != null) return
	val state = service.state.collectAsStateWithLifecycle()
	val cues by service.subtitles.collectAsStateWithLifecycle()
	val current by service.current.collectAsStateWithLifecycle()
	val videoScale by service.videoScale.collectAsStateWithLifecycle()
	val now = rememberPlaybackClock(state)
	val text by remember {
		derivedStateOf {
			val s = state.value
			val p = s.currentPositionMs(now.value)
			listOf(s.subTrack, s.subTrack2).mapIndexed { i, t ->
				if (!s.isText(t)) "" else cues[i].let { c -> c.activeAt(p).joinToString("\n") { c[it].text } }
			}
		}
	}
	val (primary, secondary) = text
	if (primary.isEmpty() && secondary.isEmpty()) return
	val scale = MediaPrefs[current, SubtitleScale] / 100f
	BoxWithConstraints(modifier.fillMaxSize()) {
		val (vw, vh) = state.value.let { it.videoWidth to it.videoHeight }
		val density = LocalDensity.current
		val (w, h) = with(density) {
			videoScale.visibleSize(maxWidth.toPx(), maxHeight.toPx(), vw, vh).let { (w, h) -> w.toDp() to h.toDp() }
		}
		val size = with(density) { (h * 0.045f * scale).toSp() }.let { if (it.value < 12f) 12.sp else it }
		Box(Modifier.align(Alignment.Center).size(w, h)) {
			Column(
				Modifier.align(Alignment.BottomCenter).padding(horizontal = w * 0.05f, vertical = h * 0.04f),
				Arrangement.spacedBy(4.dp),
				Alignment.CenterHorizontally
			) {
				listOf(secondary to Color.Yellow, primary to Color.White).forEach { (t, color) ->
					if (t.isNotEmpty()) {
						Text(
							t,
							Modifier
								.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
								.padding(horizontal = 8.dp, vertical = 2.dp),
							color,
							fontSize = size,
							lineHeight = size * 1.2f,
							textAlign = TextAlign.Center
						)
					}
				}
			}
		}
	}
}

/** Text tracks only: bitmap ones are rendered by the player. */
private fun Player.State.isText(track: TrackId?) =
	track != null && (track.isGenerated || track.isTranslated || subTracks.firstOrNull { it.id == track }?.isText == true)
