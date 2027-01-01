package me.aap.fermata.addons.web.ui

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Source
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_add
import fermata.shared.generated.resources.addons_cancel
import fermata.shared.generated.resources.addons_consent_adds
import fermata.shared.generated.resources.addons_consent_home
import fermata.shared.generated.resources.addons_consent_hosts
import fermata.shared.generated.resources.addons_consent_install
import fermata.shared.generated.resources.addons_consent_links
import fermata.shared.generated.resources.addons_consent_media
import fermata.shared.generated.resources.addons_consent_microphone
import fermata.shared.generated.resources.addons_consent_origins
import fermata.shared.generated.resources.addons_consent_permissions
import fermata.shared.generated.resources.addons_consent_replaces
import fermata.shared.generated.resources.addons_consent_search
import fermata.shared.generated.resources.addons_consent_tool_confirm
import fermata.shared.generated.resources.addons_consent_tools
import fermata.shared.generated.resources.addons_consent_update
import fermata.shared.generated.resources.addons_consent_wipes
import fermata.shared.generated.resources.addons_empty
import fermata.shared.generated.resources.addons_install
import fermata.shared.generated.resources.addons_install_failed
import fermata.shared.generated.resources.addons_installed
import fermata.shared.generated.resources.addons_more
import fermata.shared.generated.resources.addons_pending
import fermata.shared.generated.resources.addons_remove
import fermata.shared.generated.resources.addons_repo
import fermata.shared.generated.resources.addons_repo_add
import fermata.shared.generated.resources.addons_repo_remove
import fermata.shared.generated.resources.addons_repo_token
import fermata.shared.generated.resources.addons_repos
import fermata.shared.generated.resources.addons_retry
import fermata.shared.generated.resources.addons_review
import fermata.shared.generated.resources.addons_update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.aap.fermata.addons.web.InstallEntry
import me.aap.fermata.addons.web.RepoEntry
import me.aap.fermata.addons.web.RepoEntryState
import me.aap.fermata.addons.web.WebAddonInstaller
import me.aap.fermata.addons.web.ZipEntry
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.LauncherIcon
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LoadError
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.rememberTextFieldState
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusOnOpen
import org.jetbrains.compose.resources.stringResource

/** Sections by title: [pending] of the updates to approve, then the categories, `Examples` last. */
internal fun catalogSections(l: List<RepoEntry>, pending: String): Map<String, List<RepoEntry>> = l
	.sortedBy {
		when {
			it.widens -> 0
			it.src.category == "Examples" -> 2
			else -> 1
		}
	}.groupBy { if (it.widens) pending else it.src.category }

