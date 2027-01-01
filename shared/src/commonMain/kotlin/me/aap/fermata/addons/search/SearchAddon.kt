package me.aap.fermata.addons.search

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_search
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.search.ui.SearchScreen
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route

@Serializable
data object SearchRoute : Route

/** One tab per search provider of the active addons; a found media is shown in its own launcher. */
object SearchAddon : Addon {
	override val id = "search"
	override val name = "Search"
	override val icon = IconRef.Res(Res.drawable.ic_search)

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(SearchRoute::class, SearchRoute.serializer())
	}

	/** A [me.aap.fermata.api.searchLink] query, consumed by the screen. */
	private val query = MutableStateFlow<String?>(null)

	override fun start(ctx: AddonContext) {
		ctx.launcher(id, name, icon, SearchRoute)
		ctx.screens { entry<SearchRoute> { SearchScreen(ctx.searchProviders, query, ctx.app::open) } }
		ctx.linkHandler {
			query.value = it
			true
		}
	}
}
