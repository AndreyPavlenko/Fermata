package me.aap.fermata.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.playlist_add
import fermata.shared.generated.resources.playlist_create
import fermata.shared.generated.resources.playlist_new
import me.aap.fermata.media.Media
import me.aap.fermata.media.playlist.PlaylistProvider
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import org.jetbrains.compose.resources.stringResource

/** Bottom bar of an active [selection]: adds the selected media to a playlist chosen in a dialog. */
@Composable
fun AddToPlaylistBar(selection: MediaSelection) {
	var choosing by remember { mutableStateOf(false) }
	HandleBack {
		selection.clear()
		true
	}
	ActionBar {
		SecondaryAction(stringResource(Res.string.folders_pick_cancel), Icons.Filled.Close, selection::clear)
		PrimaryAction(
			"${stringResource(Res.string.playlist_add)} (${selection.items.size})",
			Icons.AutoMirrored.Filled.PlaylistAdd,
			{ choosing = true }
		)
	}
	if (choosing) {
		PlaylistChooser({ choosing = false }) { name ->
			PlaylistProvider.add(name, selection.items.toList())
			selection.clear()
			choosing = false
		}
	}
}

@Composable
private fun PlaylistChooser(onDismiss: () -> Unit, onSelect: (String) -> Unit) {
	var name by remember { mutableStateOf("") }
	val playlists = rememberChildren(PlaylistProvider)?.getOrNull().orEmpty()
	AlertDialog(
		onDismissRequest = onDismiss,
		title = { Text(stringResource(Res.string.playlist_add)) },
		text = {
			Column {
				LazyColumn(Modifier.heightIn(max = 300.dp)) {
					items(playlists, key = Media::id) { p ->
						ListItem(Modifier.clickable { onSelect(p.name) }) {
							Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
						}
					}
				}
				OutlinedTextField(
					name,
					{ name = it },
					Modifier.fillMaxWidth().excludeKeyBindingsOnFocus(),
					label = { Text(stringResource(Res.string.playlist_new)) },
					singleLine = true
				)
			}
		},
		confirmButton = {
			TextButton({
				onSelect(name.trim())
			}, enabled = name.isNotBlank()) { Text(stringResource(Res.string.playlist_create)) }
		},
		dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.folders_pick_cancel)) } }
	)
}
