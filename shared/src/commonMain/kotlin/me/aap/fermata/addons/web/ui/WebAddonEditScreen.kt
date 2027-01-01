package me.aap.fermata.addons.web.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_clear
import fermata.shared.generated.resources.addons_create
import fermata.shared.generated.resources.addons_entry
import fermata.shared.generated.resources.addons_hosts
import fermata.shared.generated.resources.addons_icon
import fermata.shared.generated.resources.addons_icon_invalid
import fermata.shared.generated.resources.addons_id
import fermata.shared.generated.resources.addons_id_invalid
import fermata.shared.generated.resources.addons_name
import fermata.shared.generated.resources.addons_origins
import fermata.shared.generated.resources.addons_pick_file
import fermata.shared.generated.resources.addons_required
import fermata.shared.generated.resources.addons_save
import fermata.shared.generated.resources.addons_script
import fermata.shared.generated.resources.addons_settings_json
import fermata.shared.generated.resources.addons_version
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.aap.fermata.addons.web.WebAddon
import me.aap.fermata.addons.web.data.WEB_ADDON_API
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.WebAddonSetting
import me.aap.fermata.addons.web.data.WebAddonSite
import me.aap.fermata.addons.web.data.isValidAddonId
import me.aap.fermata.addons.web.iconExt
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.nav.IconRef
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.LauncherIcon
import me.aap.fermata.ui.component.LocalBack
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.web.originOf
import okio.Path
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

private val prettyJson = Json { prettyPrint = true }

