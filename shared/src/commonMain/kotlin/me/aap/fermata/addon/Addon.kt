package me.aap.fermata.addon

import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.EntryProviderScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import me.aap.fermata.api.AppActions
import me.aap.fermata.api.AppApi
import me.aap.fermata.api.Tool
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.ServiceType
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.LauncherGroup
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.web.WebEngine
import okio.Path

interface Addon {
	val id: String
	val name: String
	val icon: IconRef
	val version: String get() = ""
	val enabledByDefault: Boolean get() = true

	/** Static: the navigator serializers are fixed at startup, so these are registered even when disabled. */
	fun PolymorphicModuleBuilder<Route>.routes() {}

	fun start(ctx: AddonContext)
}

interface VoiceAssistant {
	fun activate()
}

enum class OverlaySlot {
	/** Floating bottom-center on Android, docked non-overlapping at bottom on desktop. */
	Bottom,

	/** Free-positioned full-screen overlay (Android-only custom placement). */
	Free
}

class Overlay(val slot: OverlaySlot, val content: @Composable () -> Unit)

/** Everything registered here is undone, and the scope is cancelled, when the addon stops. */
interface AddonContext : CoroutineScope {
	val app: AppActions
	val playback: PlaybackService
	val web: WebEngine

	/** App tools, for the addons driving the app, e.g. an LLM agent. */
	val api: AppApi

	/** Of all the active addons. */
	val searchProviders: StateFlow<List<SearchProvider>>

	/** Of all the active addons, see [voiceAssistant]. */
	val assistants: StateFlow<List<VoiceAssistant>>

	/** `configDir/addons/<id>.cfg`. */
	val prefs: PrefStore

	/** A home tile; [id] equal to the addon id is the main launcher, any other one is `<addonId>/<id>`. */
	fun launcher(id: String, title: String, icon: IconRef, root: Route, group: LauncherGroup = LauncherGroup.Addon)

	/** Rendered after the core screens; the addon of the current launcher wins for a route registered twice. */
	fun screens(block: EntryProviderScope<Route>.(Navigator) -> Unit)

	fun mediaProvider(p: MediaProvider, listed: Boolean = true)

	fun <T : Any> service(type: ServiceType<T>, p: ServiceProvider<T>)

	/** Opened from the addon's row in Settings > Addons; [route] is rendered by the [screens]. */
	fun settingsPage(route: Route)

	fun searchProvider(p: SearchProvider)

	/** Rows of the system home screen, see [AddonManager.home]. */
	fun homeChannels(channels: Flow<List<HomeChannel>>)

	/** Called by [AddonManager.refreshHome], e.g. periodically in the background. */
	fun homeRefresh(block: suspend () -> Unit)

	/**
	 * Handles the untrusted [me.aap.fermata.api.addonLink] urls of this addon; its launcher is shown if handled.
	 * [http]: also offered untrusted http(s) links, e.g. of an intent; the handler returns false for links not its own.
	 */
	fun linkHandler(http: Boolean = false, handler: suspend (url: String) -> Boolean)

	/** Replaces the media player for the playables of [scheme]. */
	fun playerUi(scheme: String, content: @Composable PlayerUi.(Playable) -> Unit)

	/** Overrides the built-in and earlier panels for its slot and the media it accepts; [playerUi] has priority. */
	fun controlPanel(panel: ControlPanel)

	/** Added to the action row of the audio panel. */
	fun controlAction(action: ControlAction)

	/** Called when the app saves its state. */
	fun onFlush(block: () -> Unit)

	/** API tools of the addon, see [me.aap.fermata.api.AppApi]. */
	fun tools(tools: List<Tool<*, *>>)

	/** Run by [me.aap.fermata.ui.KeyAction.Assistant]; the last registered one of the active addons wins. */
	fun voiceAssistant(assistant: VoiceAssistant)

	/** Drawn above every screen on Android, or docked non-overlapping on desktop for [OverlaySlot.Bottom]. */
	fun overlay(slot: OverlaySlot = OverlaySlot.Bottom, content: @Composable () -> Unit)
}

/** A search tab; the filters are kept by the provider, so they survive leaving the search screen. */
interface SearchProvider {
	val id: String
	val title: String

	/** [onSearch] is the IME search action. */
	@Composable
	fun Filters(onSearch: () -> Unit) {}

	fun search(text: String): Flow<Media>
}

/** Installs the addons that can be added at runtime (JS). */
interface AddonInstaller {
	/** Static, as [Addon.routes]. */
	fun PolymorphicModuleBuilder<Route>.routes()

	/** Kind shown in the addon list, e.g. `JS`; null for the built-in ones. */
	fun kind(a: Addon): String?

	fun canUninstall(a: Addon): Boolean

	/** An addon read but not installed yet. */
	interface PendingAddon {
		val needsConsent: Boolean

		suspend fun install()

		/** What the user consents to; [onConfirm] is called on approval. */
		@Composable
		fun Consent(onDismiss: () -> Unit, onConfirm: () -> Unit)
	}

	/** Validates an addon zip; installing it replaces the installed or bundled one with its id. */
	suspend fun read(zip: ByteArray): PendingAddon

	suspend fun read(url: String): PendingAddon

	suspend fun uninstall(a: Addon)

	/** Of [createRoute], [catalogRoute], [reposRoute], [editRoute] and [folderPickerRoute]. */
	fun EntryProviderScope<Route>.screens(nav: Navigator)

	val createRoute: Route

	/** The addons available in the repositories. */
	val catalogRoute: Route

	/** The addon repositories. */
	val reposRoute: Route

	/** Null if [a] is not editable. */
	fun editRoute(a: Addon): Route?

	/** The in-app picker of the [folder], for the platforms without one. */
	val folderPickerRoute: Route

	/** Each subfolder with an addon is loaded in place, overriding the other addons with its id. */
	val folder: StateFlow<Path?>

	suspend fun setFolder(dir: Path?)

	/** Reloads the [folder] addons. */
	suspend fun reload()
}

class PlayerUi(val stop: () -> Unit)

class SettingsPage(val addon: String, val route: Route)

class Screens(val addon: String, val block: EntryProviderScope<Route>.(Navigator) -> Unit)

class PlayerUiEntry(val scheme: String, val content: @Composable PlayerUi.(Playable) -> Unit)
