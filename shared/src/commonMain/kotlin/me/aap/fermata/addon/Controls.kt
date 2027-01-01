package me.aap.fermata.addon

import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.flow.StateFlow
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.Player.State.Status

/** Stable holder: created once per service, never rebuilt on state emissions. */
@Stable
class PlayerControls(
	val service: PlaybackService,
	/** The only collector of [PlaybackService.state]; read it through [select]. */
	val state: State<Player.State>,
	val kind: StateFlow<MediaKind>,
	val hasNext: State<Boolean>,
	val hasPrev: State<Boolean>,
	val next: () -> Unit,
	val previous: () -> Unit,
	val stop: () -> Unit,
	val setSpeed: (Float) -> Unit,
	/** Persists the choice. */
	val setAudioTrack: (Int) -> Unit,
	/** Every panel attaches it to its play button, it takes focus when the controls show. */
	val playFocus: FocusRequester
) {
	/** A slice of [state]; readers recompose only when [slice] result changes. */
	@Composable
	fun <T> select(slice: (Player.State) -> T): State<T> = remember(this) { derivedStateOf { slice(state.value) } }

	fun playPause() {
		val status = state.value.status
		if (status == Status.Playing || status == Status.Buffering) service.pause() else service.resume()
	}
}

/** [Player]: over the video surface of the player route. [Dock]: docked by the app scaffold, bottom or end. */
enum class PanelSlot { Player, Dock }

/** Where and how a [PanelSlot.Dock] panel is shown. */
@Stable
class DockState(
	val side: Side,
	/** The owner list is visible, or no owner screen exists. */
	val expandable: Boolean,
	/** True = expanded; ignored when not [expandable] or [side] is [Side.End]. */
	val drag: AnchoredDraggableState<Boolean>,
	/** Navigates to the owner list or the player route. */
	val open: () -> Unit
) {
	enum class Side { Bottom, End }
}

/**
 * Playback controls, registered by `AddonContext.controlPanel`; see [resolve].
 * Read [PlaybackService.state] at the narrowest scope (position in the draw phase or one small label), so that position
 * ticks do not recompose the panel. No dialogs: they crash in the car, use `DropdownMenu`.
 */
interface ControlPanel {
	val slot: PanelSlot

	fun accepts(media: Playable, kind: MediaKind): Boolean

	/** [dock] is null in [PanelSlot.Player]. */
	@Composable
	fun Content(controls: PlayerControls, media: Playable, dock: DockState?, modifier: Modifier)
}

/**
 * Secondary action of the audio panel's action row, registered by `AddonContext.controlAction`, sorted by [order]
 * together with the built-in speed (10), audio track (20) and cast (30); stop is pinned last. [content] draws nothing when
 * not applicable, a chip or an icon button with a `DropdownMenu` otherwise.
 */
class ControlAction(val id: String, val order: Int, val content: @Composable PlayerControls.(Playable) -> Unit)

/** The built-in panels come first, so the later (addon) ones override them. */
fun List<ControlPanel>.resolve(slot: PanelSlot, media: Playable, kind: MediaKind) =
	lastOrNull { it.slot == slot && it.accepts(media, kind) }
