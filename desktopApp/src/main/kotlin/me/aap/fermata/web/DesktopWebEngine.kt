package me.aap.fermata.web

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.luminance
import com.jetbrains.cef.JCefAppConfig
import java.awt.Canvas
import java.awt.Container
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.aap.fermata.browse
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.activeProxyUrl
import me.aap.fermata.hideNative
import me.aap.fermata.takeNativeFocus
import me.aap.fermata.ui.component.LocalNativeSurfaceGuard
import me.aap.fermata.ui.component.WebDialogHost
import me.aap.fermata.web.adblock.adBlockScript
import me.aap.fermata.web.adblock.scriptlets
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefMessageRouter
import org.cef.browser.CefRendering
import org.cef.callback.CefBeforeDownloadCallback
import org.cef.callback.CefCallback
import org.cef.callback.CefDownloadItem
import org.cef.callback.CefJSDialogCallback
import org.cef.callback.CefMediaAccessCallback.MediaPermissionFlags.DEVICE_AUDIO_CAPTURE
import org.cef.callback.CefQueryCallback
import org.cef.callback.CefResourceReadCallback
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefDownloadHandlerAdapter
import org.cef.handler.CefFocusHandler
import org.cef.handler.CefFocusHandlerAdapter
import org.cef.handler.CefJSDialogHandler
import org.cef.handler.CefJSDialogHandlerAdapter
import org.cef.handler.CefKeyboardHandler
import org.cef.handler.CefKeyboardHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefMessageRouterHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefCookieManager
import org.cef.network.CefRequest
import org.cef.network.CefResponse

private const val QUERY = "fermataQuery"

private const val HANDOVER_NS = 10_000_000_000L

private fun String.isWebUrl() = startsWith("https://", true) || startsWith("http://", true)

private fun adblockType(type: CefRequest.ResourceType) = when (type) {
	CefRequest.ResourceType.RT_SUB_FRAME -> "sub_frame"

	CefRequest.ResourceType.RT_STYLESHEET -> "stylesheet"

	CefRequest.ResourceType.RT_SCRIPT, CefRequest.ResourceType.RT_WORKER,
	CefRequest.ResourceType.RT_SHARED_WORKER, CefRequest.ResourceType.RT_SERVICE_WORKER
	-> "script"

	CefRequest.ResourceType.RT_IMAGE, CefRequest.ResourceType.RT_FAVICON -> "image"

	CefRequest.ResourceType.RT_FONT_RESOURCE -> "font"

	CefRequest.ResourceType.RT_OBJECT -> "object"

	CefRequest.ResourceType.RT_MEDIA -> "media"

	CefRequest.ResourceType.RT_XHR -> "xhr"

	CefRequest.ResourceType.RT_PING -> "ping"

	else -> "other"
}

/** Serves [res] from memory: no network, DNS or TLS. */
private class LocalResource(private val res: WebResource) : CefResourceRequestHandlerAdapter() {
	override fun getResourceHandler(browser: CefBrowser?, frame: CefFrame?, request: CefRequest): CefResourceHandler =
		object : CefResourceHandlerAdapter() {
			private var offset = 0

			override fun open(request: CefRequest, handleRequest: BoolRef, callback: CefCallback): Boolean {
				handleRequest.set(true)
				return true
			}

			override fun getResponseHeaders(response: CefResponse, length: IntRef, redirectUrl: StringRef) {
				response.status = res.status
				response.statusText = res.reason
				// CEF takes mimeType verbatim: with nosniff, `text/html;charset=...` is not HTML. JCEF has no setCharset.
				response.mimeType = res.mimeType
				response.setHeaderMap(
					if (res.headers.keys.any { it.equals("Content-Type", true) }) {
						res.headers
					} else {
						res.headers + ("Content-Type" to (res.charset?.let { "${res.mimeType}; charset=$it" } ?: res.mimeType))
					}
				)
				length.set(res.body.size)
			}

