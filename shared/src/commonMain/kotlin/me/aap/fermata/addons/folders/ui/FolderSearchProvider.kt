package me.aap.fermata.addons.folders.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.search_folder
import fermata.shared.generated.resources.search_subtitle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.addons.folders.data.FolderQuery
import me.aap.fermata.addons.folders.data.searchFolders
import me.aap.fermata.media.Media
import me.aap.fermata.media.file.FileMediaProvider
import me.aap.fermata.ui.component.SearchField

/** The text matches the titles. */
internal object FolderSearchProvider : SearchProvider {
	override val id = "folders"
	override val title = "Folders"
	private var folder by mutableStateOf("")
	private var subtitle by mutableStateOf("")

	@Composable
	override fun Filters(onSearch: () -> Unit) {
		SearchField(folder, Res.string.search_folder, onSearch) { folder = it }
		SearchField(subtitle, Res.string.search_subtitle, onSearch) { subtitle = it }
	}

	override fun search(text: String): Flow<Media> {
		val q = FolderQuery(folder.trim(), text.trim(), subtitle.trim())
		// A blank query would walk every root, remote ones included.
		return if (q.folder.isEmpty() && !q.files) emptyFlow() else searchFolders(FileMediaProvider, q)
	}
}
