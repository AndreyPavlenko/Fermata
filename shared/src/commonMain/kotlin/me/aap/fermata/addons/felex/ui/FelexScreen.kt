package me.aap.fermata.addons.felex.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.felex_delete
import fermata.shared.generated.resources.felex_delete_confirm
import fermata.shared.generated.resources.felex_empty
import fermata.shared.generated.resources.felex_wipe
import fermata.shared.generated.resources.felex_wipe_confirm
import fermata.shared.generated.resources.felex_word_progress
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.module_felex
import kotlinx.coroutines.launch
import me.aap.fermata.addons.felex.data.FelexDict
import me.aap.fermata.addons.felex.data.FelexProvider
import me.aap.fermata.addons.felex.data.FelexTutor
import me.aap.fermata.addons.felex.data.TutorMode
import me.aap.fermata.addons.felex.data.dict.Word
import me.aap.fermata.addons.felex.data.title
import me.aap.fermata.core.platform.keepScreenOn
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.Playable
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.MediaList
import me.aap.fermata.ui.component.MediaRow
import me.aap.fermata.ui.component.rememberMedia
import me.aap.fermata.ui.controls.subtitlesShown
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FelexScreen(id: String, onBack: () -> Unit, onOpen: (Media) -> Unit) {
	val media = rememberMedia(id)
	if (media is FelexDict) return DictScreen(media, onBack, onOpen)
	Column(Modifier.fillMaxSize()) {
		if (!subtitlesShown(media?.id)) {
			FermataTopBar(if (media === FelexProvider) stringResource(Res.string.module_felex) else media?.name.orEmpty())
		}
		MediaList(media as? Browsable, onOpen, Modifier.fillMaxWidth().weight(1f), empty = {
			Text(
				stringResource(Res.string.felex_empty),
				style = MaterialTheme.typography.bodyLarge,
				color = MaterialTheme.colorScheme.onSurfaceVariant
			)
		})
	}
}

/** The tutor modes, then the words; a word click shows its translations. */
@Composable
private fun DictScreen(d: FelexDict, onBack: () -> Unit, onOpen: (Media) -> Unit) {
	val scope = rememberCoroutineScope()
	var rev by remember { mutableIntStateOf(0) }
	var confirm by remember { mutableStateOf<StringResource?>(null) }
	var expanded by remember { mutableStateOf<Word?>(null) }
	val modes = remember(d) { TutorMode.entries.map { FelexTutor(it, d) } }
	val words by produceState<List<Word>?>(null, d) {
		value =
			runCatching { d.dict.words() }.onFailure { Log.e(it) { "Failed to load ${d.dict.file}" } }.getOrDefault(emptyList())
	}
	Column(Modifier.fillMaxSize()) {
		FermataTopBar(d.dict.info.name) {
			IconButton({ confirm = Res.string.felex_wipe_confirm }) {
				Icon(Icons.Filled.RestartAlt, stringResource(Res.string.felex_wipe))
			}
			IconButton({ confirm = Res.string.felex_delete_confirm }) {
				Icon(Icons.Filled.Delete, stringResource(Res.string.felex_delete))
			}
		}
		LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
			items(modes, key = Media::id) { MediaRow(it, false, { onOpen(it) }) }
			val list = words
			if (list == null) {
				item { Box(Modifier.fillMaxWidth().padding(16.dp), Alignment.Center) { CircularProgressIndicator() } }
			} else {
				// The words are not observable: the rev keys refresh the progress after a wipe.
				itemsIndexed(list, key = { i, _ -> "$rev:$i" }) { _, w ->
					WordRow(w, expanded === w) { expanded = w.takeUnless { expanded === it } }
				}
			}
		}
	}
	confirm?.let { msg ->
		val delete = msg == Res.string.felex_delete_confirm
		AlertDialog(
			onDismissRequest = { confirm = null },
			title = { Text(stringResource(if (delete) Res.string.felex_delete else Res.string.felex_wipe)) },
			text = { Text(stringResource(msg, d.dict.info.name)) },
			confirmButton = {
				TextButton({
					confirm = null
					scope.launch {
						runCatching {
							if (delete) {
								FelexProvider.delete(d)
								onBack()
							} else {
								d.dict.wipeProgress()
								rev++
							}
						}.onFailure { Log.e(it) { "Failed to update ${d.dict.file}" } }
					}
				}) { Text(stringResource(if (delete) Res.string.felex_delete else Res.string.felex_wipe)) }
			},
			dismissButton = { TextButton({ confirm = null }) { Text(stringResource(Res.string.folders_pick_cancel)) } }
		)
	}
}

@Composable
private fun WordRow(w: Word, expanded: Boolean, onClick: () -> Unit) {
	Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
		ListItem(supportingContent = { Text(stringResource(Res.string.felex_word_progress, w.dirProgress, w.revProgress)) }) {
			Text(w.raw, maxLines = 1, overflow = TextOverflow.Ellipsis)
		}
		if (!expanded) return@Column
		Column(Modifier.padding(start = 32.dp, end = 16.dp, bottom = 12.dp)) {
			w.translations.forEach { t ->
				Text(t.text, style = MaterialTheme.typography.bodyLarge)
				t.examples.forEach { e ->
					Text(e.text, Modifier.padding(start = 16.dp, top = 4.dp), style = MaterialTheme.typography.bodyMedium)
					e.translation?.let {
						Text(
							it,
							Modifier.padding(start = 32.dp),
							MaterialTheme.colorScheme.onSurfaceVariant,
							style = MaterialTheme.typography.bodyMedium
						)
					}
				}
			}
		}
	}
}

/** The player screen of a [FelexTutor]: the prompt, the answer and the controls. */
@Composable
internal fun TutorScreen(service: PlaybackService, media: Playable, onStop: () -> Unit) {
	val s by service.state.collectAsState()
	DisposableEffect(s.isPlaying) {
		keepScreenOn(s.isPlaying)
		onDispose { keepScreenOn(false) }
	}
	Column(
		Modifier.fillMaxSize().padding(24.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
		verticalArrangement = Arrangement.Center
	) {
		Text(s.title.ifEmpty { media.name }, style = MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center)
		Text(
			s.subtitle,
			Modifier.padding(top = 16.dp),
			MaterialTheme.colorScheme.primary,
			style = MaterialTheme.typography.headlineSmall,
			textAlign = TextAlign.Center
		)
		s.error?.let {
			Text(it, Modifier.padding(top = 16.dp), MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
		}
		Row(Modifier.padding(top = 32.dp), verticalAlignment = Alignment.CenterVertically) {
			val big = Modifier.size(56.dp)
			IconButton({ service.skip(false) }, big) { Icon(Icons.Filled.SkipPrevious, null) }
			IconButton({ if (s.isPlaying) service.pause() else service.resume() }, big) {
				Icon(if (s.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, null)
			}
			IconButton({ service.skip(true) }, big) { Icon(Icons.Filled.SkipNext, null) }
			IconButton(onStop, big) { Icon(Icons.Filled.Stop, null) }
		}
	}
}