			override fun read(out: ByteArray, size: Int, count: IntRef, callback: CefResourceReadCallback): Boolean {
				val n = minOf(size, res.body.size - offset)
				res.body.copyInto(out, 0, offset, offset + n)
				offset += n
				count.set(n)
				return n > 0
			}
		}
}

class DesktopWebEngine(private val cacheDir: File) : WebEngine {
	@Volatile
	override var requestFilter: RequestFilter? = null

	/** The last download given to the system browser and its time, on the CEF UI thread only. */
	private var handedOver = "" to 0L
	private val appLazy =
		lazy {
			val config = JCefAppConfig.getInstance()
			// The Linux app runs on X11 (JAWT native windows), even under XWayland.
			val args =
				config.appArgs +
					listOfNotNull(
						"--ozone-platform=x11".takeIf { System.getProperty("os.name") == "Linux" },
						activeProxyUrl?.let { "--proxy-server=$it" }
					)
			val settings =
				config.cefSettings.apply {
					windowless_rendering_enabled = false
					cache_path = cacheDir.path
					persist_session_cookies = true
				}
			check(CefApp.startup(args)) { "CEF startup failed" }
			CefApp.getInstance(args, settings, null)
		}

	private val app by appLazy

	// shortcut: a headless page relies on the Chromium autoplay policy, as no user activates it; JCEF has no mute.
	override fun createSession(headless: Boolean): WebSession = DesktopWebSession(app.createClient(), headless)

	override fun clearOrigin(origin: String) {
		// Nothing is stored before CEF first starts: don't start it for this.
		if (!appLazy.isInitialized() && !cacheDir.exists()) return
		runCatching {
			val client = app.createClient()
			CefCookieManager.getGlobalManager().deleteCookies(origin, "")
			// The storage is of the profile: cleared by the DevTools of a short-lived hidden browser.
			val cleared = CompletableFuture<Unit>()
			client.addLifeSpanHandler(
				object : CefLifeSpanHandlerAdapter() {
					override fun onAfterCreated(browser: CefBrowser) {
						val params =
							buildJsonObject {
								put("origin", origin)
								put("storageTypes", "all")
							}.toString()
						browser.devToolsClient.executeDevToolsMethod("Storage.clearDataForOrigin", params).whenComplete { _, err ->
							if (err != null) Log.w(err) { "Failed to clear the storage of $origin" }
							cleared.complete(Unit)
						}
					}
				}
			)
			// Without a parent window: onAfterCreated fires with no displayed view.
			val browser = client.createBrowser("about:blank", CefRendering.DEFAULT, false)
			// Released even if the browser or DevTools never answer.
			cleared.orTimeout(10, TimeUnit.SECONDS).whenComplete { _, err ->
				if (err != null) Log.w(err) { "Timed out clearing the storage of $origin" }
				browser.close(true)
				client.dispose()
			}
			browser.createImmediately()
		}.onFailure { Log.w(it) { "Failed to clear $origin" } }
	}

	private class Script(val source: String, var id: CompletableFuture<String>? = null)

