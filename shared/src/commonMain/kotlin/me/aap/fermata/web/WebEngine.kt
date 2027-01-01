package me.aap.fermata.web

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.ktor.http.HttpStatusCode
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import me.aap.fermata.core.util.Log
import me.aap.fermata.web.adblock.adBlockScript
import me.aap.fermata.web.adblock.scriptlets

/** Decides whether a page may load a resource. Called on engine threads, so it must not block for long. */
fun interface RequestFilter {
	/** [type] is an adblock request type, e.g. `script`. Main-frame navigations are never passed here. */
	fun allow(url: String, pageUrl: String, type: String, method: String): Boolean

	/** Page rules for a document at [url] in the page [pageUrl], as JSON for [adBlockScript]; null for none. */
	fun pageRules(url: String, pageUrl: String): String? = null

	/** Selectors for newly seen classes and ids; [request] is JSON from [adBlockScript]. */
	fun hiddenSelectors(request: String, pageUrl: String): String? = null
}

private val extensionTypes =
	mapOf(
		"js" to "script",
		"mjs" to "script",
		"css" to "stylesheet",
		"woff" to "font",
		"woff2" to "font",
		"ttf" to "font",
		"otf" to "font",
		"mp4" to "media",
		"webm" to "media",
		"m3u8" to "media",
		"mpd" to "media",
		"mp3" to "media",
		"png" to "image",
		"jpg" to "image",
		"jpeg" to "image",
		"gif" to "image",
		"webp" to "image",
		"svg" to "image",
		"avif" to "image",
		"ico" to "image"
	)

/** Best guess of a request type where the engine does not report one. */
fun inferRequestType(url: String, accept: String?): String = when {
	accept == null -> null
	accept.startsWith("text/css") -> "stylesheet"
	accept.startsWith("image/") -> "image"
	accept.startsWith("text/html") -> "sub_frame"
	else -> null
}
	?: extensionTypes[
		url
			.substringBefore(
				'#'
			).substringBefore('?')
			.substringAfterLast('/')
			.substringAfterLast('.', "")
			.lowercase()
	]
	?: "other"

/** Whether [url] is of a local addon origin, e.g. `https://<id>.addon`: these get no adblock rules or scriptlets. */
fun isAddonUrl(url: String) = originOf(url)?.endsWith(".addon") == true

interface WebEngine {
	var requestFilter: RequestFilter?

	/** A [headless] session is never shown: it loads without [WebSession.Content] and plays no media. */
	fun createSession(headless: Boolean = false): WebSession

	/** Best effort: deletes the cookies and the storage of [origin], e.g. `https://<id>.addon`. */
	fun clearOrigin(origin: String)
}

/** A response served from memory. Not a redirect: Android can't serve 3xx. */
class WebResource(val status: Int, val mimeType: String, val headers: Map<String, String>, val body: ByteArray) {
	init {
		require(status in 100..599 && status !in 300..399) { "Invalid status: $status" }
	}

	val reason: String get() = HttpStatusCode.fromValue(status).description

	/** UTF-8 for text types, else null. */
	val charset: String?
		get() =
			"UTF-8".takeIf {
				mimeType.startsWith("text/") || mimeType.endsWith("javascript") || mimeType.endsWith("json") ||
					mimeType.endsWith("xml")
			}
}

/** A modal request shown by [WebSession.Content], e.g. a page's `alert`, `confirm` or `prompt`. */
class WebDialog(
	val kind: Kind,
	val message: String,
	/** The initial input of a [Kind.PROMPT]. */
	val default: String = "",
	/** Called once: [ok] is false if dismissed, [input] is the prompt's text. */
	internal val onResult: (ok: Boolean, input: String) -> Unit
) {
	enum class Kind { ALERT, CONFIRM, PROMPT }
}

data class WebState(
	val url: String = "",
	val title: String = "",
	val loading: Boolean = false,
	val canGoBack: Boolean = false,
	val canGoForward: Boolean = false,
	val fullscreen: Boolean = false,
	/** Why the main frame failed to load, cleared by the next navigation; null if it didn't. */
	val error: String? = null
)

@OptIn(ExperimentalAtomicApi::class)
private val ids = AtomicInt(0)

abstract class WebSession {
	/** Stable unique identity, e.g. for lazy list keys. */
	@OptIn(ExperimentalAtomicApi::class)
	val id = ids.incrementAndFetch()
	private val mutableState = MutableStateFlow(WebState())
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	val state: StateFlow<WebState> = mutableState.asStateFlow()
	private val mutableDialog = MutableStateFlow<WebDialog?>(null)

	/** The dialog [Content] shows. */
	val dialog: StateFlow<WebDialog?> = mutableDialog.asStateFlow()

	/** Callable from page and user scripts as `await __fermata.call(name, ...args)`. */
	val bindings = WebBindings()

	/**
	 * Serves local origins, e.g. `https://<id>.addon/`: a non-null result answers any request, main frame included,
	 * before [WebEngine.requestFilter] and the network. Called on engine threads.
	 */
	@Volatile
	var localHandler: ((url: String) -> WebResource?)? = null

