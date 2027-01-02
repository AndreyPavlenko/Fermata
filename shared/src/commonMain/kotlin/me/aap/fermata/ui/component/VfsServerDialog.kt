package me.aap.fermata.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.server_add
import fermata.shared.generated.resources.server_edit
import fermata.shared.generated.resources.server_host
import fermata.shared.generated.resources.server_key
import fermata.shared.generated.resources.server_key_load
import fermata.shared.generated.resources.server_passphrase
import fermata.shared.generated.resources.server_password
import fermata.shared.generated.resources.server_password_hide
import fermata.shared.generated.resources.server_password_show
import fermata.shared.generated.resources.server_port
import fermata.shared.generated.resources.server_protocol
import fermata.shared.generated.resources.server_save
import fermata.shared.generated.resources.server_user
import fermata.shared.generated.resources.server_user_hint
import fermata.shared.generated.resources.tv_required
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.fs.VfsAuth
import me.aap.fermata.core.fs.VfsServer
import me.aap.fermata.core.fs.VfsServers
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.ui.PopupKeys
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusOnOpen
import org.jetbrains.compose.resources.stringResource

private val HOST_PORT = Regex("^(.*?)(?::(\\d+))?$")

/**
 * Adds ([server] with a blank uri) or edits a server of a [Vfs.remote] file system. Tests the connection first:
 * on success saves it and calls [onConnected] with the root location, on failure restores credentials and stays open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VfsServerDialog(server: VfsServer, onDismiss: () -> Unit, onConnected: (String) -> Unit) {
	val schemes = remember { Vfs.remote.map { it.scheme } }
	val hostPort =
		remember(server.uri) {
			val raw = server.uri.substringAfter("://", "")
			HOST_PORT.matchEntire(raw)?.groupValues ?: listOf(raw, raw, "")
		}
	// An unregistered saved scheme falls back to the first one.
	var scheme by rememberSaveable(server.uri) {
		mutableStateOf(
			server.uri.substringBefore("://", "").let { s ->
				schemes.firstOrNull {
					it.equals(s, true)
				}
			} ?: schemes.first()
		)
	}
	var host by rememberSaveable(server.uri) { mutableStateOf(hostPort[1].removeSurrounding("[", "]")) }
	var port by rememberSaveable(server.uri) { mutableStateOf(hostPort[2]) }
	var user by rememberSaveable(server.uri) { mutableStateOf(server.user) }
	var password by rememberSaveable(server.uri) { mutableStateOf(server.password) }
	var key by rememberSaveable(server.uri) { mutableStateOf(server.key) }
	var passphrase by rememberSaveable(server.uri) { mutableStateOf(server.passphrase) }
	var hostTouched by rememberSaveable(server.uri) { mutableStateOf(false) }
	var showPassword by remember { mutableStateOf(false) }
	var busy by remember { mutableStateOf(false) }
	var error by remember { mutableStateOf<Throwable?>(null) }
	val scope = rememberCoroutineScope()
	val focusManager = LocalFocusManager.current
	val auth = Vfs.remote.first { it.scheme == scheme }.auth
	val hasPassword = VfsAuth.Password in auth
	val hasKey = VfsAuth.Key in auth
	val car = isCar
	val loadKey =
		if (!car && !getPlatform().isTv) {
			getPlatform().filePicker { p ->
				p ?: return@filePicker
				scope.launch {
					runCatching { withContext(Dispatchers.IO) { getPlatform().fileSystem.read(p) { readUtf8() } } }
						.onSuccess { key = it }
						.onFailure { error = it }
				}
			}
		} else {
			null
		}
	val save: () -> Unit = save@{
		hostTouched = true
		val h = host.trim().takeIf { it.isNotEmpty() } ?: return@save
		val uri = "$scheme://" + (if (':' in h && !h.startsWith('[')) "[$h]" else h) + (if (port.isEmpty()) "" else ":$port")
		val normUri = uri.lowercase()
		val candidate =
			VfsServer(
				normUri,
				user.trim(),
				if (hasPassword) password else "",
				if (hasKey) key.trim() else "",
				if (hasKey) passphrase else ""
			)
		busy = true
		error = null
		scope.launch {
			val root = "$normUri/"
			val vfs = Vfs.of(root)
			val prev = VfsServers.servers.value.firstOrNull { it.uri.equals(normUri, true) }
			var saved = false
			try {
				if (!car) getPlatform().requestLocalNetwork(retry = true)
				vfs.setCredentials(normUri, candidate)
				vfs.list(root)
				if (server.uri.isNotEmpty() && !server.uri.equals(normUri, true)) VfsServers.remove(server.uri)
				VfsServers.save(candidate)
				saved = true
				onConnected(root)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				error = e
			} finally {
				if (!saved) vfs.setCredentials(normUri, prev)
				busy = false
			}
		}
	}
	val next = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) })
	val done = KeyboardActions(onDone = {
		focusManager.clearFocus()
		if (!busy && host.isNotBlank()) save()
	})
	val hostError = hostTouched && host.isBlank()

	// One focus token per field: a shared one is dropped when the old field's blur arrives after the new one's focus.
	@Composable
	fun field() = Modifier.fillMaxWidth().excludeKeyBindingsOnFocus()
	AlertDialog(
		onDismissRequest = onDismiss,
		title = { Text(stringResource(if (server.uri.isEmpty()) Res.string.server_add else Res.string.server_edit)) },
		text = {
			Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
				if (schemes.size > 1) {
					var open by remember { mutableStateOf(false) }
					ExposedDropdownMenuBox(open, { if (!busy) open = it }) {
						OutlinedTextField(
							scheme.uppercase(),
							{},
							Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, !busy),
							enabled = !busy,
							readOnly = true,
							singleLine = true,
							label = { Text(stringResource(Res.string.server_protocol)) },
							trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) }
						)
						if (open) BlockNativeSurfaces()
						ExposedDropdownMenu(open, { open = false }) {
							if (open) PopupKeys { open = false }
							schemes.forEach {
								DropdownMenuItem({ Text(it.uppercase()) }, {
									scheme = it
									open = false
								})
							}
						}
					}
				}
				OutlinedTextField(
					host,
					{
						hostTouched = true
						host = it
					},
					field().focusOnOpen(),
					enabled = !busy,
					singleLine = true,
					isError = hostError,
					supportingText = if (hostError) {
						{ Text(stringResource(Res.string.tv_required)) }
					} else {
						null
					},
					keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
					keyboardActions = next,
					label = { Text(stringResource(Res.string.server_host)) }
				)
				OutlinedTextField(
					port,
					{ v -> if (v.length <= 5 && v.all(Char::isDigit)) port = v },
					field(),
					enabled = !busy,
					singleLine = true,
					keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
					keyboardActions = next,
					label = { Text(stringResource(Res.string.server_port)) }
				)
				OutlinedTextField(
					user,
					{ user = it },
					field(),
					enabled = !busy,
					singleLine = true,
					keyboardOptions = KeyboardOptions(imeAction = if (hasPassword || hasKey) ImeAction.Next else ImeAction.Done),
					keyboardActions = if (hasPassword || hasKey) next else done,
					label = { Text(stringResource(Res.string.server_user)) },
					placeholder = { Text(stringResource(Res.string.server_user_hint)) }
				)
				if (hasPassword) {
					OutlinedSecureTextField(
						rememberTextFieldState(password) { password = it },
						field(),
						!busy,
						label = { Text(stringResource(Res.string.server_password)) },
						keyboardOptions = KeyboardOptions(
							keyboardType = KeyboardType.Password,
							imeAction = if (hasKey) ImeAction.Next else ImeAction.Done
						),
						onKeyboardAction = {
							if (hasKey) {
								focusManager.moveFocus(FocusDirection.Next)
							} else {
								focusManager.clearFocus()
								if (!busy && host.isNotBlank()) save()
							}
						},
						textObfuscationMode = if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.System,
						trailingIcon = {
							IconButton({ showPassword = !showPassword }) {
								Icon(
									if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
									stringResource(if (showPassword) Res.string.server_password_hide else Res.string.server_password_show)
								)
							}
						}
					)
				}
				if (hasKey) {
					OutlinedTextField(
						key,
						{ key = it },
						field(),
						enabled = !busy,
						minLines = 2,
						maxLines = 5,
						label = { Text(stringResource(Res.string.server_key)) },
						trailingIcon = loadKey?.let { load ->
							{
								IconButton(load, enabled = !busy) {
									Icon(Icons.Filled.FileOpen, stringResource(Res.string.server_key_load))
								}
							}
						}
					)
					OutlinedSecureTextField(
						rememberTextFieldState(passphrase) { passphrase = it },
						field(),
						!busy,
						label = { Text(stringResource(Res.string.server_passphrase)) },
						keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
						onKeyboardAction = {
							focusManager.clearFocus()
							if (!busy && host.isNotBlank()) save()
						}
					)
				}
				if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
				error?.let { Text(errorMessage(it), color = MaterialTheme.colorScheme.error) }
			}
		},
		confirmButton = {
			TextButton(save, enabled = !busy && host.isNotBlank()) { Text(stringResource(Res.string.server_save)) }
		},
		dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.folders_pick_cancel)) } }
	)
}
