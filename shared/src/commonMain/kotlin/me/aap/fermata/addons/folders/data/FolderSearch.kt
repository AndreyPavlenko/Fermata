package me.aap.fermata.addons.folders.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.aap.fermata.api.Doc
import me.aap.fermata.api.SearchArgs
import me.aap.fermata.api.Tool
import me.aap.fermata.api.searchTool
import me.aap.fermata.core.service.MediaMeta
import me.aap.fermata.core.util.has
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable

/** Empty fields match all. */
class FolderQuery(val folder: String, val title: String, val subtitle: String) {
	val files get() = title.isNotEmpty() || subtitle.isNotEmpty()
}

/**
 * Recursively walks [root]. Without title/subtitle, emits folders matching [FolderQuery.folder];
 * otherwise emits files under matching folders whose meta matches title and subtitle.
 * shortcut: no cycle detection, a directory symlink loop recurses until the stack overflows.
 */
fun searchFolders(root: Browsable, q: FolderQuery, meta: suspend (Media) -> MediaMeta? = MediaLib::meta): Flow<Media> =
	flow {
		suspend fun walk(b: Browsable, inMatch: Boolean) {
			val children =
				try {
					b.children()
				} catch (e: CancellationException) {
					throw e
				} catch (_: Exception) {
					emptyList()
				}
			children.forEach { m ->
				when (m) {
					is Browsable -> {
						val hit = m.name.has(q.folder)
						if (hit && !q.files) emit(m)
						walk(m, inMatch || hit)
					}

					is Playable -> {
						if (inMatch && q.files) {
							meta(m)?.let {
								if ((it.title ?: m.name).has(q.title) && it.subtitle.has(q.subtitle)) emit(m)
							}
						}
					}
				}
			}
		}
		walk(root, q.folder.isEmpty())
	}

@Serializable
private class FolderArgs(
	@Doc("Media title substring.") val text: String = "",
	@Doc("Folder name substring.") val folder: String = "",
	@Doc("Media subtitle substring.") val subtitle: String = "",
	@Doc("Max hits, default 20.") override val limit: Int = 20
) : SearchArgs

@Serializable
private class FolderHit(val id: String, val name: String, val type: String)

internal fun folderSearchTool(root: Browsable): Tool<*, *> = searchTool<FolderArgs, FolderHit>(
	"folders",
	"Search the local media folders. Without text and subtitle finds folders, else media items in them. At least one filter required."
) { a ->
	require(a.text.isNotBlank() || a.folder.isNotBlank() || a.subtitle.isNotBlank()) { "No filter" }
	searchFolders(root, FolderQuery(a.folder.trim(), a.text.trim(), a.subtitle.trim()))
		.map { FolderHit(it.id, it.name, if (it is Browsable) "folder" else "item") }
}
