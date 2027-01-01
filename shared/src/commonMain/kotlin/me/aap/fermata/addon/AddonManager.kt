package me.aap.fermata.addon

import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.EntryProviderScope
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import me.aap.fermata.api.AppActions
import me.aap.fermata.api.AppApi
import me.aap.fermata.api.Tool
import me.aap.fermata.api.collectCapped
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.ServiceType
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Launcher
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.web.WebEngine

/**
 * Starts the enabled [addons] and collects their contributions. The enabled state is stored in [appPrefs].
 * [coreHome] are the [home] rows of the app itself, listed first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddonManager(
	addons: List<Addon>,
	private val api: AppApi,
	private val playback: PlaybackService,
	internal val web: WebEngine,
	private val context: CoroutineContext = Dispatchers.Default,
	coreHome: Flow<List<HomeChannel>> = flowOf(emptyList())
) {
	private val job = SupervisorJob()
	private val running = LinkedHashMap<String, Context>()
	private val _all = MutableStateFlow(addons)
	private val _active = MutableStateFlow(emptyList<Addon>())
	private val _launchers = MutableStateFlow(emptyList<Launcher>())
	private val _screens = MutableStateFlow(emptyList<Screens>())
	private val _settingsPages = MutableStateFlow(emptyList<SettingsPage>())
	private val _searchProviders = MutableStateFlow(emptyList<SearchProvider>())
	private val _playerUis = MutableStateFlow(emptyList<PlayerUiEntry>())
	private val _controlPanels = MutableStateFlow(emptyList<ControlPanel>())
	private val _controlActions = MutableStateFlow(emptyList<ControlAction>())
	private val _assistants = MutableStateFlow(emptyList<VoiceAssistant>())
	private val _overlays = MutableStateFlow(emptyList<Overlay>())
	private val _home = MutableStateFlow(listOf(coreHome))
	private val refreshers = MutableStateFlow(emptyList<Pair<String, suspend () -> Unit>>())
	private val linkHandlers = MutableStateFlow(emptyList<LinkHandler>())
	val all: StateFlow<List<Addon>> = _all.asStateFlow()
	val active: StateFlow<List<Addon>> = _active.asStateFlow()
	val launchers: StateFlow<List<Launcher>> = _launchers.asStateFlow()
	val screens: StateFlow<List<Screens>> = _screens.asStateFlow()
	val settingsPages: StateFlow<List<SettingsPage>> = _settingsPages.asStateFlow()
	val searchProviders: StateFlow<List<SearchProvider>> = _searchProviders.asStateFlow()
	val playerUis: StateFlow<List<PlayerUiEntry>> = _playerUis.asStateFlow()
	val controlPanels: StateFlow<List<ControlPanel>> = _controlPanels.asStateFlow()
	val controlActions: StateFlow<List<ControlAction>> = _controlActions.asStateFlow()
	val assistants: StateFlow<List<VoiceAssistant>> = _assistants.asStateFlow()
	val overlays: StateFlow<List<Overlay>> = _overlays.asStateFlow()

	/** The rows of the app and the active addons; an addon channel id is `<addonId>/<id>`. Collected on the addon context. */
	val home: StateFlow<List<HomeChannel>> =
		_home
			.flatMapLatest { l -> combine(l) { it.asList().flatten() } }
			.stateIn(CoroutineScope(job + context), SharingStarted.Lazily, emptyList())

	/** Set once by the app, before [routes] is used. */
	var installer: AddonInstaller? = null

	/** Set once by the app; addons may use it only after [start] returns, as the app needs the started launchers. */
	lateinit var app: AppActions

	/** Of every addon, as the routes must be known before any starts. */
	fun routes(builder: PolymorphicModuleBuilder<Route>) {
		installer?.run { builder.routes() }
		_all.value.forEach { with(it) { builder.routes() } }
	}

	fun start() = _all.value.filter(::isEnabled).forEach(::start)

	fun isEnabled(a: Addon) = appPrefs.get(KEY + a.id, Codec.bool.decode) ?: a.enabledByDefault

	fun setEnabled(a: Addon, enabled: Boolean) {
		appPrefs.set(KEY + a.id, enabled.takeIf { it != a.enabledByDefault }, Codec.bool.encode)
		if (enabled) start(a) else stop(a)
	}

	fun flush() = running.values.forEach(Context::flush)

	/** Runs the [AddonContext.homeRefresh] hooks concurrently, each failure logged, all cut at [HOME_REFRESH_TIMEOUT]. */
	suspend fun refreshHome() {
		withTimeoutOrNull(HOME_REFRESH_TIMEOUT) {
			supervisorScope {
				refreshers.value.forEach { (id, block) ->
					launch(CoroutineExceptionHandler { _, e -> Log.e(e) { "Failed to refresh home of addon $id" } }) { block() }
				}
			}
		}
	}

	/** The [AddonContext.linkHandler] of the active [addon]. */
	fun linkHandler(addon: String) = linkHandlers.value.lastOrNull { it.addon == addon }?.handler

	/** The latest [AddonContext.linkHandler] of each active addon registered with http, the latest addon first. */
	fun httpHandlers() = linkHandlers.value
		.asReversed()
		.distinctBy { it.addon }
		.filter { it.http }
		.map { it.addon to it.handler }

	/** Merges all the [searchProviders], cut as [me.aap.fermata.api.searchTool]; a failing provider is skipped. */
	fun search(text: String, limit: Int): Flow<Media> = flow {
		_searchProviders.value
			.map { p -> p.search(text).catch { e -> Log.e(e) { "Search ${p.id} failed" } } }
			.merge()
			.collectCapped(limit) { emit(it) }
	}

	/** Adds [a] or replaces the addon with its id, restarting it if running. */
	fun add(a: Addon) {
		val restart = running.containsKey(a.id)
		running[a.id]?.let { stop(it.addon) }
		_all.update { l -> if (l.any { it.id == a.id }) l.map { if (it.id == a.id) a else it } else l + a }
		if (restart || isEnabled(a)) start(a)
	}

	/** Stops and forgets [a]; its enabled state is dropped. */
	fun remove(a: Addon) {
		stop(a)
		appPrefs.set<Boolean>(KEY + a.id, null, Codec.bool.encode)
		_all.update { l -> l.filterNot { it.id == a.id } }
	}

	private fun start(a: Addon) {
		if (running.containsKey(a.id)) return
		val ctx = Context(a)
		running[a.id] = ctx
		runCatching { a.start(ctx) }.onFailure {
			Log.e(it) { "Failed to start addon ${a.id}" }
			running.remove(a.id)
			ctx.stop()
			return
		}
		updateActive()
	}

	private fun stop(a: Addon) {
		running.remove(a.id)?.stop() ?: return
		updateActive()
	}

	private fun updateActive() {
		_active.value = _all.value.filter { running.containsKey(it.id) }
	}

	private inner class Context(val addon: Addon) : AddonContext {
		override val coroutineContext = SupervisorJob(job) + context
		override val app get() = this@AddonManager.app
		override val playback get() = this@AddonManager.playback
		override val web get() = this@AddonManager.web
		override val api get() = this@AddonManager.api
		override val searchProviders get() = this@AddonManager.searchProviders
		override val assistants get() = this@AddonManager.assistants
		private var store: FilePrefStore? = null
		override val prefs: PrefStore
			get() =
				store ?: getPlatform().let { p ->
					FilePrefStore(p.configDirPath / "addons" / "${addon.id}.cfg", p.fileSystem).also { store = it }
				}
		private val undo = ArrayList<() -> Unit>()
		private val flushers = ArrayList<() -> Unit>()

		private fun <T : Any> add(flow: MutableStateFlow<List<T>>, item: T) {
			flow.update { it + item }
			undo += { flow.update { l -> l.filterNot { it === item } } }
		}

		override fun launcher(id: String, title: String, icon: IconRef, root: Route, group: LauncherGroup) =
			add(_launchers, Launcher(if (id == addon.id) id else "${addon.id}/$id", title, icon, root, group))

		override fun screens(block: EntryProviderScope<Route>.(Navigator) -> Unit) = add(_screens, Screens(addon.id, block))

		override fun mediaProvider(p: MediaProvider, listed: Boolean) {
			undo += MediaLib.register(p, listed)::close
		}

		override fun tools(tools: List<Tool<*, *>>) {
			undo += api.register(tools, addon.id)::close
		}

		override fun voiceAssistant(assistant: VoiceAssistant) = add(_assistants, assistant)

		override fun overlay(slot: OverlaySlot, content: @Composable () -> Unit) = add(_overlays, Overlay(slot, content))

		override fun <T : Any> service(type: ServiceType<T>, p: ServiceProvider<T>) {
			undo += Services.register(type, p)::close
		}

		override fun settingsPage(route: Route) = add(_settingsPages, SettingsPage(addon.id, route))

		override fun searchProvider(p: SearchProvider) = add(_searchProviders, p)

		override fun homeChannels(channels: Flow<List<HomeChannel>>) = add(
			_home,
			channels
				.map { l -> l.map { HomeChannel("${addon.id}/${it.id}", it.title, it.items) } }
				.onStart { emit(emptyList()) }
				.catch { Log.e(it) { "Failed to load home of addon ${addon.id}" } }
		)

		override fun homeRefresh(block: suspend () -> Unit) = add(refreshers, addon.id to block)

		override fun linkHandler(http: Boolean, handler: suspend (url: String) -> Boolean) =
			add(linkHandlers, LinkHandler(addon.id, http, handler))

		override fun playerUi(scheme: String, content: @Composable PlayerUi.(Playable) -> Unit) =
			add(_playerUis, PlayerUiEntry(scheme, content))

		override fun controlPanel(panel: ControlPanel) = add(_controlPanels, panel)

		override fun controlAction(action: ControlAction) = add(_controlActions, action)

		override fun onFlush(block: () -> Unit) {
			flushers += block
		}

		fun flush() {
			flushers.forEach { runCatching(it).onFailure { e -> Log.e(e) { "Failed to flush addon ${addon.id}" } } }
			store?.flush()
		}

		fun stop() {
			cancel()
			flush()
			undo.asReversed().forEach { runCatching(it).onFailure { e -> Log.e(e) { "Failed to stop addon ${addon.id}" } } }
			undo.clear()
		}
	}

	private companion object {
		const val KEY = "addon."
		val HOME_REFRESH_TIMEOUT = 1.minutes
	}

	private class LinkHandler(val addon: String, val http: Boolean, val handler: suspend (String) -> Boolean)
}
