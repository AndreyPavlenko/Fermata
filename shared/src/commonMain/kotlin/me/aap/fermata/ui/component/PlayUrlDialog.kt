package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.ok
import fermata.shared.generated.resources.player_open_uri
import fermata.shared.generated.resources.player_open_uri_hint
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusOnOpen
import org.jetbrains.compose.resources.stringResource

@Composable
fun PlayUrlDialog(onOpen: (String) -> Unit, onDismiss: () -> Unit) {
	var text by remember { mutableStateOf("") }
	AlertDialog(
		onDismissRequest = onDismiss,
		title = { Text(stringResource(Res.string.player_open_uri)) },
		text = {
			OutlinedTextField(
				value = text,
				onValueChange = { text = it },
				placeholder = { Text(stringResource(Res.string.player_open_uri_hint)) },
				singleLine = true,
				modifier =
					androidx.compose.ui.Modifier.fillMaxWidth().focusOnOpen().excludeKeyBindingsOnFocus().onPreviewKeyEvent {
						if (it.type == KeyEventType.KeyDown && it.key == Key.Enter && text.isNotBlank()) {
							onOpen(text.trim())
							true
						} else {
							false
						}
					}
			)
		},
		confirmButton = {
			TextButton(
				onClick = { if (text.isNotBlank()) onOpen(text.trim()) },
				enabled = text.isNotBlank()
			) { Text(stringResource(Res.string.ok)) }
		},
		dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.folders_pick_cancel)) } }
	)
}
