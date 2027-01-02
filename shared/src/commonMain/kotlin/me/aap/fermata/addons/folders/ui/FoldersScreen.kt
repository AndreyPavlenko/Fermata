package me.aap.fermata.addons.folders.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_add
import fermata.shared.generated.resources.folders_empty
import fermata.shared.generated.resources.folders_empty_hint
import fermata.shared.generated.resources.folders_pick_empty
import fermata.shared.generated.resources.folders_title
import fermata.shared.generated.resources.player_retry
import fermata.shared.generated.resources.sort
import fermata.shared.generated.resources.sort_date
import fermata.shared.generated.resources.sort_name
import fermata.shared.generated.resources.sort_size
import fermata.shared.generated.resources.tv_remove
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.file.FileMediaProvider
import me.aap.fermata.media.file.Folder
import me.aap.fermata.media.file.FolderSort
import me.aap.fermata.media.file.FolderSortBy
import me.aap.fermata.media.file.FolderSortReverse
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.ui.component.ActionBar
import me.aap.fermata.ui.component.AddToPlaylistBar
import me.aap.fermata.ui.component.ConfirmRemoveDialog
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.MediaList
import me.aap.fermata.ui.component.MediaSelection
import me.aap.fermata.ui.component.PrimaryAction
import me.aap.fermata.ui.component.SortMenu
import me.aap.fermata.ui.component.isCar
import me.aap.fermata.ui.component.mediaCount
import me.aap.fermata.ui.component.rememberChildren
import me.aap.fermata.ui.component.rememberFilterState
import me.aap.fermata.ui.component.rememberTrail
import me.aap.fermata.ui.controls.subtitlesShown
import okio.FileNotFoundException
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FoldersScreen(id: String, onOpen: (Media) -> Unit, onOpenPicker: () -> Unit, onSettings: (Media) -> Unit) {
	var pendingRemoval by remember { mutableStateOf<Folder?>(null) }
	var attempt by remember { mutableIntStateOf(0) }
	val askNetwork = !isCar && remember(id) { FileMediaProvider.isRemote(id) }
	// Not rememberMedia(): it does not tell a failure from loading.
	val found =
		key(attempt) {
			produceState<Result<Media>?>(null, id, MediaLib.version) {
				if (askNetwork) getPlatform().requestLocalNetwork()
				value =
					runCatching { MediaLib.find(id) ?: throw FileNotFoundException(id) }
						.onFailure { e -> if (e is CancellationException) throw e }
			}.value
		}
	val folder = found?.getOrNull() as? Browsable
	val root = folder === FileMediaProvider
	val scope = rememberCoroutineScope()
	val filter = rememberFilterState()
	val selection = remember { MediaSelection(onSettings) }
	if (root) LaunchedEffect(Unit) { MediaLib.cleanup(scope, FileMediaProvider.id) }
	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	val listed =
		remember(folder) {
			if (folder is Folder) {
				object : Browsable by folder {
					override suspend fun children() = FileMediaProvider.list(folder)
				}
			} else {
				folder
			}
		}
	val children = found?.exceptionOrNull()?.let { Result.failure<List<Media>>(it) } ?: rememberChildren(listed)
	val items = children?.getOrNull()
	val sortable = (folder as? Folder).takeIf { !root }
	var sortOpen by remember(folder?.id) { mutableStateOf(false) }
	Column(Modifier.fillMaxSize().nestedScroll(bar.nestedScrollConnection)) {
		if (!subtitlesShown(folder?.id)) {
			val rootTitle = stringResource(Res.string.folders_title)
			val sortLabel = stringResource(Res.string.sort)
			FermataTopBar(
				if (root) rootTitle else folder?.name.orEmpty(),
				trail = rememberTrail(folder, rootTitle, onOpen),
				count = mediaCount(items),
				filter = filter,
				shuffle = sortable,
				overflow =
					if (sortable != null) {
						listOf(MenuAction("folder-sort", sortLabel, Icons.AutoMirrored.Filled.Sort) { sortOpen = true })
					} else {
						emptyList()
					},
				scrollBehavior = bar
			) {
				if (sortable != null) {
					Box {
						SortMenu(
							sortable,
							FolderSortBy,
							FolderSortReverse,
							FolderSort.entries,
							{
								when (it) {
									FolderSort.Name -> Res.string.sort_name
									FolderSort.Date -> Res.string.sort_date
									FolderSort.Size -> Res.string.sort_size
								}
							},
							sortOpen
						) { sortOpen = false }
					}
				}
			}
		}
		MediaList(
			folder,
			onOpen,
			Modifier.fillMaxWidth().weight(1f),
			children,
			filter = filter.text,
			empty = {
				if (root) {
					Column(Modifier.padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
						Text(
							text = stringResource(Res.string.folders_empty),
							style = MaterialTheme.typography.bodyLarge,
							color = MaterialTheme.colorScheme.onSurfaceVariant,
							textAlign = TextAlign.Center
						)
						Spacer(Modifier.height(4.dp))
						Text(
							text = stringResource(Res.string.folders_empty_hint),
							style = MaterialTheme.typography.bodyMedium,
							color = MaterialTheme.colorScheme.onSurfaceVariant,
							textAlign = TextAlign.Center
						)
					}
				} else {
					Text(
						text = stringResource(Res.string.folders_pick_empty),
						modifier = Modifier.padding(horizontal = 24.dp),
						style = MaterialTheme.typography.bodyLarge,
						color = MaterialTheme.colorScheme.onSurfaceVariant,
						textAlign = TextAlign.Center
					)
				}
			},
			onMove =
				if (root) {
					(
						{
								from,
								to
							->
							FileMediaProvider.moveRoot(from as Folder, to as Folder)
						}
						)
				} else {
					null
				},
			selection = selection
		) { item ->
			if (root && item is Folder) {
				IconButton({ pendingRemoval = item }) {
					Icon(Icons.Filled.Delete, stringResource(Res.string.tv_remove))
				}
			}
		}
		if (selection.active) {
			AddToPlaylistBar(selection)
		} else if (root) {
			FoldersMainToolbar(onOpenPicker)
		} else if (children?.isFailure == true) {
			ActionBar {
				PrimaryAction(stringResource(Res.string.player_retry), Icons.Filled.Refresh, {
					scope.launch {
						if (askNetwork) getPlatform().requestLocalNetwork(retry = true)
						attempt++
					}
				})
			}
		}
	}
	pendingRemoval?.let { item ->
		ConfirmRemoveDialog(item.name, onConfirm = {
			pendingRemoval = null
			FileMediaProvider.removeRoot(item)
		}, onDismiss = { pendingRemoval = null })
	}
}

@Composable
private fun FoldersMainToolbar(onOpenPicker: () -> Unit) {
	ActionBar { PrimaryAction(stringResource(Res.string.folders_add), Icons.Filled.Add, onOpenPicker) }
}
