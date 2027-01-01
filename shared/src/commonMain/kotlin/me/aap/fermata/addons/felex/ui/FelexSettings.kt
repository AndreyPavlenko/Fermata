package me.aap.fermata.addons.felex.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation3.runtime.EntryProviderScope
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.felex_cache_dir
import fermata.shared.generated.resources.felex_dict_dir
import fermata.shared.generated.resources.felex_dir_default
import fermata.shared.generated.resources.felex_dir_not_writable
import fermata.shared.generated.resources.felex_dir_reset
import fermata.shared.generated.resources.module_felex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.aap.fermata.addons.felex.data.FelexProvider
import me.aap.fermata.addons.felex.data.dict.felexCacheDir
import me.aap.fermata.addons.felex.data.dict.felexDictDir
import me.aap.fermata.addons.felex.data.title
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.FolderPickerRoute
import me.aap.fermata.ui.component.FolderPickerScreen
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import okio.Path
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Serializable
data object FelexSettingsRoute : Route

/** In-app folder picker for the platforms without one; [cache] selects the progress folder. */
@Serializable
data class FelexDirPickerRoute(val cache: Boolean, val path: String? = null) : Route

/** Outlives the picker screen, which is popped on confirm. */
private val scope = MainScope()
private var notWritable by mutableStateOf(false)

/** The settings routes are shown in the settings stack. */
internal fun EntryProviderScope<Route>.felexSettingsEntries(nav: Navigator) {
	entry<FelexSettingsRoute> { FelexSettingsScreen({ nav.push(FelexDirPickerRoute(it)) }, nav::back) }
	entry<FelexDirPickerRoute> { r ->
		FolderPickerScreen(
			FolderPickerRoute(r.path),
			{ target ->
				val next = FelexDirPickerRoute(r.cache, (target as? FolderPickerRoute)?.path)
				if (nav.currentStack?.lastOrNull() is FelexDirPickerRoute) nav.replaceTop(next) else nav.push(next)
			},
			nav::back
		) { path ->
			setDir(r.cache, path.toPath())
			nav.pop()
		}
	}
}

@Composable
private fun FelexSettingsScreen(onOpenPicker: (cache: Boolean) -> Unit, onBack: () -> Unit) {
	PreferenceScreen(stringResource(Res.string.module_felex), onBack) {
		val p = getPlatform()
		DirRow(
			Icons.AutoMirrored.Filled.MenuBook,
			Res.string.felex_dict_dir,
			false,
			felexDictDir,
			p.configDirPath / "felex",
			onOpenPicker
		)
		DirRow(Icons.Filled.Folder, Res.string.felex_cache_dir, true, felexCacheDir, p.cacheDirPath / "felex", onOpenPicker)
		if (notWritable) PreferenceNote(stringResource(Res.string.felex_dir_not_writable), isError = true)
	}
}

@Composable
private fun DirRow(
	icon: ImageVector,
	title: StringResource,
	cache: Boolean,
	value: String,
	default: Path,
	onOpenPicker: (cache: Boolean) -> Unit
) {
	// Android: SAF returns the picked folder directly. Other platforms return null: open the in-app picker.
	val pick = getPlatform().folderPicker { if (it != null) setDir(cache, it) else onOpenPicker(cache) }
	PreferenceRow(
		icon,
		stringResource(title),
		summary =
			if (value.isEmpty()) stringResource(Res.string.felex_dir_default, default.toString()) else show(value.toPath()),
		onClick = pick,
		trailing =
			if (value.isEmpty()) {
				null
			} else {
				{ TextButton({ setDir(cache, null) }) { Text(stringResource(Res.string.felex_dir_reset)) } }
			}
	)
}

private fun show(p: Path) = getPlatform().displayName(p).takeIf { it != p.name } ?: p.toString()

/** Null is the default folder. The progress folder must be writable, the progress would be lost otherwise. */
private fun setDir(cache: Boolean, path: Path?) = scope.launch {
	if (cache && path != null) {
		notWritable =
			withContext(Dispatchers.IO) {
				val fs = getPlatform().fileSystem
				val probe = path / ".felex"
				runCatching {
					fs.write(probe) {}
					fs.delete(probe)
				}.isFailure
			}
		if (notWritable) return@launch
	}
	notWritable = false
	if (cache) felexCacheDir = path?.toString().orEmpty() else felexDictDir = path?.toString().orEmpty()
	FelexProvider.reset()
}
