package me.aap.fermata.ui.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_sub_hide
import fermata.shared.generated.resources.player_sub_show
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import me.aap.fermata.media.MediaKind
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.SubCue
import org.jetbrains.compose.resources.stringResource

/**
 * Subtitle phrases of the audio playback over the owner list of [currentId]: one list per selected slot, side by side
 * when wide. Hiding keeps the subtitles running and resets on a new track. Position is read only in derived states.
 */
@Composable
internal fun BoxScope.SubtitlePane(service: PlaybackService, currentId: String?, list: String?) {
	val kind by service.kind.collectAsStateWithLifecycle()
	val state = service.state.collectAsStateWithLifecycle()
	val slots by remember { derivedStateOf { state.value.let { (it.subTrack != null) to (it.subTrack2 != null) } } }
	if (kind != MediaKind.Audio || !slots.first) return
	var shown by remember(currentId) { mutableStateOf(true) }
	val subtitleLists = LocalNowPlaying.current?.subtitleLists
	DisposableEffect(shown, list) {
		if (shown) list?.let { subtitleLists?.add(it) }
		onDispose { list?.let { subtitleLists?.remove(it) } }
	}
	if (!shown) {
		IconButton({ shown = true }, Modifier.align(Alignment.TopEnd)) {
			Icon(Icons.Filled.ClosedCaption, stringResource(Res.string.player_sub_show))
		}
		return
	}
	val cues by service.subtitles.collectAsStateWithLifecycle()
	val now = rememberPlaybackClock(state)
	val playing by remember { derivedStateOf { state.value.isPlaying } }
	// Not the platform keepScreenOn(): its flag is not counted, a pane leaving in a transition would clear it for the next.
	val awake = if (playing) Modifier.keepScreenOn() else Modifier
	BoxWithConstraints(awake.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
		val wide = maxWidth > maxHeight
		Row(Modifier.fillMaxSize()) {
			val m = Modifier.weight(1f).fillMaxHeight()
			when {
				slots.second && wide -> PairedCueList(cues[0], cues[1], state, now, service, m)

				slots.second -> Column(m) {
					CueList(cues[0], state, now, service, Modifier.weight(1f))
					CueList(cues[1], state, now, service, Modifier.weight(1f))
				}

				else -> CueList(cues[0], state, now, service, m)
			}
			IconButton({ shown = false }) {
				Icon(Icons.Filled.VisibilityOff, stringResource(Res.string.player_sub_hide))
			}
		}
	}
}

@Composable
private fun CueList(
	cues: List<SubCue>,
	state: State<Player.State>,
	now: State<Long>,
	service: PlaybackService,
	modifier: Modifier
) {
	val list = rememberLazyListState()
	val current by currentCue(cues, state, now)
	FollowCue(cues.firstOrNull(), current, list)
	LazyColumn(modifier.fillMaxSize(), list) {
		// No key: any cue field may repeat within a slot, and a custom key must be Bundle-saveable on Android.
		itemsIndexed(cues) { i, c ->
			CueText(
				c.text,
				i == current,
				Modifier.fillMaxWidth().clickable { if (state.value.durationMs > 0) service.seekTo(c.startMs) }
			)
		}
	}
}

@Composable
private fun PairedCueList(
	primary: List<SubCue>,
	secondary: List<SubCue>,
	state: State<Player.State>,
	now: State<Long>,
	service: PlaybackService,
	modifier: Modifier
) {
	val list = rememberLazyListState()
	val rows = remember(primary, secondary) { pairCues(primary, secondary) }
	val current by remember(rows) { derivedStateOf { rows.activeRowAt(state.value.currentPositionMs(now.value)) } }
	FollowCue(rows.firstOrNull(), current, list)
	LazyColumn(modifier.fillMaxSize(), list) {
		// No key: any cue field may repeat within a slot, and a custom key must be Bundle-saveable on Android.
		itemsIndexed(rows) { i, (a, b) ->
			val on = i == current
			Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
				CueCell(a, on, state, service, Modifier.weight(1f).fillMaxHeight())
				CueCell(b, on, state, service, Modifier.weight(1f).fillMaxHeight())
			}
		}
	}
}