	private inner class DesktopWebSession(private val client: CefClient, headless: Boolean) : WebSession() {
		private val browser = client.createBrowser("about:blank", CefRendering.DEFAULT, false)
		private val devTools by lazy { browser.devToolsClient }

		// The top frame gets its rules from registerRules. Other frames ask the bridge, so their scriptlets may run late,
		// or not at all under a strict CSP.
		private val scripts =
			mutableListOf(
				Script(bridgeScript("s => window.$QUERY({ request: s, onSuccess: reply })")),
				Script("if (window !== top) ${adBlockScript("__fermata.call('adblock.rules', location.href)")}")
			)
		private var rules = emptyList<CompletableFuture<String>>()
		private var rulesCount = 0
		private var ready = false
		private var dark = false
		private var pendingUrl: String? = null
		private val router = CefMessageRouter.create(CefMessageRouter.CefMessageRouterConfig(QUERY, "${QUERY}Cancel"))

		init {
			addRuleBindings { requestFilter }
			router.addHandler(
				object : CefMessageRouterHandlerAdapter() {
					override fun onQuery(
						browser: CefBrowser,
						frame: CefFrame,
						queryId: Long,
						request: String,
						persistent: Boolean,
						callback: CefQueryCallback
					): Boolean {
						dispatch(request, originOf(frame.url), frame.isMain, callback::success)
						return true
					}
				},
				true
			)
			client.addMessageRouter(router)
			client.addLifeSpanHandler(
				object : CefLifeSpanHandlerAdapter() {
					// DevTools needs a live browser, which only exists once the view is displayed.
					override fun onAfterCreated(browser: CefBrowser) {
						synchronized(this@DesktopWebSession) {
							// New-document scripts are ignored until the Page domain is enabled.
							val enable = devTools.executeDevToolsMethod("Page.enable")
							val injected = scripts.map { s -> inject(s.source).also { s.id = it } }
							CompletableFuture.allOf(enable, *injected.toTypedArray()).whenComplete { _, err ->
								if (err != null) Log.e(err) { "Failed to inject web scripts" }
								synchronized(this@DesktopWebSession) {
									ready = true
									emulateScheme()
									// Replace, not push: the about:blank placeholder must not stay in the history.
									// Chromium blocks scripts from opening its own pages, such as about:credits.
									pendingUrl?.let {
										if (it.isWebUrl()) {
											browser.executeJavaScript("location.replace(${JsonPrimitive(it)})", "", 0)
										} else {
											browser.loadURL(it)
										}
									}
									pendingUrl = null
								}
							}
						}
					}

					// New windows of the main frame stay in the current tab; subframe (ad) popups are dropped.
					override fun onBeforePopup(browser: CefBrowser, frame: CefFrame, url: String?, name: String?): Boolean {
						if (frame.isMain && url != null && url.isWebUrl()) browser.loadURL(url)
						return true
					}
				}
			)
			client.addDisplayHandler(
				object : CefDisplayHandlerAdapter() {
					override fun onAddressChange(browser: CefBrowser, frame: CefFrame, url: String) {
						if (frame.isMain) update { it.copy(url = url.takeUnless { u -> u == "about:blank" }.orEmpty()) }
					}

					override fun onTitleChange(browser: CefBrowser, title: String) = update { it.copy(title = title) }

					override fun onFullscreenModeChange(browser: CefBrowser, fullscreen: Boolean) =
						update { it.copy(fullscreen = fullscreen) }
				}
			)
			// CEF denies media access without a handler. Page voice input (e.g. YouTube search): only the mic.
			client.addPermissionHandler { _, _, _, requested, callback ->
				callback.Continue(if (headless) 0 else requested and DEVICE_AUDIO_CAPTURE)
				true
			}
			client.addKeyboardHandler(
				object : CefKeyboardHandlerAdapter() {
					// CEF leaves Escape to the embedder, which would otherwise never see it: the key goes to the native view.
					override fun onPreKeyEvent(browser: CefBrowser, event: CefKeyboardHandler.CefKeyEvent, shortcut: BoolRef) =
						leaveFullscreen(event)

					// The bundled JCEF reports only this one. Where both are, a handled onPreKeyEvent suppresses it.
					override fun onKeyEvent(browser: CefBrowser, event: CefKeyboardHandler.CefKeyEvent) = leaveFullscreen(event)

					private fun leaveFullscreen(event: CefKeyboardHandler.CefKeyEvent): Boolean {
						if (!state.value.fullscreen || event.type != CefKeyboardHandler.CefKeyEvent.EventType.KEYEVENT_RAWKEYDOWN ||
							event.windows_key_code != KeyEvent.VK_ESCAPE
						) {
							return false
						}
						exitFullscreen()
						return true
					}
				}
			)
			client.addFocusHandler(
				object : CefFocusHandlerAdapter() {
					override fun onGotFocus(browser: CefBrowser) = focused()

					// A click on the page only reports this one.
					override fun onSetFocus(browser: CefBrowser, source: CefFocusHandler.FocusSource): Boolean {
						focused()
						return false
					}
				}
			)
			client.addLoadHandler(
				object : CefLoadHandlerAdapter() {
					override fun onLoadingStateChange(browser: CefBrowser, loading: Boolean, canBack: Boolean, canForward: Boolean) =
						update { it.copy(loading = loading, canGoBack = canBack, canGoForward = canForward) }

					// Aborted: superseded, filtered or turned into a download.
					override fun onLoadError(
						browser: CefBrowser,
						frame: CefFrame,
						errorCode: CefLoadHandler.ErrorCode,
						errorText: String,
						failedUrl: String
					) {
						if (frame.isMain && errorCode != CefLoadHandler.ErrorCode.ERR_ABORTED) {
							update { it.copy(url = failedUrl, error = errorText) }
						}
					}
				}
			)
			client.addRequestHandler(
				object : CefRequestHandlerAdapter() {
					private val filtering =
						object : CefResourceRequestHandlerAdapter() {
							override fun onBeforeResourceLoad(browser: CefBrowser, frame: CefFrame?, request: CefRequest): Boolean {
								if (request.resourceType == CefRequest.ResourceType.RT_MAIN_FRAME) return false
								return requestFilter?.allow(
									request.url,
									pageUrl,
									adblockType(request.resourceType),
									request.method
								) == false
							}
						}

					// Unlike onBeforeResourceLoad, this also sees navigations answered by a service worker.
					override fun onBeforeBrowse(
						browser: CefBrowser,
						frame: CefFrame,
						request: CefRequest,
						userGesture: Boolean,
						isRedirect: Boolean
					): Boolean {
						if (frame.isMain) {
							if (navigationFilter?.invoke(request.url) == false) return true
							pageUrl = request.url
							// Not in onLoadStart: a failed load's error page may start after onLoadError.
							update { it.copy(error = null) }
							registerRules(request.url)
						}
						return false
					}

					override fun getResourceRequestHandler(
						browser: CefBrowser,
						frame: CefFrame?,
						request: CefRequest,
						isNavigation: Boolean,
						isDownload: Boolean,
						initiator: String?,
						disableDefault: BoolRef
					): CefResourceRequestHandler? =
						localHandler?.invoke(request.url)?.let(::LocalResource) ?: filtering.takeIf { requestFilter != null }
				}
			)
			client.addJSDialogHandler(
				object : CefJSDialogHandlerAdapter() {
					override fun onJSDialog(
						browser: CefBrowser,
						originUrl: String?,
						type: CefJSDialogHandler.JSDialogType,
						message: String?,
						default: String?,
						callback: CefJSDialogCallback,
						suppress: BoolRef
					): Boolean {
						if (headless) {
							suppress.set(true)
							return false
						}
						val kind =
							when (type) {
								CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_ALERT -> WebDialog.Kind.ALERT
								CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_CONFIRM -> WebDialog.Kind.CONFIRM
								CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_PROMPT -> WebDialog.Kind.PROMPT
							}
						show(WebDialog(kind, message.orEmpty(), default.orEmpty(), callback::Continue))
						return true
					}

					// The pending callback is void after a navigation.
					override fun onResetDialogState(browser: CefBrowser) {
						dialog.value?.let { complete(it, false) }
					}
				}
			)
			client.addDownloadHandler(
				object : CefDownloadHandlerAdapter() {
					// The download is not continued here, so CEF drops it.
					override fun onBeforeDownload(
						browser: CefBrowser,
						item: CefDownloadItem,
						name: String,
						callback: CefBeforeDownloadCallback
					): Boolean {
						if (!item.url.isWebUrl()) {
							Log.w { "Ignoring download ${item.url}" }
							return true
						}
						val now = System.nanoTime()
						val (url, time) = handedOver
						// As the default browser, the app gets its own download back and would hand it over forever.
						// shortcut: so it can't download then; continue the download here if that is needed.
						if (item.url == url && now - time < HANDOVER_NS) {
							Log.w { "No other browser to download $url" }
							return true
						}
						handedOver = item.url to now
						runCatching { browse(item.url) }
							.onFailure { Log.e(it) { "Failed to hand over download ${item.url}" } }
						return true
					}
				}
			)
			// A popup opened by a click on the UI has the keyboard focus, one opened by the page does not.
			val ui = browser.uiComponent as Container
			var taken = false
			ui.addHierarchyListener {
				if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() == 0L) return@addHierarchyListener
				// Other X11 connections must see the view already shown or hidden.
				ui.toolkit.sync()
				if (!ui.isShowing) {
					taken = ui.components.any { c -> c is Canvas && takeNativeFocus(c) }
				} else if (taken && SwingUtilities.getWindowAncestor(ui).isFocused) {
					browser.setFocus(true)
				}
			}
			// Without a parent window: onAfterCreated fires with no displayed view.
			if (headless) browser.createImmediately()
		}

