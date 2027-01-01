package me.aap.fermata.addons.folders

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_root
import fermata.shared.generated.resources.ic_folders
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.folders.data.folderSearchTool
import me.aap.fermata.addons.folders.ui.FolderSearchProvider
import me.aap.fermata.addons.folders.ui.FoldersScreen
import me.aap.fermata.media.Playable
import me.aap.fermata.media.file.FileMediaProvider
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.MediaSettingsRoute
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.nav.ProvideMenuActions
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.route
import me.aap.fermata.ui.component.FolderPickerRoute
import me.aap.fermata.ui.component.FolderPickerScreen
import org.jetbrains.compose.resources.stringResource

object FoldersAddon : Addon {
	override val id = "folders"
	override val name = "Folders"
	override val icon = IconRef.Res(Res.drawable.ic_folders)

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(FolderPickerRoute::class, FolderPickerRoute.serializer())
	}

	override fun start(ctx: AddonContext) {
		val root = MediaRoute(FileMediaProvider.id)
		ctx.launcher(id, name, icon, root, LauncherGroup.Library)
		ctx.mediaProvider(FileMediaProvider)
		ctx.searchProvider(FolderSearchProvider)
		ctx.tools(listOf(folderSearchTool(FileMediaProvider)))
		ctx.screens { nav ->
			entry<MediaRoute> { route ->
				ProvideMenuActions(
					MenuAction("folders-root", stringResource(Res.string.folders_root), Icons.Filled.Folder, {
						nav.replaceStack(id, listOf(root))
					})
				) {
					FoldersScreen(route.id, { media ->
						if (media is Playable) ctx.playback.play(media) else nav.push(media.route())
					}, { nav.push(FolderPickerRoute(remote = true)) }, { nav.push(MediaSettingsRoute(it.id)) })
				}
			}
			entry<FolderPickerRoute> { route ->
				FolderPickerScreen(
					route = route,
					onNavigate = { target ->
						if (target is FolderPickerRoute && nav.currentStack?.lastOrNull() is FolderPickerRoute) {
							nav.replaceTop(target)
						} else {
							nav.push(target)
						}
					},
					onBack = nav::back,
					onConfirm = { location ->
						FileMediaProvider.addRoot(location)
						nav.pop()
					}
				)
			}
		}
	}
}