/** The addons of all the repositories; each repository is shown as soon as it loads. */
@Composable
internal fun WebAddonCatalogScreen(installer: WebAddonInstaller, onNavigateBack: () -> Unit) {
	val repos by installer.repos.collectAsState()
	val scope = rememberCoroutineScope()
	var gen by remember { mutableIntStateOf(0) }
	var loaded by remember { mutableStateOf(emptyMap<String, List<RepoEntry>>()) }
	// By the repository failed to load.
	var errors by remember { mutableStateOf(emptyMap<String, String>()) }
	var busy by remember { mutableStateOf(emptySet<String>()) }
	var failed by remember { mutableStateOf<String?>(null) }
	var consent by remember { mutableStateOf<RepoEntry?>(null) }

	LaunchedEffect(gen, repos) {
		errors = emptyMap()
		repos.forEach { r ->
			launch {
				try {
					val l = installer.addons(r)
					loaded += r to l
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					Log.e(e) { "Failed to load the repository $r" }
					errors += r to (e.message ?: e.toString())
				}
			}
		}
	}

	fun install(e: RepoEntry) {
		if (e.key in busy) return
		busy += e.key
		failed = null
		scope.launch {
			try {
				installer.install(e)
				gen++
			} catch (ex: CancellationException) {
				throw ex
			} catch (ex: Exception) {
				Log.e(ex) { "Addon installation failed" }
				failed = ex.message ?: ex.toString()
			} finally {
				busy -= e.key
			}
		}
	}

	val pending = stringResource(Res.string.addons_pending)
	val sections = remember(repos, loaded, pending) { catalogSections(repos.flatMap { loaded[it].orEmpty() }, pending) }
	val loading = repos.any { it !in loaded && it !in errors }
	val error = errors.entries.joinToString("\n") { (r, e) -> "$r: $e" }
	PreferenceScreen(stringResource(Res.string.addons_more), onNavigateBack, scrollable = false) {
		if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
		failed?.let {
			Text(
				stringResource(Res.string.addons_install_failed, it),
				Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
				MaterialTheme.colorScheme.error,
				style = MaterialTheme.typography.bodyMedium
			)
		}
		when {
			sections.isNotEmpty() -> {
				if (errors.isNotEmpty()) {
					Row(
						Modifier.padding(start = 16.dp, end = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
						verticalAlignment = Alignment.CenterVertically
					) {
						Text(
							error,
							Modifier.weight(1f),
							MaterialTheme.colorScheme.error,
							maxLines = 3,
							overflow = TextOverflow.Ellipsis,
							style = MaterialTheme.typography.bodyMedium
						)
						TextButton({ gen++ }) { Text(stringResource(Res.string.addons_retry)) }
					}
				}
				LazyColumn(Modifier.weight(1f)) {
					sections.forEach { (title, l) ->
						item { PreferenceHeader(title) }
						items(l, RepoEntry::key) { e ->
							AddonRow(e, repos.size > 1, e.key in busy) { if (e.needsConsent) consent = e else install(e) }
						}
					}
				}
			}

			loading -> {}

			errors.isNotEmpty() -> {
				LoadError(error, { gen++ }, Modifier.fillMaxSize())
			}

			else -> {
				Column(
					Modifier.fillMaxSize().padding(24.dp),
					Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
					Alignment.CenterHorizontally
				) {
					Icon(Icons.Filled.Source, null, Modifier.size(48.dp), MaterialTheme.colorScheme.onSurfaceVariant)
					Text(
						stringResource(Res.string.addons_empty),
						style = MaterialTheme.typography.titleMedium,
						color = MaterialTheme.colorScheme.onSurfaceVariant,
						textAlign = TextAlign.Center
					)
				}
			}
		}
	}
	consent?.let { e ->
		ConsentDialog(e, { consent = null }) {
			consent = null
			install(e)
		}
	}
}

@Composable
internal fun WebAddonReposScreen(installer: WebAddonInstaller, onNavigateBack: () -> Unit) {
	val repos by installer.repos.collectAsState()
	var adding by remember { mutableStateOf(false) }
	var removing by remember { mutableStateOf<String?>(null) }
	PreferenceScreen(stringResource(Res.string.addons_repos), onNavigateBack) {
		repos.forEach { r ->
			PreferenceRow(Icons.Filled.Source, r) {
				IconButton({ removing = r }) { Icon(Icons.Filled.Delete, stringResource(Res.string.addons_remove)) }
			}
		}
		LinkPreferenceRow(Icons.Filled.Add, stringResource(Res.string.addons_repo_add)) { adding = true }
	}
	if (adding) {
		var input by remember { mutableStateOf("") }
		var token by remember { mutableStateOf("") }
		var error by remember { mutableStateOf<String?>(null) }
		AlertDialog(
			onDismissRequest = { adding = false },
			confirmButton = {
				TextButton(
					{
						try {
							installer.addRepo(input, token)
							adding = false
						} catch (e: IllegalArgumentException) {
							error = e.message ?: e.toString()
						}
					},
					enabled = input.isNotBlank()
				) { Text(stringResource(Res.string.addons_add)) }
			},
			dismissButton = { TextButton({ adding = false }) { Text(stringResource(Res.string.addons_cancel)) } },
			title = { Text(stringResource(Res.string.addons_repo_add)) },
			text = {
				Column {
					OutlinedTextField(
						input,
						{
							input = it
							error = null
						},
						Modifier.fillMaxWidth().focusOnOpen().excludeKeyBindingsOnFocus(),
						label = { Text(stringResource(Res.string.addons_repo)) },
						supportingText = error?.let { { Text(it) } },
						isError = error != null,
						keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
						singleLine = true
					)
					OutlinedSecureTextField(
						rememberTextFieldState(token) {
							token = it
							error = null
						},
						Modifier.fillMaxWidth().padding(top = 8.dp).excludeKeyBindingsOnFocus(),
						label = { Text(stringResource(Res.string.addons_repo_token)) },
						keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
					)
				}
			}
		)
	}
	removing?.let { r ->
		AlertDialog(
			onDismissRequest = { removing = null },
			confirmButton = {
				TextButton({
					removing = null
					installer.removeRepo(r)
				}) { Text(stringResource(Res.string.addons_remove)) }
			},
			dismissButton = { TextButton({ removing = null }) { Text(stringResource(Res.string.addons_cancel)) } },
			text = { Text(stringResource(Res.string.addons_repo_remove, r)) }
		)
	}
}

@Composable
private fun AddonRow(e: RepoEntry, showRepo: Boolean, busy: Boolean, onInstall: () -> Unit) {
	val m = e.manifest
	Row(
		Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
		verticalAlignment = Alignment.CenterVertically
	) {
		LauncherIcon(e.icon, null, MaterialTheme.colorScheme.primary, Modifier.size(32.dp))
		Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
			Text(m.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
			listOf(m.description, m.version, if (showRepo) e.src.repo else "").filter(String::isNotEmpty).forEach {
				Text(
					it,
					style = MaterialTheme.typography.bodySmall,
					color = MaterialTheme.colorScheme.onSurfaceVariant,
					maxLines = 3,
					overflow = TextOverflow.Ellipsis
				)
			}
		}
		if (busy) {
			Box(Modifier.size(48.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
		} else {
			val (label, enabled) =
				when (e.state) {
					RepoEntryState.NOT_INSTALLED -> Res.string.addons_install to true
					RepoEntryState.UPDATE -> (if (e.widens) Res.string.addons_review else Res.string.addons_update) to true
					RepoEntryState.INSTALLED -> Res.string.addons_installed to false
				}
			TextButton(onInstall, enabled = enabled) { Text(stringResource(label), maxLines = 1, softWrap = false) }
		}
	}
}

/** Asks to install [e], listing what it gets access to and contributes; for an update, only what it adds. */
@Composable
internal fun ConsentDialog(e: InstallEntry, onDismiss: () -> Unit, onConfirm: () -> Unit) {
	val update = e.state == RepoEntryState.UPDATE
	AlertDialog(
		onDismissRequest = onDismiss,
		confirmButton = {
			TextButton(onConfirm) { Text(stringResource(if (update) Res.string.addons_update else Res.string.addons_install)) }
		},
		dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.addons_cancel)) } },
		title = {
			Text(
				stringResource(
					if (update &&
						e.widens
					) {
						Res.string.addons_consent_update
					} else {
						Res.string.addons_consent_install
					},
					e.manifest.name
				)
			)
		},
		text = {
			@Composable
			fun items(m: WebAddonManifest) = listOf(
				Res.string.addons_consent_origins to m.site?.origins.orEmpty(),
				Res.string.addons_consent_hosts to m.hosts,
				Res.string.addons_consent_permissions to
					m.permissions.map {
						if (it == "microphone") stringResource(Res.string.addons_consent_microphone) else it
					},
				Res.string.addons_consent_tools to
					m.tools.map { if (it.confirm) stringResource(Res.string.addons_consent_tool_confirm, it.name) else it.name },
				Res.string.addons_consent_adds to
					listOfNotNull(
						m.media?.let { stringResource(Res.string.addons_consent_media, it.title ?: m.name) },
						m.search?.let { stringResource(Res.string.addons_consent_search, it.title ?: m.name) },
						m.home?.let { stringResource(Res.string.addons_consent_home) }
					),
				Res.string.addons_consent_links to m.links
			)
			val old = e.old?.let { items(it).toMap() }.orEmpty()
			Column {
				(e as? ZipEntry)?.replaced?.let {
					Text(
						stringResource(Res.string.addons_consent_replaces, it.manifest.name),
						style = MaterialTheme.typography.bodyMedium
					)
					if (e.wipe) {
						Text(
							stringResource(Res.string.addons_consent_wipes),
							Modifier.padding(top = 4.dp),
							MaterialTheme.colorScheme.error,
							style = MaterialTheme.typography.bodyMedium
						)
					}
				}
				items(e.manifest).forEach { (title, all) ->
					val l = all - old[title].orEmpty().toSet()
					if (l.isEmpty()) return@forEach
					Text(
						stringResource(title),
						Modifier.padding(top = 12.dp, bottom = 2.dp),
						style = MaterialTheme.typography.titleSmall
					)
					l.forEach { Text("• $it", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium) }
				}
			}
		}
	)
}
