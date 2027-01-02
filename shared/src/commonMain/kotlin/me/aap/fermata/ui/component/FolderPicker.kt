package me.aap.fermata.ui.component

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.folders_pick_device
import fermata.shared.generated.resources.folders_pick_empty
import fermata.shared.generated.resources.folders_pick_local
import fermata.shared.generated.resources.folders_pick_ok
import fermata.shared.generated.resources.folders_pick_title
import fermata.shared.generated.resources.nav_menu
import fermata.shared.generated.resources.player_retry
import fermata.shared.generated.resources.server_add
import fermata.shared.generated.resources.server_delete
import fermata.shared.generated.resources.server_edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.fs.VfsServer
import me.aap.fermata.core.fs.VfsServers
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.compareNatural
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.focusRing
import org.jetbrains.compose.resources.stringResource

/** [path]: a [Vfs] location, null for the roots; [remote] adds the saved servers to the roots. */
@Serializable
data class FolderPickerRoute(val path: String? = null, val remote: Boolean = false) : Route

@Composable
internal fun FolderPickerScreen(
	route: FolderPickerRoute,
	onNavigate: (Route) -> Unit,
	onBack: () -> Unit,
	onConfirm: (String) -> Unit
) {
	val path = route.path
	val vfs = remember(path) { path?.let(Vfs::of) }
	val go = { next: String? -> onNavigate(FolderPickerRoute(next, route.remote)) }
	// Replacing the top route keeps one picker entry, so system back goes to the parent folder, not out of the picker.
	HandleBack {
		val p = path ?: return@HandleBack false
		go(vfs!!.parent(p))
		true
	}
	val saved by VfsServers.servers.collectAsState()
	val local = stringResource(Res.string.folders_pick_local)
	// A blank name is a file system root: the local one is titled, a remote one keeps its location.
	val label = { fs: Vfs, l: String -> fs.displayName(l).ifBlank { if (fs === Vfs.local) local else l } }
	val car = isCar
	val scope = rememberCoroutineScope()
	// Keyed on the servers too: editing one relists the same path, keeping the old entries until reloaded.
	var attempt by remember(path) { mutableIntStateOf(0) }
	val listing by key(path) {
		produceState<Result<List<Entry>>?>(null, saved, attempt) {
			value =
				runCatching {
					withContext(Dispatchers.IO) {
						if (path == null) {
							getPlatform().roots.map { r ->
								val l = r.toString()
								Entry(l, label(Vfs.local, l), true, getPlatform().displayPath(r))
							}
						} else {
							if (!car && vfs !== Vfs.local) getPlatform().requestLocalNetwork()
							vfs!!
								.list(path)
								.map { Entry(it.location, vfs.displayName(it.location), it.isDir) }
								.sortedWith { a, b ->
									if (a.isDir != b.isDir) (if (a.isDir) -1 else 1) else compareNatural(a.name, b.name, true)
								}
						}
					}
				}.onFailure { if (it is CancellationException) throw it }
		}
	}
	// A blank uri adds a server.
	var server by remember { mutableStateOf<VfsServer?>(null) }
	server?.let {
		VfsServerDialog(it, { server = null }) { root ->
			server = null
			go(root)
		}
	}
	val chooser = path == null && route.remote
	val device =
		if (chooser &&
			getPlatform().isAndroid &&
			!getPlatform().isTv &&
			!car
		) {
			getPlatform().folderPicker { p -> p?.let { onConfirm(it.toString()) } }
		} else {
			null
		}
	// A server saved by a build with more file systems has no Vfs here.
	val servers = if (chooser) remember(saved) { saved.filter { Vfs.of(it.uri) !== Vfs.local } } else emptyList()

	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	Column(Modifier.fillMaxSize().nestedScroll(bar.nestedScrollConnection)) {
		CompositionLocalProvider(LocalBack provides { if (path != null) go(vfs!!.parent(path)) else onBack() }) {
			FermataTopBar(
				path?.let { label(vfs!!, it) } ?: stringResource(Res.string.folders_pick_title),
				scrollBehavior = bar
			)
		}
		path?.let { p ->
			val crumbs = remember(p) { generateSequence(p, vfs!!::parent).toList().asReversed() }
			// Starts scrolled to the end, clamped on layout: the current folder stays visible.
			val scroll = remember(p) { ScrollState(Int.MAX_VALUE) }
			Row(
				Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 12.dp),
				verticalAlignment = Alignment.CenterVertically
			) {
				val colors = MaterialTheme.colorScheme
				val style = MaterialTheme.typography.titleSmall
				crumbs.forEach { c ->
					if (c == p) {
						Text(label(vfs!!, c), Modifier.padding(horizontal = 8.dp), colors.onSurface, style = style, maxLines = 1)
					} else {
						TextButton({ go(c) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
							Text(label(vfs!!, c), color = colors.onSurfaceVariant, style = style, maxLines = 1)
						}
						Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), colors.onSurfaceVariant)
					}
				}
			}
		}
		val content = Modifier.fillMaxWidth().weight(1f)
		val entries = listing?.getOrNull()
		val failure = listing?.exceptionOrNull()
		when {
			listing == null -> {
				Box(content, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
			}

			failure != null -> {
				Box(content.padding(16.dp)) {
					val colors = MaterialTheme.colorScheme
					val action = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer)
					Surface(color = colors.errorContainer, shape = MaterialTheme.shapes.large) {
						Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 4.dp)) {
							Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
								Icon(Icons.Filled.ErrorOutline, null)
								Text(
									errorMessage(failure),
									Modifier.weight(1f).padding(end = 8.dp),
									style = MaterialTheme.typography.bodyMedium
								)
							}
							Row(Modifier.align(Alignment.End)) {
								if (vfs != null && vfs !== Vfs.local) {
									TextButton({
										val uri = path!!.substringBefore("://") + "://" + path.substringAfter("://").substringBefore('/')
										server = VfsServers.servers.value.firstOrNull { it.uri.equals(uri, true) } ?: VfsServer(uri)
									}, colors = action) { Text(stringResource(Res.string.server_edit)) }
								}
								TextButton({
									scope.launch {
										if (!car && vfs !== Vfs.local) getPlatform().requestLocalNetwork(retry = true)
										attempt++
									}
								}, colors = action) { Text(stringResource(Res.string.player_retry)) }
							}
						}
					}
				}
			}

			entries!!.isEmpty() && !chooser -> {
				Box(content, contentAlignment = Alignment.Center) {
					Text(
						stringResource(Res.string.folders_pick_empty),
						style = MaterialTheme.typography.bodyLarge,
						color = MaterialTheme.colorScheme.onSurfaceVariant
					)
				}
			}

			else -> {
				val colors = MaterialTheme.colorScheme
				LazyColumn(content) {
					items(entries, key = { it.location }) { e ->
						PickerRow(
							if (e.isDir) Icons.Filled.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
							e.name,
							if (e.isDir) ({ go(e.location) }) else null,
							e.path?.takeIf { it != e.name }
						)
					}
					if (chooser) {
						items(servers, key = { it.uri }) { s ->
							val scheme = s.uri.substringBefore("://")
							PickerRow(
								Icons.Filled.Dns,
								s.uri.substringAfter("://"),
								{ go("${s.uri}/") },
								scheme.uppercase(),
								colors.tertiary
							) {
								var open by remember { mutableStateOf(false) }
								Box {
									IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, stringResource(Res.string.nav_menu)) }
									if (open) BlockNativeSurfaces()
									DropdownMenu(open, { open = false }) {
										DropdownMenuItem({ Text(stringResource(Res.string.server_edit)) }, {
											open = false
											server = s
										}, leadingIcon = { Icon(Icons.Filled.Edit, null) })
										DropdownMenuItem({ Text(stringResource(Res.string.server_delete)) }, {
											open = false
											VfsServers.remove(s.uri)
										}, leadingIcon = { Icon(Icons.Filled.Delete, null) })
									}
								}
							}
						}
						if (Vfs.remote.isNotEmpty()) {
							item(key = "add") {
								PickerRow(
									Icons.Filled.Add,
									stringResource(Res.string.server_add),
									{ server = VfsServer("") },
									Vfs.remote.joinToString(", ") { it.scheme.uppercase() },
									colors.secondary
								)
							}
						}
						device?.let {
							item(key = "device") {
								PickerRow(
									Icons.Filled.PhoneAndroid,
									stringResource(Res.string.folders_pick_device),
									it,
									accent = colors.secondary
								)
							}
						}
					}
				}
			}
		}

		// Bottom toolbar — sticks at the very bottom, above PlayerControlPanel
		ActionBar {
			SecondaryAction(stringResource(Res.string.folders_pick_cancel), Icons.Filled.Close, onBack)
			PrimaryAction(
				stringResource(Res.string.folders_pick_ok),
				Icons.Filled.Check,
				{ path?.let(onConfirm) },
				// A server root is not a folder.
				path != null && (vfs === Vfs.local || vfs!!.parent(path) != null)
			)
		}
	}
}

