package me.aap.fermata.app

import kotlinx.serialization.Serializable
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.api.APP_CONTEXT
import me.aap.fermata.api.AppApi
import me.aap.fermata.api.AppControl
import me.aap.fermata.api.Doc
import me.aap.fermata.api.Tool
import me.aap.fermata.api.notFound
import me.aap.fermata.api.tool
import me.aap.fermata.api.tools.NavLauncher
import me.aap.fermata.api.tools.NavRoute
import me.aap.fermata.api.tools.orNull
import me.aap.fermata.api.tools.routeInfo

@Serializable
private class AddonInfo(val id: String, val name: String, val version: String, val enabled: Boolean)

@Serializable
private class AppContext(
	@Doc("Launcher the user is in, null on home or a system screen") val launcher: NavLauncher?,
	@Doc("Top screen of the launcher") val screen: NavRoute?,
	@Doc("Tools of this launcher: requests are about it, so use them first") val tools: List<String>?,
	@Doc("Media loaded in the player") val playing: Playing?
)

@Serializable
private class Playing(
	@Doc("Id of the media") val mediaId: String,
	@Doc("Title of the media") val title: String?,
	@Doc("Playback status, e.g. Playing or Paused") val status: String
)

@Serializable
private class AddonEnabledArgs(
	@Doc("Addon id from addons_list.") val id: String,
	@Doc("True to enable the addon, false to disable it.") val enabled: Boolean
)

internal fun appTools(addons: AddonManager, control: AppControl, api: AppApi): List<Tool<*, *>> = listOf(
	tool<Unit, List<AddonInfo>>(
		"addons_list",
		"List the installed addons with their versions and enabled state.",
		readOnly = true
	) {
		addons.all.value.map { AddonInfo(it.id, it.name, it.version, addons.isEnabled(it)) }
	},
	tool<AddonEnabledArgs, Unit>("addons_set_enabled", "Enable or disable an addon by id.") { a ->
		addons.setEnabled(addons.all.value.find { it.id == a.id } ?: notFound("addon ${a.id}"), a.enabled)
	},
	tool<Unit, AppContext>(
		APP_CONTEXT,
		"Get where the user is now: the launcher, the top screen, the tools of that launcher and the media playing. Attached to every request; call it again after navigating.",
		readOnly = true
	) {
		val nav = control.navigator
		val launcher = nav.launchers.find { it.id == nav.current }?.let { NavLauncher(it.id, it.title) }
		val media = control.playback.current.value
		val s = control.playback.state.value
		AppContext(
			launcher,
			nav.currentStack?.lastOrNull()?.let { routeInfo(it) },
			launcher?.let { api.toolsOf(it.id.substringBefore('/')) }.orEmpty().ifEmpty { null },
			media?.let { Playing(it.id, s.title.orNull(), s.status.name) }
		)
	}
)
