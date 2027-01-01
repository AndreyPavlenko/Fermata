package me.aap.fermata.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Source
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_builtin
import fermata.shared.generated.resources.addons_cancel
import fermata.shared.generated.resources.addons_clear
import fermata.shared.generated.resources.addons_create
import fermata.shared.generated.resources.addons_edit
import fermata.shared.generated.resources.addons_failed
import fermata.shared.generated.resources.addons_folder
import fermata.shared.generated.resources.addons_folder_none
import fermata.shared.generated.resources.addons_install
import fermata.shared.generated.resources.addons_install_file
import fermata.shared.generated.resources.addons_install_url
import fermata.shared.generated.resources.addons_more
import fermata.shared.generated.resources.addons_more_summary
import fermata.shared.generated.resources.addons_reload
import fermata.shared.generated.resources.addons_repos
import fermata.shared.generated.resources.addons_retry
import fermata.shared.generated.resources.addons_settings
import fermata.shared.generated.resources.addons_uninstall
import fermata.shared.generated.resources.addons_uninstall_confirm
import fermata.shared.generated.resources.addons_url
import fermata.shared.generated.resources.nav_menu
import fermata.shared.generated.resources.settings_addons
import fermata.shared.generated.resources.tv_advanced
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonInstaller
import me.aap.fermata.addon.AddonInstaller.PendingAddon
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.BlockNativeSurfaces
import me.aap.fermata.ui.component.DropdownMenu
import me.aap.fermata.ui.component.LauncherIcon
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.PreferenceGroup
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusOnOpen
import org.jetbrains.compose.resources.stringResource