	/**
	 * Asked on engine threads before a main-frame navigation the page starts, and on some engines before [load]: false cancels it.
	 * Null allows any.
	 */
	@Volatile
	var navigationFilter: ((url: String) -> Boolean)? = null

	/** Keeps the page active for background playback while off-screen or hidden (Android WebView). */
	open var keepAlive: Boolean = false

	/** Asks sites for their desktop version, from the next load on (Android WebView). */
	open var desktopMode: Boolean = false

	/** Notified when the host window's visibility changes. */
	var onWindowVisible: ((Boolean) -> Unit)? = null

	/** Composed [Content]s, changed on the main thread: with none, nobody can answer a dialog. */
	@Volatile
	private var dialogHosts = 0

	/** The current main-frame URL, updated as soon as a navigation requests it. */
	@Volatile
	protected var pageUrl = ""

	/** Read-only rule data for frames that can't get it synchronously. Pages can call these, so off the main thread. */
	protected fun addRuleBindings(filter: () -> RequestFilter?) {
		bindings.add("adblock.rules", public = true) { args ->
			withContext(Dispatchers.Default) {
				filter()?.pageRules(args[0].jsonPrimitive.content, pageUrl)?.let(Json::parseToJsonElement)
			} ?: JsonNull
		}
		bindings.add("adblock.hidden", public = true) { args ->
			withContext(Dispatchers.Default) {
				filter()?.hiddenSelectors(args[0].jsonPrimitive.content, pageUrl)?.let(Json::parseToJsonElement)
			} ?: JsonNull
		}
	}

	/** Runs the scriptlets of the main-frame [url] through the engine: CSP blocks eval in the page, not this. */
	protected fun injectScriptlets(url: String, filter: RequestFilter?) {
		filter ?: return
		scope.launch(Dispatchers.Default) {
			runCatching { filter.pageRules(url, url)?.let(::scriptlets) }
				.onSuccess { s ->
					// A stale page must not get them.
					if (s != null && pageUrl == url) evaluate(s)
				}.onFailure { Log.e(it) { "Scriptlets not applied to $url" } }
		}
	}

	/** Called on the main thread when the web view takes input focus. */
	var onFocus: () -> Unit = {}

	/** Shows [url] and [title] as the session's page without loading it. */
	fun preset(url: String, title: String) = update { it.copy(url = url, title = title) }

	abstract fun load(url: String)

	abstract fun back()

	abstract fun forward()

	abstract fun reload()

	abstract fun exitFullscreen()

	/** Supplies a trusted tap for user-gesture-gated Web APIs (e.g. fullscreen on resume); no-op when not needed. */
	open fun gesture() = Unit

	/** Runs [source] before page scripts in every document loaded from now on; returns a remover for future documents. */
	abstract fun addScript(source: String): () -> Unit

	/** Runs [source] in the top frame of the current page. */
	abstract fun evaluate(source: String)

	/** Delivers [data] to the page's `__fermata.on(event, cb)` listeners, if the page is of the [WebBindings.origins]. */
	fun emit(event: String, data: JsonElement = JsonNull) {
		// By the engine's URL, not in the page: a foreign page can fake any of its own checks.
		// The page check only guards a navigation race: the old document may still run when pageUrl is the new one.
		val origin = originOf(pageUrl) ?: return
		if (bindings.isAllowed(origin, true)) {
			evaluate("if (location.origin === ${JsonPrimitive(origin)}) window.__fermata?._emit(${JsonPrimitive(event)}, $data)")
		}
	}

	/** Shows [dialog] in [Content]; it is dismissed at once if another one is pending or [Content] is not composed. */
	fun show(dialog: WebDialog) {
		if (dialogHosts == 0 || !mutableDialog.compareAndSet(null, dialog)) {
			dialog.onResult(false, "")
		} else if (dialogHosts == 0) {
			// The last Content left between the check and the set.
			complete(dialog, false)
		}
	}

	/** Called by [Content] on entering and leaving the composition, main thread only; the last to leave dismisses the dialog. */
	fun dialogHost(composed: Boolean) {
		dialogHosts += if (composed) 1 else -1
		if (dialogHosts == 0) dialog.value?.let { complete(it, false) }
	}

	/** Completes [dialog] if it is still pending. */
	fun complete(dialog: WebDialog, ok: Boolean, input: String = "") {
		if (mutableDialog.compareAndSet(dialog, null)) dialog.onResult(ok, input)
	}

	@Composable
	abstract fun Content(modifier: Modifier)

	open fun close() {
		scope.cancel()
		dialog.value?.let { complete(it, false) }
	}

	protected fun update(change: (WebState) -> WebState) = mutableState.update(change)

	protected fun focused() {
		scope.launch { onFocus() }
	}

	/** [origin] and [mainFrame] identify the calling frame, checked against [WebBindings.origins]. */
	protected fun dispatch(request: String, origin: String?, mainFrame: Boolean, reply: (String) -> Unit) {
		scope.launch { reply(bindings.dispatch(request, origin, mainFrame)) }
	}
}
