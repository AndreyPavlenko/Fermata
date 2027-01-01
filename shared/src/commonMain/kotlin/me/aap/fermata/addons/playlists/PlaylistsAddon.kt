package me.aap.fermata.addons.playlists

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_playlists
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.playlists.ui.PlaylistsScreen
import me.aap.fermata.media.Playable
import me.aap.fermata.media.playlist.PlaylistProvider
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.route

object PlaylistsAddon : Addon {
	override val id = "playlists"
	override val name = "Playlists"
	override val icon = IconRef.Res(Res.drawable.ic_playlists)

	override fun start(ctx: AddonContext) {
		ctx.launcher(id, name, icon, PlaylistProvider.route(), LauncherGroup.Library)
		ctx.mediaProvider(PlaylistProvider)
		ctx.screens { nav ->
			entry<MediaRoute> { route ->
				PlaylistsScreen(route.id) { if (it is Playable) ctx.playback.play(it) else nav.push(it.route()) }
			}
		}
	}
}