/** Creates a custom addon if [addon] is null, else edits it; [onSave] throws to show an error. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WebAddonEditScreen(
	addon: WebAddon?,
	onNavigateBack: () -> Unit,
	onSave: suspend (WebAddonManifest, script: String, icon: ByteArray?) -> Unit
) {
	val m = addon?.manifest
	val scope = rememberCoroutineScope()
	var name by remember { mutableStateOf(m?.name.orEmpty()) }
	var id by remember { mutableStateOf(m?.id.orEmpty()) }
	var idEdited by remember { mutableStateOf(m != null) }
	var version by remember { mutableStateOf(m?.version.orEmpty()) }
	var entry by remember { mutableStateOf(m?.site?.entry ?: "https://") }
	var origins by remember {
		mutableStateOf(
			m
				?.site
				?.origins
				?.joinToString("\n")
				.orEmpty()
		)
	}
	var hosts by remember { mutableStateOf(m?.hosts?.joinToString("\n").orEmpty()) }
	var settings by remember {
		mutableStateOf(
			m
				?.settings
				?.takeIf { it.isNotEmpty() }
				?.let(prettyJson::encodeToString)
				.orEmpty()
		)
	}
	var script by remember { mutableStateOf("") }
	var icon by remember { mutableStateOf<ByteArray?>(null) }
	var busy by remember { mutableStateOf(false) }
	var error by remember { mutableStateOf<String?>(null) }

	fun withBusy(block: suspend () -> Unit) {
		if (busy) return
		busy = true
		error = null
		scope.launch {
			try {
				block()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				error = e.message ?: e.toString()
			} finally {
				busy = false
			}
		}
	}
	LaunchedEffect(addon) {
		addon?.let { a ->
			withBusy {
				a.manifest.site
					?.scripts
					?.firstOrNull()
					?.let { script = a.files.read(it).decodeToString() }
				icon = a.manifest.icon?.let { a.files.read(it) }
			}
		}
	}
	val iconInvalid = stringResource(Res.string.addons_icon_invalid)
	val pickScript = getPlatform().filePicker { p -> p?.let { withBusy { script = read(it).decodeToString() } } }
	val pickIcon =
		getPlatform().filePicker { p ->
			p?.let {
				withBusy {
					read(it).let { b ->
						if (iconExt(b) ==
							null
						) {
							throw IllegalArgumentException(iconInvalid)
						} else {
							icon = b
						}
					}
				}
			}
		}
	val nameLabel = stringResource(Res.string.addons_name)
	val idLabel = stringResource(Res.string.addons_id)
	val entryLabel = stringResource(Res.string.addons_entry)
	val scriptLabel = stringResource(Res.string.addons_script)
	val save: () -> Unit = {
		withBusy {
			listOf(nameLabel to name, idLabel to id, entryLabel to entry, scriptLabel to script)
				.firstOrNull {
					it.second.isBlank()
				}?.let {
					throw IllegalArgumentException(getString(Res.string.addons_required, it.first))
				}
			val i = id.trim()
			if (!isValidAddonId(i)) throw IllegalArgumentException(getString(Res.string.addons_id_invalid))
			// The fields without an editor, e.g. the tools, are kept.
			onSave(
				(m ?: WebAddonManifest(id = i, api = WEB_ADDON_API, name = "")).copy(
					id = i,
					name = name.trim(),
					version = version.trim(),
					site = siteOf(entry, origins),
					hosts = lines(hosts),
					settings = if (settings.isBlank()) emptyList() else Json.decodeFromString<List<WebAddonSetting>>(settings)
				),
				script,
				icon
			)
		}
	}
	val field = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).excludeKeyBindingsOnFocus()
	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	val scroll = rememberScrollState()
	LaunchedEffect(error) { if (error != null) scroll.animateScrollTo(0) }

	Scaffold(
		Modifier.nestedScroll(bar.nestedScrollConnection),
		topBar = {
			CompositionLocalProvider(LocalBack provides onNavigateBack) {
				FermataTopBar(m?.name ?: stringResource(Res.string.addons_create), scrollBehavior = bar) {
					TextButton(save, enabled = !busy) { Text(stringResource(Res.string.addons_save)) }
				}
			}
		}
	) { padding ->
		Column(
			Modifier
				.fillMaxSize()
				.padding(padding)
				.then(if (LocalCarKeyboard.current == null) Modifier.imePadding() else Modifier)
				.verticalScroll(scroll)
				.padding(bottom = 16.dp)
		) {
			if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
			error?.let {
				Text(
					it,
					Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
					MaterialTheme.colorScheme.error,
					style = MaterialTheme.typography.bodyMedium
				)
			}
			OutlinedTextField(
				name,
				{
					name = it
					if (!idEdited) id = slug(it)
				},
				field,
				enabled = !busy,
				label = { Text(nameLabel) },
				singleLine = true
			)
			OutlinedTextField(
				id,
				{
					id = it
					idEdited = true
				},
				field,
				enabled = !busy,
				readOnly = m != null,
				label = { Text(idLabel) },
				singleLine = true
			)
			OutlinedTextField(
				version,
				{ version = it },
				field,
				enabled = !busy,
				label = { Text(stringResource(Res.string.addons_version)) },
				singleLine = true
			)
			OutlinedTextField(entry, { entry = it }, field, enabled = !busy, label = { Text(entryLabel) }, singleLine = true)
			OutlinedTextField(
				origins,
				{ origins = it },
				field,
				enabled = !busy,
				label = { Text(stringResource(Res.string.addons_origins)) },
				minLines = 2
			)
			OutlinedTextField(
				hosts,
				{ hosts = it },
				field,
				enabled = !busy,
				label = { Text(stringResource(Res.string.addons_hosts)) },
				minLines = 2
			)
			Row(
				Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
				Arrangement.spacedBy(8.dp),
				Alignment.CenterVertically
			) {
				Text(
					stringResource(Res.string.addons_icon),
					Modifier.weight(1f),
					style = MaterialTheme.typography.bodyLarge,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis
				)
				remember(icon) { icon?.let { b -> IconRef.Image { b } } }?.let {
					LauncherIcon(it, null, MaterialTheme.colorScheme.primary, Modifier.size(32.dp))
					TextButton({ icon = null }, enabled = !busy) { Text(stringResource(Res.string.addons_clear)) }
				}
				TextButton(pickIcon, enabled = !busy) { Text(stringResource(Res.string.addons_pick_file)) }
			}
			Row(
				Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
				Arrangement.spacedBy(8.dp),
				Alignment.CenterVertically
			) {
				Text(
					scriptLabel,
					Modifier.weight(1f),
					style = MaterialTheme.typography.bodyLarge,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis
				)
				TextButton(pickScript, enabled = !busy) { Text(stringResource(Res.string.addons_pick_file)) }
			}
			OutlinedTextField(
				script,
				{ script = it },
				field,
				enabled = !busy,
				textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
				minLines = 10
			)
			OutlinedTextField(
				settings,
				{ settings = it },
				field,
				enabled = !busy,
				textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
				label = { Text(stringResource(Res.string.addons_settings_json)) },
				minLines = 3
			)
		}
	}
}

private suspend fun read(p: Path) = withContext(Dispatchers.IO) { getPlatform().fileSystem.read(p) { readByteArray() } }

private fun lines(s: String) = s.lines().map(String::trim).filter(String::isNotEmpty)

private val slugRe = Regex("[^a-z0-9]+")

/** An addon id of [name], blank if it has no Latin letter. */
internal fun slug(name: String) = name
	.lowercase()
	.replace(slugRe, "-")
	.trimStart { it !in 'a'..'z' }
	.take(63)
	.trimEnd('-')

/** The [entry] site, of the [origins] lines or else of the entry host. */
internal fun siteOf(entry: String, origins: String): WebAddonSite {
	val e = entry.trim()
	return WebAddonSite(e, lines(origins).ifEmpty { listOfNotNull(originOf(e)?.removePrefix("https://")?.lowercase()) })
}
