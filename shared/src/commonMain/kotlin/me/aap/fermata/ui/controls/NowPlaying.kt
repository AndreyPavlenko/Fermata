package me.aap.fermata.ui.controls

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.staticCompositionLocalOf
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PlaybackService

/** Playback seen by the screens; [lists] holds the parent ids of the composed media lists. */
@Stable
class NowPlaying(
	val service: PlaybackService,
	val current: State<Playable?>,
	val playing: State<Boolean>,
	/** The dock is settled expanded, the owner list follows the current track then. */
	val expanded: State<Boolean>
) {
	// A list: two screens are composed during navigation transitions.
	val lists = mutableStateListOf<String>()

	// The lists showing the subtitle pane.
	val subtitleLists = mutableStateListOf<String>()
}

val LocalNowPlaying = staticCompositionLocalOf<NowPlaying?> { null }

/** Whether the subtitle pane is shown in the list [id]; its screen then hides the top bar. */
@Composable
fun subtitlesShown(id: String?) = id != null && LocalNowPlaying.current?.subtitleLists?.contains(id) == true
