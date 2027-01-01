package me.aap.fermata.ui.component

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.models_delete
import fermata.shared.generated.resources.models_delete_confirm
import fermata.shared.generated.resources.models_delete_unused
import fermata.shared.generated.resources.models_unused
import fermata.shared.generated.resources.nav_cancel
import kotlinx.coroutines.launch
import me.aap.fermata.core.model.ModelFile
import me.aap.fermata.core.model.ModelManager
import me.aap.fermata.core.model.Unused
import org.jetbrains.compose.resources.stringResource

internal fun sizeText(bytes: Long) =
	if (bytes >= 1_000_000_000) "${(bytes + 50_000_000) / 100_000_000 / 10.0} GB" else "${bytes / 1_000_000} MB"

/** Deletes the downloaded files of [catalog] not in [used]; hidden when there are none. */
@Composable
internal fun DeleteUnusedModels(
	manager: ModelManager,
	catalog: Collection<ModelFile>,
	used: Collection<ModelFile>,
	title: String = stringResource(Res.string.models_delete_unused)
) {
	val revision by manager.revision.collectAsState()
	val unused =
		produceState<Unused?>(null, manager, catalog, used, revision) { value = manager.unused(catalog, used) }
			.value
			?.takeIf { it.paths.isNotEmpty() } ?: return
	val scope = rememberCoroutineScope()
	var confirm by remember(unused) { mutableStateOf(false) }
	val size = sizeText(unused.size)
	PreferenceRow(
		icon = Icons.Filled.DeleteOutline,
		title = title,
		summary = stringResource(Res.string.models_unused, unused.paths.size, size),
		onClick = { confirm = true }
	)
	if (confirm) {
		AlertDialog(
			{ confirm = false },
			{
				TextButton({
					confirm = false
					scope.launch { manager.delete(unused.paths) }
				}) { Text(stringResource(Res.string.models_delete)) }
			},
			{ TextButton({ confirm = false }) { Text(stringResource(Res.string.nav_cancel)) } },
			text = { Text(stringResource(Res.string.models_delete_confirm, unused.paths.size, size)) }
		)
	}
}