@Composable
fun AddonsScreen(addons: AddonManager, onOpenPage: (Route) -> Unit, onNavigateBack: () -> Unit) {
	val all by addons.all.collectAsState()
	val active by addons.active.collectAsState()
	val pages by addons.settingsPages.collectAsState()
	val installer = addons.installer
	val scope = rememberCoroutineScope()
	var jobs by remember { mutableIntStateOf(0) }
	// The last failed action, offered for retry.
	var failed by remember { mutableStateOf<(suspend AddonInstaller.() -> Unit)?>(null) }
	var askUrl by remember { mutableStateOf(false) }
	var uninstalling by remember { mutableStateOf<Addon?>(null) }

	fun run(block: suspend AddonInstaller.() -> Unit) {
		val i = installer ?: return
		jobs++
		failed = null
		scope.launch {
			try {
				i.block()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				Log.e(e) { "Addon action failed" }
				failed = block
			} finally {
				jobs--
			}
		}
	}
	var consent by remember { mutableStateOf<PendingAddon?>(null) }

	fun install(read: suspend AddonInstaller.() -> PendingAddon) =
		run { read().let { if (it.needsConsent) consent = it else it.install() } }
	val pickFile =
		getPlatform().filePicker { path ->
			path?.let { p ->
				install { read(withContext(Dispatchers.IO) { getPlatform().fileSystem.read(p) { readByteArray() } }) }
			}
		}

	PreferenceScreen(stringResource(Res.string.settings_addons), onNavigateBack, scrollable = false) {
		if (jobs > 0) LinearProgressIndicator(Modifier.fillMaxWidth())
		failed?.let { retry ->
			Surface(
				Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
				MaterialTheme.shapes.medium,
				MaterialTheme.colorScheme.errorContainer
			) {
				Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
					Icon(Icons.Filled.ErrorOutline, null)
					Text(
						stringResource(Res.string.addons_failed),
						Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 12.dp),
						style = MaterialTheme.typography.bodyMedium
					)
					TextButton(
						{ run(retry) },
						colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer)
					) { Text(stringResource(Res.string.addons_retry)) }
				}
			}
		}
		// Only the rows scroll: the progress and the error above stay in view.
		Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
			Spacer(Modifier.height(8.dp))
			if (installer != null) {
				LinkPreferenceRow(
					Icons.Filled.Storefront,
					stringResource(Res.string.addons_more),
					stringResource(Res.string.addons_more_summary)
				) { onOpenPage(installer.catalogRoute) }
			}
			all.forEach { a ->
				val settings = pages.firstOrNull { it.addon == a.id }?.route
				val edit = installer?.editRoute(a)
				PreferenceRow(
					leading = { LauncherIcon(a.icon, null, MaterialTheme.colorScheme.primary, Modifier.size(20.dp)) },
					title = a.name,
					summary =
						listOf(a.version, installer?.kind(a) ?: stringResource(Res.string.addons_builtin))
							.filter(String::isNotEmpty)
							.joinToString(" · "),
					onClick = settings?.let { { onOpenPage(it) } },
					trailing = {
						// Optional buttons first: settings and the switch stay aligned across rows.
						Row(verticalAlignment = Alignment.CenterVertically) {
							val uninstall = installer?.canUninstall(a) == true
							if (uninstall || edit != null) {
								Box {
									var open by remember { mutableStateOf(false) }
									IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, stringResource(Res.string.nav_menu)) }
									if (open) BlockNativeSurfaces()
									DropdownMenu(open, { open = false }) {
										if (edit != null) {
											DropdownMenuItem(
												{ Text(stringResource(Res.string.addons_edit)) },
												{
													open = false
													onOpenPage(edit)
												},
												leadingIcon = { Icon(Icons.Filled.Edit, null) }
											)
										}
										if (uninstall) {
											DropdownMenuItem(
												{ Text(stringResource(Res.string.addons_uninstall)) },
												{
													open = false
													uninstalling = a
												},
												leadingIcon = { Icon(Icons.Filled.Delete, null) }
											)
										}
									}
								}
							}
							if (settings != null) {
								IconButton({ onOpenPage(settings) }) {
									Icon(Icons.Filled.Settings, stringResource(Res.string.addons_settings))
								}
							}
							Switch(a in active, { addons.setEnabled(a, it) }, Modifier.semantics { contentDescription = a.name })
						}
					}
				)
			}
			if (installer != null) {
				PreferenceGroup(stringResource(Res.string.tv_advanced)) {
					LinkPreferenceRow(Icons.Filled.Source, stringResource(Res.string.addons_repos)) {
						onOpenPage(installer.reposRoute)
					}
					LinkPreferenceRow(Icons.Filled.FileOpen, stringResource(Res.string.addons_install_file), onClick = pickFile)
					LinkPreferenceRow(Icons.Filled.Link, stringResource(Res.string.addons_install_url)) { askUrl = true }
					LinkPreferenceRow(Icons.Filled.Add, stringResource(Res.string.addons_create)) { onOpenPage(installer.createRoute) }
					val dir by installer.folder.collectAsState()
					// Android: SAF returns the picked folder directly. Other platforms return null: open the in-app picker.
					val pick =
						getPlatform().folderPicker { p ->
							if (p != null) run { setFolder(p) } else onOpenPage(installer.folderPickerRoute)
						}
					PreferenceRow(
						Icons.Filled.FolderOpen,
						stringResource(Res.string.addons_folder),
						summary = dir?.let(getPlatform()::displayName) ?: stringResource(Res.string.addons_folder_none),
						onClick = pick,
						trailing =
							dir?.let {
								{
									Row {
										TextButton({ run { reload() } }) { Text(stringResource(Res.string.addons_reload)) }
										TextButton({ run { setFolder(null) } }) { Text(stringResource(Res.string.addons_clear)) }
									}
								}
							}
					)
				}
			}
		}
	}
	if (askUrl) {
		var url by remember { mutableStateOf("https://") }
		val trimmed = url.trim()
		AlertDialog(
			onDismissRequest = { askUrl = false },
			confirmButton = {
				TextButton(
					{
						askUrl = false
						install { read(trimmed) }
					},
					enabled = trimmed.isNotEmpty() && !trimmed.equals("https://", true) && !trimmed.equals("http://", true)
				) { Text(stringResource(Res.string.addons_install)) }
			},
			dismissButton = { TextButton({ askUrl = false }) { Text(stringResource(Res.string.addons_cancel)) } },
			title = { Text(stringResource(Res.string.addons_install_url)) },
			text = {
				OutlinedTextField(
					url,
					{ url = it },
					Modifier.fillMaxWidth().focusOnOpen().excludeKeyBindingsOnFocus(),
					label = { Text(stringResource(Res.string.addons_url)) },
					singleLine = true
				)
			}
		)
	}
	consent?.let { p ->
		p.Consent({ consent = null }) {
			consent = null
			run { p.install() }
		}
	}
	uninstalling?.let { a ->
		AlertDialog(
			onDismissRequest = { uninstalling = null },
			confirmButton = {
				TextButton({
					uninstalling = null
					run { uninstall(a) }
				}) { Text(stringResource(Res.string.addons_uninstall)) }
			},
			dismissButton = { TextButton({ uninstalling = null }) { Text(stringResource(Res.string.addons_cancel)) } },
			text = { Text(stringResource(Res.string.addons_uninstall_confirm, a.name)) }
		)
	}
}