@Composable
private fun CueCell(
	cue: SubCue?,
	on: Boolean,
	state: State<Player.State>,
	service: PlaybackService,
	modifier: Modifier
) = if (cue != null) {
	CueText(cue.text, on, modifier.clickable { if (state.value.durationMs > 0) service.seekTo(cue.startMs) })
} else {
	Spacer(modifier)
}

@Composable
private fun FollowCue(resetKey: Any?, current: Int, list: LazyListState) {
	val latestCurrent = rememberUpdatedState(current)
	// Follows playback unless the user scrolls or has scrolled away from the followed phrase; resets on refill.
	LaunchedEffect(resetKey) {
		var followed = -1
		var auto = false
		snapshotFlow { latestCurrent.value.takeIf { it >= 0 && it < list.layoutInfo.totalItemsCount } }
			.filterNotNull()
			.distinctUntilChanged()
			.collectLatest { target ->
				if (!auto && list.isScrollInProgress) return@collectLatest
				if (followed < 0 || auto ||
					list.layoutInfo.visibleItemsInfo.any { it.index == followed || it.index in target - 1..target }
				) {
					auto = true
					try {
						list.animateScrollToItem(target)
						followed = target
						auto = false
					} catch (e: CancellationException) {
						// User scroll interrupts the mutation without cancelling collectLatest; a newer target cancels it.
						if (!currentCoroutineContext().isActive) throw e
						followed = target
						auto = false
					}
				}
			}
	}
}

/** Pairs two start-sorted cue lists into aligned rows: overlapping cues share a row, unmatched cues get a blank cell. */
internal fun pairCues(a: List<SubCue>, b: List<SubCue>): List<Pair<SubCue?, SubCue?>> {
	val rows = ArrayList<Pair<SubCue?, SubCue?>>(maxOf(a.size, b.size))
	var i = 0
	var j = 0
	while (i < a.size && j < b.size) {
		val x = a[i]
		val y = b[j]
		when {
			x.endMs <= y.startMs -> {
				rows += x to null
				i++
			}

			y.endMs <= x.startMs -> {
				rows += null to y
				j++
			}

			else -> {
				rows += x to y
				i++
				j++
			}
		}
	}
	while (i < a.size) rows += a[i++] to null
	while (j < b.size) rows += null to b[j++]
	return rows
}

/** Index of the first paired row active at [posMs], -1 if none; scans at most 32 rows back. */
internal fun List<Pair<SubCue?, SubCue?>>.activeRowAt(posMs: Long): Int {
	fun Pair<SubCue?, SubCue?>.start() = minOf(first?.startMs ?: Long.MAX_VALUE, second?.startMs ?: Long.MAX_VALUE)
	fun Pair<SubCue?, SubCue?>.end() = maxOf(first?.endMs ?: Long.MIN_VALUE, second?.endMs ?: Long.MIN_VALUE)
	var lo = 0
	var hi = size
	while (lo < hi) {
		val m = (lo + hi) ushr 1
		if (this[m].start() <= posMs) lo = m + 1 else hi = m
	}
	return (maxOf(0, lo - 32)..<lo).firstOrNull { this[it].end() > posMs } ?: -1
}

/** Index of the cue at the position extrapolated to [now], -1 if none. */
@Composable
private fun currentCue(cues: List<SubCue>, state: State<Player.State>, now: State<Long>) = remember(cues) {
	derivedStateOf { cues.activeAt(state.value.currentPositionMs(now.value)).firstOrNull() ?: -1 }
}

/** Indices of the start-sorted cues active at [posMs], ascending; scans at most 32 cues back, as the native overlay. */
internal fun List<SubCue>.activeAt(posMs: Long): List<Int> {
	var lo = 0
	var hi = size
	while (lo < hi) {
		val m = (lo + hi) ushr 1
		if (this[m].startMs <= posMs) lo = m + 1 else hi = m
	}
	return (maxOf(0, lo - 32)..<lo).filter { this[it].endMs > posMs }
}

@Composable
private fun CueText(text: String, on: Boolean, modifier: Modifier) {
	Text(
		text,
		modifier
			.background(if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
			.padding(horizontal = 16.dp, vertical = 8.dp),
		if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
	)
}
