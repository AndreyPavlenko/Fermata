package me.aap.fermata.addons.browser

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_browser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.browser.data.BrowserTabs
import me.aap.fermata.addons.browser.data.toWebUrl
import me.aap.fermata.addons.browser.ui.BrowserScreen
import me.aap.fermata.api.Doc
import me.aap.fermata.api.tool
import me.aap.fermata.nav.HandleBack
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route

@Serializable
data object BrowserRoute : Route

@Serializable
private class BrowserOpenArgs(
	@Doc("Web address or search query")
	val url: String
)

private val httpUrl = Regex("https?://", RegexOption.IGNORE_CASE)

object BrowserAddon : Addon {
	override val id = "browser"
	override val name = "Browser"
	override val icon = IconRef.Res(Res.drawable.ic_browser)

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(BrowserRoute::class, BrowserRoute.serializer())
	}

	override fun start(ctx: AddonContext) {
		val tabs = BrowserTabs(ctx.web)
		ctx.coroutineContext.job.invokeOnCompletion { tabs.closeAll() }
		ctx.launch(Dispatchers.Main) { tabs.persist() }
		ctx.launcher(id, name, icon, BrowserRoute)
		// Not registered with http: it would claim the links of the other addons and of media.
		ctx.linkHandler { url -> httpUrl.matchesAt(url, 0).also { if (it) tabs.show(url) } }
		ctx.tools(
			listOf(
				tool<BrowserOpenArgs, Unit>(
					"browser_open",
					"Open a web page, or search for a query, in the browser and show it to the user."
				) { a ->
					require(a.url.isNotBlank()) { "Blank url" }
					tabs.show(toWebUrl(a.url))
					ctx.app.launch(id)
				}
			)
		)
		ctx.screens { nav ->
			entry<BrowserRoute> {
				HandleBack(tabs::back)
				BrowserScreen(tabs, nav::home)
			}
		}
	}
}