		override fun load(url: String) = synchronized(this) {
			if (ready) browser.loadURL(url) else pendingUrl = url
		}

		override fun back() = browser.goBack()

		override fun forward() = browser.goForward()

		override fun reload() = browser.reload()

		override fun exitFullscreen() = browser.executeJavaScript("document.exitFullscreen()", "", 0)

		override fun evaluate(source: String) = browser.executeJavaScript(source, "", 0)

		override fun addScript(source: String): () -> Unit {
			val entry = Script(source)
			synchronized(this) {
				scripts += entry
				if (ready) entry.id = inject(source)
			}
			return {
				val id =
					synchronized(this) {
						scripts -= entry
						entry.id.also { entry.id = null }
					}
				id?.thenAccept { reply -> devTools.executeDevToolsMethod("Page.removeScriptToEvaluateOnNewDocument", reply) }
			}
		}

		// Must not wait for the replies: they stall until the navigation proceeds, which waits for this handler.
		// Sent before the request starts, the script still applies to this navigation. A stale one is inert by its URL check.
		private fun registerRules(url: String) {
			if (!synchronized(this) { ready }) return
			val sources =
				requestFilter
					?.takeUnless { isAddonUrl(url) }
					?.pageRules(url, url)
					?.let { json -> listOfNotNull(adBlockScript(json), scriptlets(json)) }
					.orEmpty()
			synchronized(this) {
				if (!ready) return
				rules.forEach {
					it.thenAccept { reply -> devTools.executeDevToolsMethod("Page.removeScriptToEvaluateOnNewDocument", reply) }
				}
				val top = "if (window === top && location.href.split('#')[0] === ${JsonPrimitive(url.substringBefore('#'))})"
				// Unlike eval, a new-document script is not subject to the page CSP. Separate: a broken scriptlet breaks only itself.
				// The counter keeps sources distinct: CDP may reuse the identifier of an identical script.
				rules = sources.map { inject("/*${rulesCount++}*/ $top { $it }") }
			}
		}

