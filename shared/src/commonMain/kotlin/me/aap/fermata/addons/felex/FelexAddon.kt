package me.aap.fermata.addons.felex

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_dictionary
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.felex.data.FelexProvider
import me.aap.fermata.addons.felex.data.dict.DictMgr
import me.aap.fermata.addons.felex.ui.FelexDirPickerRoute
import me.aap.fermata.addons.felex.ui.FelexScreen
import me.aap.fermata.addons.felex.ui.FelexSettingsRoute
import me.aap.fermata.addons.felex.ui.TutorScreen
import me.aap.fermata.addons.felex.ui.felexSettingsEntries
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.route

object FelexAddon : Addon {
	override val id = "felex"
	override val name = "Felex"
	override val icon = IconRef.Res(Res.drawable.ic_dictionary)
	override val enabledByDefault: Boolean get() = false

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(FelexSettingsRoute::class, FelexSettingsRoute.serializer())
		subclass(FelexDirPickerRoute::class, FelexDirPickerRoute.serializer())
	}

	override fun start(ctx: AddonContext) {
		ctx.launcher(id, name, icon, FelexProvider.route())
		ctx.mediaProvider(FelexProvider)
		ctx.settingsPage(FelexSettingsRoute)
		ctx.playerUi(FelexProvider.scheme) { TutorScreen(ctx.playback, it, stop) }
		ctx.onFlush { DictMgr.flushBlocking() }
		ctx.tools(felexTools(ctx))
		ctx.screens { nav ->
			entry<MediaRoute> { route ->
				FelexScreen(route.id, nav::back) { if (it is Playable) ctx.playback.play(it) else nav.push(it.route()) }
			}
			felexSettingsEntries(nav)
		}
	}
}
