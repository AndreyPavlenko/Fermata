package me.aap.fermata.addons.mediastore

import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.aap.fermata.AndroidApp
import me.aap.fermata.R
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.services.requestPermissions
import me.aap.fermata.ui.component.AddToPlaylistBar
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.MediaList
import me.aap.fermata.ui.component.MediaSelection
import me.aap.fermata.ui.component.mediaCount
import me.aap.fermata.ui.component.rememberChildren
import me.aap.fermata.ui.component.rememberFilterState
import me.aap.fermata.ui.component.rememberMedia
import me.aap.fermata.ui.component.rememberMeta
import me.aap.fermata.ui.component.rememberTrail
import me.aap.fermata.ui.controls.subtitlesShown

@Composable
internal fun MediaStoreScreen(id: String, onOpen: (Media) -> Unit, onSettings: (Media) -> Unit) {
	val app = AndroidApp.get()
	val isGranted = { MediaStoreProvider.permissions.any { app.checkSelfPermission(it) == PERMISSION_GRANTED } }
	var granted by remember { mutableStateOf(isGranted()) }
	val request: suspend () -> Unit = {
		app.requestPermissions(*MediaStoreProvider.permissions)
		granted = isGranted()
		if (granted) MediaStoreProvider.invalidate()
	}
	val scope = rememberCoroutineScope()
	val folder = rememberMedia(id) as? Browsable
	val filter = rememberFilterState()
	val selection = remember { MediaSelection(onSettings) }
	// Not in the car: the prompt would open on the phone while driving.
	if (!granted && LocalCarKeyboard.current == null) LaunchedEffect(Unit) { request() }
	val children = rememberChildren(folder?.takeIf { granted })
	val items = children?.getOrNull()
	Column(Modifier.fillMaxSize()) {
		if (!subtitlesShown(folder?.id)) {
			FermataTopBar(
				if (folder ===
					MediaStoreProvider
				) {
					MediaStoreProvider.name
				} else {
					rememberMeta(folder)?.title ?: folder?.name.orEmpty()
				},
				trail = rememberTrail(folder, MediaStoreProvider.name, onOpen),
				count = mediaCount(items),
				filter = filter,
				shuffle = folder.takeIf { it !== MediaStoreProvider }
			)
		}
		if (granted) {
			MediaList(
				folder,
				onOpen,
				Modifier.fillMaxWidth().weight(1f),
				children,
				filter = filter.text,
				empty = {
					Text(
						text = stringResource(R.string.mediastore_empty),
						style = MaterialTheme.typography.bodyLarge,
						color = MaterialTheme.colorScheme.onSurfaceVariant
					)
				},
				selection = selection
			)
		} else {
			Column(
				Modifier.fillMaxWidth().weight(1f),
				Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
				Alignment.CenterHorizontally
			) {
				Text(stringResource(R.string.mediastore_no_permission))
				Button({ scope.launch { request() } }) { Text(stringResource(R.string.mediastore_grant)) }
			}
		}
		if (selection.active) AddToPlaylistBar(selection)
	}
}
