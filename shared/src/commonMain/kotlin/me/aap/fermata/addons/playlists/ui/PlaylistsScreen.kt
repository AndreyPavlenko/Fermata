package me.aap.fermata.addons.playlists.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.module_playlists
import fermata.shared.generated.resources.playlists_empty
import fermata.shared.generated.resources.playlists_empty_hint
import fermata.shared.generated.resources.tv_remove
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.playlist.PlaylistItem
import me.aap.fermata.media.playlist.PlaylistProvider
import me.aap.fermata.ui.component.ConfirmRemoveDialog
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.MediaList
import me.aap.fermata.ui.component.mediaCount
import me.aap.fermata.ui.component.rememberChildren
import me.aap.fermata.ui.component.rememberFilterState
import me.aap.fermata.ui.component.rememberMedia
import me.aap.fermata.ui.component.rememberTrail
import me.aap.fermata.ui.controls.subtitlesShown
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlaylistsScreen(id: String, onOpen: (Media) -> Unit) {
	var pendingRemoval by remember { mutableStateOf<Media?>(null) }
	val media = rememberMedia(id) as? Browsable
	val root = media === PlaylistProvider
	val scope = rememberCoroutineScope()
	val filter = rememberFilterState()
	if (root) LaunchedEffect(Unit) { MediaLib.cleanup(scope, PlaylistProvider.id) }
	val children = rememberChildren(media)
	val items = children?.getOrNull()
	Column(Modifier.fillMaxSize()) {
		if (!subtitlesShown(media?.id)) {
			val rootTitle = stringResource(Res.string.module_playlists)
			FermataTopBar(
				if (root) rootTitle else media?.name.orEmpty(),
				trail = rememberTrail(media, rootTitle, onOpen),
				count = mediaCount(items),
				filter = filter,
				shuffle = media.takeIf { !root }
			)
		}
		MediaList(
			media,
			onOpen,
			Modifier.fillMaxWidth().weight(1f),
			children,
			filter = filter.text,
			empty = {
				Column(horizontalAlignment = Alignment.CenterHorizontally) {
					Text(
						stringResource(Res.string.playlists_empty),
						style = MaterialTheme.typography.bodyLarge,
						color = MaterialTheme.colorScheme.onSurfaceVariant
					)
					Spacer(Modifier.height(4.dp))
					Text(
						stringResource(Res.string.playlists_empty_hint),
						style = MaterialTheme.typography.bodyMedium,
						color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
					)
				}
			},
			onMove =
				if (root) {
					null
				} else {
					(
						{
								from,
								to
							->
							PlaylistProvider.move(from as PlaylistItem, to as PlaylistItem)
						}
						)
				}
		) { m ->
			IconButton({ pendingRemoval = m }) { Icon(Icons.Filled.Delete, stringResource(Res.string.tv_remove)) }
		}
	}
	pendingRemoval?.let { m ->
		ConfirmRemoveDialog(m.title, onConfirm = {
			pendingRemoval = null
			PlaylistProvider.remove(m)
		}, onDismiss = { pendingRemoval = null })
	}
}
