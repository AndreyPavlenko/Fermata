package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.browser_load_error
import fermata.shared.generated.resources.browser_retry
import fermata.shared.generated.resources.browser_show_here
import fermata.shared.generated.resources.browser_shown_elsewhere
import fermata.shared.generated.resources.nav_cancel
import fermata.shared.generated.resources.ok
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusOnOpen
import me.aap.fermata.ui.focusRing
import me.aap.fermata.web.WebDialog
import me.aap.fermata.web.WebSession
import org.jetbrains.compose.resources.stringResource

/** Page load error placeholder with a retry action, shared by browser and web-addon screens. */
@Composable
fun LoadError(error: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
	Column(
		modifier.padding(24.dp),
		Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
		Alignment.CenterHorizontally
	) {
		Icon(Icons.Default.ErrorOutline, null, Modifier.size(48.dp), MaterialTheme.colorScheme.error)
		Text(
			stringResource(Res.string.browser_load_error),
			style = MaterialTheme.typography.titleMedium,
			textAlign = TextAlign.Center
		)
		if (error.isNotBlank()) {
			Text(
				error,
				style = MaterialTheme.typography.bodyMedium,
				color = MaterialTheme.colorScheme.onSurfaceVariant,
				textAlign = TextAlign.Center,
				maxLines = 3,
				overflow = TextOverflow.Ellipsis
			)
		}
		Button(
			onClick = onRetry,
			modifier = Modifier.focusRing(ButtonDefaults.shape).heightIn(min = 48.dp)
		) {
			Icon(Icons.Default.Refresh, null)
			Spacer(Modifier.width(8.dp))
			Text(stringResource(Res.string.browser_retry))
		}
	}
}

/** In place of a page shown on another screen: the phone's or the car's. */
@Composable
fun WebElsewhere(onShow: () -> Unit, modifier: Modifier = Modifier) {
	Column(
		modifier.padding(24.dp),
		Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
		Alignment.CenterHorizontally
	) {
		Text(
			stringResource(Res.string.browser_shown_elsewhere),
			style = MaterialTheme.typography.titleMedium,
			textAlign = TextAlign.Center
		)
		Button(
			onClick = onShow,
			modifier = Modifier.focusRing(ButtonDefaults.shape).heightIn(min = 48.dp)
		) { Text(stringResource(Res.string.browser_show_here)) }
	}
}

/** The pending [WebSession.dialog]; must be in [WebSession.Content]. */
@Composable
fun WebDialogHost(session: WebSession) {
	DisposableEffect(session) {
		session.dialogHost(true)
		onDispose { session.dialogHost(false) }
	}
	val d = session.dialog.collectAsState().value ?: return
	var input by remember(d) { mutableStateOf(d.default) }
	AlertDialog(
		onDismissRequest = { session.complete(d, false) },
		confirmButton = { TextButton({ session.complete(d, true, input) }) { Text(stringResource(Res.string.ok)) } },
		dismissButton =
			if (d.kind == WebDialog.Kind.ALERT) {
				null
			} else {
				{ TextButton({ session.complete(d, false) }) { Text(stringResource(Res.string.nav_cancel)) } }
			},
		text = {
			if (d.kind != WebDialog.Kind.PROMPT) {
				Text(d.message)
			} else {
				Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
					Text(d.message)
					OutlinedTextField(
						value = input,
						onValueChange = { input = it },
						singleLine = true,
						keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
						keyboardActions = KeyboardActions(onDone = { session.complete(d, true, input) }),
						modifier =
							Modifier
								.fillMaxWidth()
								.focusOnOpen()
								.excludeKeyBindingsOnFocus()
								.onPreviewKeyEvent {
									if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) {
										session.complete(d, true, input)
										true
									} else {
										false
									}
								}
					)
				}
			}
		}
	)
}
