package me.aap.fermata.addons.web

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Web
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.browser_main_page
import fermata.shared.generated.resources.ic_browser
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addons.web.data.WebAddonFiles
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.mediaScheme
import me.aap.fermata.addons.web.ui.WebAddonNotice
import me.aap.fermata.addons.web.ui.WebAddonScreen
import me.aap.fermata.addons.web.ui.WebAddonSettingsScreen
import me.aap.fermata.api.Tool
import me.aap.fermata.core.util.Log
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.nav.ProvideMenuActions
import me.aap.fermata.nav.Route
import org.jetbrains.compose.resources.stringResource

/** The page of the JS addon [id]. One serializer for all the JS addons, so installing needs no new one. */
@Serializable
data class WebAddonRoute(val id: String) : Route

@Serializable
data class WebAddonSettingsRoute(val id: String) : Route

/** Of the same addon id, the later source wins. */
enum class WebAddonSource { INSTALLED, CUSTOM, FOLDER }

/** `.origin.json` of an addon installed from the folder [path] of [repo]; [sha] is the folder tree sha. */
@Serializable
data class WebAddonOrigin(val repo: String, val path: String, val sha: String)

internal fun WebAddonManifest.iconRef(files: WebAddonFiles) =
	icon?.let { p -> IconRef.Image { files.read(p) } } ?: IconRef.Res(Res.drawable.ic_browser)

/** A JS addon: a site, a bundled app and a background page, each optional, in the [AddonContext.web] engine; see [WebAddonHost]. */
class WebAddon(
	val manifest: WebAddonManifest,
	internal val files: WebAddonFiles,
	val source: WebAddonSource,
	/** Null if not installed from a repository. */
	val origin: WebAddonOrigin?,
	/** Checks and installs the updates on the settings page. */
	internal val installer: WebAddonInstaller
) : Addon {
	override val id = manifest.id
	override val name = manifest.name
	override val version = manifest.version
	override val icon = manifest.iconRef(files)

	override fun start(ctx: AddonContext) {
		val host = WebAddonHost(this, ctx)
		// The handler runs on the thread completing the job; close() is main-only.
		ctx.coroutineContext.job.invokeOnCompletion { MainScope().launch { host.close() } }
		// Without a screen: the native media list, or no tile at all.
		when {
			host.visibleKind != null -> ctx.launcher(id, name, icon, WebAddonRoute(id))
			manifest.media != null -> ctx.launcher(id, name, icon, MediaRoute("${manifest.mediaScheme}://"))
		}
		// Unlisted unless `media.listed`: the played media must resolve after a restart, the search results on play.
		ctx.mediaProvider(host.media, manifest.media?.listed == true)
		host.media.search?.let(ctx::searchProvider)
		ctx.settingsPage(WebAddonSettingsRoute(id))
		ctx.homeChannels(host.home)
		ctx.overlay { WebAddonNotice(host) }
		if (manifest.home != null) ctx.homeRefresh(host::refresh)
		if (host.visibleKind != null) {
			// The site pages outside the origins load without the addon scripts.
			ctx.linkHandler(http = true) { url ->
				(
					host.inVisible(
						url
					) || (host.visibleKind == ContextKind.SITE && manifest.opens(url))
					).also { if (it) host.load(url) }
			}
		}
		if (manifest.tools.isNotEmpty()) {
			val prefix = id.replace('-', '_')
			// A name clash with another addon's tool must not keep this one from starting.
			runCatching {
				ctx.tools(
					manifest.tools.map { t ->
						Tool(
							"${prefix}_${t.name}",
							t.description,
							JsonObject.serializer(),
							JsonElement.serializer(),
							t.confirm,
							// Results come from the remote site.
							untrusted = true,
							schema = t.parameters
						) { a ->
							host.call(t, a)
						}
					}
				)
			}.onFailure { Log.e(it) { "Starting the addon $id without tools" } }
		}
		ctx.screens { nav ->
			if (host.visibleKind != null) {
				entry(WebAddonRoute(id)) {
					ProvideMenuActions(
						MenuAction("$id-main", stringResource(Res.string.browser_main_page), Icons.Filled.Web, host::main)
					) {
						WebAddonScreen(host, ctx.assistants.takeIf { manifest.tools.isNotEmpty() }, nav::back, nav::home)
					}
				}
			}
			entry(WebAddonSettingsRoute(id)) { WebAddonSettingsScreen(host, nav::back) }
		}
	}
}