private class Entry(
	val location: String,
	val name: String,
	val isDir: Boolean,
	/** Shown under a root's [name]. */
	val path: String? = null
)

/** Null [onClick]: a dimmed, inert row. The [accent] follows [MediaRow]: folders primary, servers tertiary. */
@Composable
private fun PickerRow(
	icon: ImageVector,
	name: String,
	onClick: (() -> Unit)?,
	label: String? = null,
	accent: Color = MaterialTheme.colorScheme.primary,
	trailing: @Composable (() -> Unit)? = null
) {
	val active = onClick != null
	val tint = if (active) accent else MaterialTheme.colorScheme.onSurfaceVariant
	val shape = MaterialTheme.shapes.large
	val ripple = LocalRippleThemeConfiguration.current
	// Trailing buttons sit beside the clickable, not in it: arrows never reach a button nested in a focusable.
	CompositionLocalProvider(LocalRippleThemeConfiguration provides RippleDefaults.ThemeConfiguration) {
		Row(
			Modifier
				.fillMaxWidth()
				.padding(horizontal = 12.dp, vertical = 2.dp)
				.focusRing(shape)
				.clip(shape)
				.padding(end = if (trailing == null) 0.dp else 4.dp),
			verticalAlignment = Alignment.CenterVertically
		) {
			Row(
				Modifier
					.weight(1f)
					.then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
					.padding(start = 12.dp, end = if (trailing == null) 12.dp else 8.dp, top = 10.dp, bottom = 10.dp),
				verticalAlignment = Alignment.CenterVertically
			) {
				Icon(
					icon,
					null,
					Modifier
						.size(44.dp)
						.clip(MaterialTheme.shapes.medium)
						.background(tint.copy(alpha = 0.16f))
						.padding(10.dp),
					tint
				)
				Spacer(Modifier.width(16.dp))
				Column(Modifier.weight(1f)) {
					Text(
						name,
						style = MaterialTheme.typography.bodyLarge,
						color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (active) 1f else 0.5f),
						maxLines = 1,
						overflow = TextOverflow.Ellipsis
					)
					label?.let {
						Text(
							it,
							style = MaterialTheme.typography.bodySmall,
							color = MaterialTheme.colorScheme.onSurfaceVariant,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis
						)
					}
				}
			}
			trailing?.let { CompositionLocalProvider(LocalRippleThemeConfiguration provides ripple) { it() } }
		}
	}
}
