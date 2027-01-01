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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Source
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.input.nestedscroll.nestedScroll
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
import me.aap.fermata.addons.web.WebAddon
import me.aap.fermata.addons.web.WebAddonInstaller
import me.aap.fermata.addons.web.WebAddonRepoRoute
import me.aap.fermata.addons.web.ZipEntry
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.core.util.Log
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.LauncherIcon
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LoadError
import me.aap.fermata.ui.component.LocalBack
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.rememberTextFieldState
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusOnOpen
import org.jetbrains.compose.resources.stringResource

/** The repositories, the categories of [WebAddonRepoRoute.repo] or the addons of [WebAddonRepoRoute.category]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WebAddonRepoScreen(
	installer: WebAddonInstaller,
	route: WebAddonRepoRoute,
	onOpen: (Route) -> Unit,
	onNavigateBack: () -> Unit
) {
	val repo = route.repo
	val category = route.category
	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	Scaffold(
		Modifier.nestedScroll(bar.nestedScrollConnection),
		topBar = {
			CompositionLocalProvider(LocalBack provides onNavigateBack) {
				FermataTopBar(category ?: repo ?: stringResource(Res.string.addons_repos), scrollBehavior = bar)
			}
		}
	) { padding ->
		val mod = Modifier.fillMaxSize().padding(padding)
		when {
			repo == null -> {
				Repos(installer, mod, onOpen)
			}

			category == null -> {
				Loaded(mod, { installer.categories(repo) }) { l, _ ->
					items(l, { it }) { c -> LinkPreferenceRow(Icons.Filled.Category, c) { onOpen(WebAddonRepoRoute(repo, c)) } }
				}
			}

			else -> {
				val scope = rememberCoroutineScope()
				var busy by remember { mutableStateOf(emptySet<String>()) }
				var error by remember { mutableStateOf<String?>(null) }
				var consent by remember { mutableStateOf<Pair<RepoEntry, () -> Unit>?>(null) }
				Loaded(mod, { installer.addons(repo, category) }) { l, reload ->
					error?.let {
						item {
							Text(
								stringResource(Res.string.addons_install_failed, it),
								Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
								MaterialTheme.colorScheme.error,
								style = MaterialTheme.typography.bodyMedium
							)
						}
					}
					items(l, RepoEntry::path) { e ->
						AddonRow(e, e.path in busy) {
							val install: () -> Unit = {
								if (e.path !in busy) {
									busy += e.path
									error = null
									scope.launch {
										try {
											installer.install(e)
											reload()
										} catch (ex: CancellationException) {
											throw ex
										} catch (ex: Exception) {
											Log.e(ex) { "Addon installation failed" }
											error = ex.message ?: ex.toString()
										} finally {
											busy -= e.path
										}
									}
								}
							}
							if (e.needsConsent) consent = e to install else install()
						}
					}
				}
				consent?.let { (e, install) ->
					ConsentDialog(e, { consent = null }) {
						consent = null
						install()
					}
				}
			}
		}
	}
}

@Composable
private fun Repos(installer: WebAddonInstaller, modifier: Modifier, onOpen: (Route) -> Unit) {
	val repos by installer.repos.collectAsState()
	val pending by installer.pending.collectAsState()
	val addons by installer.manager.all.collectAsState()
	var adding by remember { mutableStateOf(false) }
	var removing by remember { mutableStateOf<String?>(null) }
	// The category of a pending update, where its consent is asked.
	val reviews =
		remember(addons, pending, repos) {
			addons.mapNotNull { a ->
				val o = (a as? WebAddon)?.takeIf { it.id in pending }?.origin ?: return@mapNotNull null
				repos.firstOrNull { it.equals(o.repo, ignoreCase = true) }?.let { r ->
					a to
						WebAddonRepoRoute(r, o.path.substringBefore('/'))
				}
			}
		}
	LazyColumn(modifier) {
		if (reviews.isNotEmpty()) {
			item { PreferenceHeader(stringResource(Res.string.addons_pending)) }
			items(reviews, { it.first.id }) { (a, route) ->
				LinkPreferenceRow(Icons.Filled.Update, a.name, route.category) { onOpen(route) }
			}
			item { PreferenceHeader(stringResource(Res.string.addons_repos)) }
		}
		items(repos, { it }) { r ->
			PreferenceRow(Icons.Filled.Source, r, onClick = { onOpen(WebAddonRepoRoute(r)) }) {
				IconButton({ removing = r }) { Icon(Icons.Filled.Delete, stringResource(Res.string.addons_remove)) }
			}
		}
		item { LinkPreferenceRow(Icons.Filled.Add, stringResource(Res.string.addons_repo_add)) { adding = true } }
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

/** Shows the progress, the error with Retry or the empty state of [load], then [content]; `reload` keeps the items shown. */
@Composable
private fun <T> Loaded(
	modifier: Modifier,
	load: suspend () -> List<T>,
	content: LazyListScope.(List<T>, reload: () -> Unit) -> Unit
) {
	var gen by remember { mutableIntStateOf(0) }
	var items by remember { mutableStateOf<List<T>?>(null) }
	var error by remember { mutableStateOf<String?>(null) }
	LaunchedEffect(gen) {
		error = null
		try {
			items = load()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			Log.e(e) { "Failed to load the repository" }
			error = e.message ?: e.toString()
		}
	}
	LazyColumn(modifier) {
		val l = items
		val err = error
		when {
			err != null && l == null -> {
				item { LoadError(err, { gen++ }, Modifier.fillParentMaxSize()) }
			}

			err != null -> {
				item {
					Column(Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
						Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
						TextButton({ gen++ }) { Text(stringResource(Res.string.addons_retry)) }
					}
				}
			}

			l == null -> {
				item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
			}

			l.isEmpty() -> {
				item {
					Column(
						Modifier.fillParentMaxSize().padding(24.dp),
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
		if (l != null) content(l) { gen++ }
	}
}

@Composable
private fun AddonRow(e: RepoEntry, busy: Boolean, onInstall: () -> Unit) {
	val m = e.manifest
	Row(
		Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
		verticalAlignment = Alignment.CenterVertically
	) {
		LauncherIcon(e.icon, null, MaterialTheme.colorScheme.primary, Modifier.size(32.dp))
		Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
			Text(m.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
			listOf(m.description, m.version).filter(String::isNotEmpty).forEach {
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