		private fun inject(source: String) = devTools.executeDevToolsMethod(
			"Page.addScriptToEvaluateOnNewDocument",
			buildJsonObject { put("source", source) }.toString()
		)

		private fun emulateScheme() = devTools.executeDevToolsMethod(
			"Emulation.setEmulatedMedia",
			buildJsonObject {
				putJsonArray("features") {
					addJsonObject {
						put("name", "prefers-color-scheme")
						put("value", if (dark) "dark" else "light")
					}
				}
			}.toString()
		)

		@Composable
		override fun Content(modifier: Modifier) {
			// Heavyweight: hidden, not removed, so it neither paints over dialogs nor recreates the browser.
			val blocked = LocalNativeSurfaceGuard.current?.hidden == true
			val current by dialog.collectAsState()
			val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
			LaunchedEffect(dark) {
				synchronized(this@DesktopWebSession) {
					this@DesktopWebSession.dark = dark
					if (ready) emulateScheme()
				}
			}
			val hidden = blocked || current != null
			SwingPanel(factory = { browser.uiComponent }, modifier = modifier.hideNative(hidden))
			WebDialogHost(this)
		}

		override fun close() {
			super.close()
			client.removeMessageRouter(router)
			router.dispose()
			browser.close(true)
			client.dispose()
		}
	}
}
