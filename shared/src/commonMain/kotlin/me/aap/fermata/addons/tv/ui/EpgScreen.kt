package me.aap.fermata.addons.tv.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.tv_archive_play
import fermata.shared.generated.resources.tv_epg_empty
import fermata.shared.generated.resources.tv_epg_now
import fermata.shared.generated.resources.tv_program_guide
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import me.aap.fermata.addons.tv.data.TvMediaProvider
import me.aap.fermata.addons.tv.data.provider.Catchup
import me.aap.fermata.addons.tv.data.provider.TvChannel
import me.aap.fermata.addons.tv.data.provider.TvProgram
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.ui.LocalKeyboardMode
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.LocalMediaMeta
import me.aap.fermata.ui.component.PagedList
import me.aap.fermata.ui.component.rememberFilterState
import me.aap.fermata.ui.component.rememberMedia
import me.aap.fermata.ui.focusRing
import me.aap.fermata.ui.theme.tnum
import org.jetbrains.compose.resources.stringResource

private class Epg(val programs: PagedList<TvProgram>, val current: Int, val now: Long)

@Composable
fun EpgScreen(channelId: String, playbackService: PlaybackService) {
	val ch = rememberMedia(channelId) as? TvChannel
	val filter = rememberFilterState()
	val query by produceState(filter.text, filter.text) {
		delay(300)
		value = filter.text
	}
	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	Column(Modifier.fillMaxSize().nestedScroll(bar.nestedScrollConnection)) {
		FermataTopBar(ch?.name.orEmpty(), filter = filter, scrollBehavior = bar)
		Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
			Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
				ch?.let { EpgList(it, query, playbackService) }
			}
		}
	}
}

/** Current program is scrolled to and focused on open. Programs are paged from the EPG storage on demand. */
@Composable
private fun BoxScope.EpgList(ch: TvChannel, query: String, playbackService: PlaybackService) {
	val provider = TvMediaProvider.provider(ch.source)
	val shift = ch.source.timeshift * 3_600_000L
	val catchup by produceState<Catchup?>(null, ch) { value = runCatching { provider.catchup(ch) }.getOrNull() }
	val finishedOnly = ch.source.catchup.finishedOnly
	val epg by produceState<Epg?>(null, ch, query) {
		val filter = query.takeIf(String::isNotBlank)
		val now = Clock.System.now().toEpochMilliseconds() - shift
		// The EPG storage may fail (HTTP errors, a database closed by a source edit): shown as an empty EPG.
		value =
			Epg(
				PagedList(
					runCatching { provider.epgCount(ch, filter) }
						.onFailure { if (it is CancellationException) throw it }
						.getOrDefault(0)
				) { off, lim ->
					runCatching { provider.epgPage(ch, off, lim, filter) }
						.onFailure { if (it is CancellationException) throw it }
						.getOrDefault(emptyList())
				},
				runCatching { provider.epgIndexAt(ch, now, filter) }
					.onFailure { if (it is CancellationException) throw it }
					.getOrDefault(0),
				now
			)
	}
	val e = epg
	val state = rememberLazyListState()
	val focus = remember { FocusRequester() }
	var focused by remember(e) { mutableStateOf(false) }
	val keyboard = LocalKeyboardMode.current.active
	val colors = MaterialTheme.colorScheme
	val nowLabel = stringResource(Res.string.tv_epg_now)
	val playLabel = stringResource(Res.string.tv_archive_play)
	LaunchedEffect(e) { e?.let { state.scrollToItem(it.current) } }
	when {
		e == null -> {
			CircularProgressIndicator(Modifier.align(Alignment.Center))
		}

		e.programs.count == 0 -> {
			Text(
				stringResource(Res.string.tv_epg_empty),
				Modifier.align(Alignment.Center).padding(16.dp),
				color = colors.onSurfaceVariant
			)
		}

		else -> {
			LazyColumn(Modifier.fillMaxSize(), state) {
				items(e.programs.count) { i ->
					val p by produceState(e.programs.peek(i), e.programs, i) { value = e.programs.peek(i) ?: e.programs.get(i) }
					val current = p?.let { it.start <= e.now && e.now < it.stop } == true
					LaunchedEffect(current, keyboard) {
						if (current && keyboard && !focused) {
							focused = true
							focus.requestFocus()
						}
					}
					val c = catchup
					val realNow = e.now + shift
					val playable =
						c != null && p?.let {
							it.start + shift <= realNow && it.stop + shift > realNow - c.days * 86_400_000L &&
								(!finishedOnly || it.stop + shift <= realNow)
						} == true
					val shape = MaterialTheme.shapes.large
					val rowModifier =
						Modifier
							.padding(horizontal = 12.dp, vertical = 2.dp)
							.focusRing(shape)
							.clip(shape)
							.let { if (current) it.focusRequester(focus).semantics { stateDescription = nowLabel } else it }
							.let {
								if (playable) {
									it.clickable(onClickLabel = playLabel) { p?.let { prg -> playbackService.play(ch, at = prg.start + shift) } }
								} else {
									it.focusable()
								}
							}
					ListItem(
						overlineContent = {
							p?.let {
								val time = "${getPlatform().formatLocalTime(
									it.start + shift
								)} – ${getPlatform().formatLocalTime(it.stop + shift)}"
								if (current) {
									Row(
										verticalAlignment = Alignment.CenterVertically,
										horizontalArrangement = Arrangement.spacedBy(8.dp)
									) {
										Text(time, style = MaterialTheme.typography.labelSmall.tnum)
										Surface(color = colors.primary, shape = MaterialTheme.shapes.extraSmall) {
											Text(
												nowLabel,
												Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
												color = colors.onPrimary,
												style = MaterialTheme.typography.labelSmall
											)
										}
									}
								} else {
									Text(time, style = MaterialTheme.typography.labelSmall.tnum)
								}
							}
						},
						supportingContent = { p?.desc?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) } },
						trailingContent =
							if (playable) {
								{ Icon(Icons.Filled.PlayArrow, null) }
							} else {
								null
							},
						colors =
							ListItemDefaults.colors(
								containerColor = if (current) colors.primaryContainer.copy(alpha = 0.35f) else colors.surface
							),
						modifier = rowModifier
					) { Text(p?.title.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) }
					HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f), thickness = 0.5.dp)
				}
			}
		}
	}
}

/** Program guide button, shown only for channels with EPG; icon-only when [compact]. */
@Composable
internal fun EpgAction(compact: Boolean = false, onClick: () -> Unit) {
	if (LocalMediaMeta.current?.hasEpg != true) return
	if (compact) {
		FilledTonalIconButton(onClick, shape = MaterialTheme.shapes.medium) {
			Icon(Icons.Filled.Schedule, stringResource(Res.string.tv_program_guide))
		}
	} else {
		FilledTonalButton(
			onClick,
			shape = MaterialTheme.shapes.medium,
			contentPadding = ButtonDefaults.ButtonWithIconContentPadding
		) {
			Icon(Icons.Filled.Schedule, null, Modifier.size(ButtonDefaults.IconSize))
			Spacer(Modifier.width(ButtonDefaults.IconSpacing))
			Text(stringResource(Res.string.tv_program_guide))
		}
	}
}
