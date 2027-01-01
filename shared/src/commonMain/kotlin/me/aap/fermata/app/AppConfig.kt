package me.aap.fermata.app

import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.addon.recentHome
import me.aap.fermata.addons.ai.AiAddon
import me.aap.fermata.addons.browser.BrowserAddon
import me.aap.fermata.addons.felex.FelexAddon
import me.aap.fermata.addons.folders.FoldersAddon
import me.aap.fermata.addons.playlists.PlaylistsAddon
import me.aap.fermata.addons.search.SearchAddon
import me.aap.fermata.addons.tv.TvAddon
import me.aap.fermata.addons.web.WebAddonInstaller
import me.aap.fermata.api.AppApi
import me.aap.fermata.api.AppControl
import me.aap.fermata.api.tools.mediaTools
import me.aap.fermata.api.tools.navTools
import me.aap.fermata.api.tools.playbackTools
import me.aap.fermata.api.tools.settingsTools
import me.aap.fermata.api.tools.webTools
import me.aap.fermata.core.cache.FileCache
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.applyAppLanguage
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.prefs.statePrefs
import me.aap.fermata.download.downloadEngine
import me.aap.fermata.download.ui.downloadRoutes
import me.aap.fermata.media.ExternalMediaProvider
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.file.FileMediaProvider
import me.aap.fermata.media.playlist.PlaylistProvider
import me.aap.fermata.nav.NavStore
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.routeSerializers
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Caster
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SurfaceContent
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.adblock.adBlocker

val builtInAddons: List<Addon> =
	listOf(FoldersAddon, PlaylistsAddon, TvAddon, BrowserAddon, SearchAddon, FelexAddon, AiAddon)

class AppConfig(
	val playerFactory: PlayerFactory,
	val surfaceContent: SurfaceContent,
	val playbackService: PlaybackService,
	val webEngine: WebEngine,
	val caster: Caster?,
	val control: AppControl,
	val addons: AddonManager,
	val api: AppApi
)

internal fun migrateSectionOrder(): List<String> {
	val old = appPrefs.get("screenOrder") { it.split('|') }
	appPrefs.set<String>("screenOrder", null) { it }
	val builtIn = setOf("folders", "playlists", "tv", "browser")
	return old
		.orEmpty()
		.map(String::lowercase)
		.filter { it in builtIn }
		.distinct()
}

fun installApp(
	platform: Platform,
	playerFactory: PlayerFactory,
	surfaceContent: SurfaceContent,
	webEngine: WebEngine,
	caster: Caster? = null,
	addons: List<Addon> = builtInAddons
): AppConfig {
	installPlatform(platform)
	applyAppLanguage(appVm().effectiveLanguage)
	// Needed without the Folders/Playlists addons: playback, Play URL and Add to playlist.
	MediaLib.register(FileMediaProvider, listed = false)
	MediaLib.register(PlaylistProvider, listed = false)
	MediaLib.register(ExternalMediaProvider, listed = false)
	// Engine-wide: the addon pages are filtered too.
	webEngine.requestFilter = adBlocker
	adBlocker.start()
	val service =
		PlaybackService(
			playerFactory = playerFactory,
			audioFocus = platform.audioFocus(),
			caster = caster,
			translate = {
					engine,
					texts,
					src,
					tgt,
					before
				->
				downloadEngine.translate(engine.impl, engine.path, texts, src, tgt, before)
			},
			subtitleCache = FileCache("subtitles", 32L shl 20, suffix = ".srt")
		)
	val api = AppApi()
	val manager = AddonManager(addons, api, service, webEngine, coreHome = recentHome())
	val installer = WebAddonInstaller(manager)
	manager.installer = installer
	installer.load().forEach(manager::add)
	manager.start()
	installer.autoUpdate()
	// After start: the restored current launcher must be among the launchers, or it is reset.
	val store =
		object : NavStore {
			override fun load() = statePrefs.get("nav") { it }

			override fun save(value: String) = statePrefs.set("nav", value) { it }

			override fun flush() = statePrefs.flush()
		}
	val navigator =
		Navigator(
			store,
			routeSerializers {
				manager.routes(this)
				downloadRoutes()
			},
			manager.launchers.value,
			migrateSectionOrder()
		)
	val control =
		AppControl(
			service,
			navigator,
			manager.launchers,
			{ s -> manager.playerUis.value.any { it.scheme == s } },
			{
				manager.assistants.value.lastOrNull()?.let {
					it.activate()
					true
				} ?: false
			},
			manager::linkHandler,
			manager::httpHandlers
		) {
			flushPrefs(manager)
		}
	manager.app = control
	api.register(
		playbackTools(control) + mediaTools(control) + navTools(control) + settingsTools() + webTools() +
			appTools(manager, control, api)
	)
	return AppConfig(playerFactory, surfaceContent, service, webEngine, caster, control, manager, api)
}
