package me.aap.fermata.web

import android.Manifest.permission.RECORD_AUDIO
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Resources
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE
import android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import me.aap.fermata.AndroidApp
import me.aap.fermata.core.util.Log
import me.aap.fermata.service.CarInput
import me.aap.fermata.services.requestPermissions
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.WebDialogHost
import me.aap.fermata.ui.component.WebElsewhere
import me.aap.fermata.web.adblock.adBlockScript

private val main = Handler(Looper.getMainLooper())
private const val BRIDGE = "fermataBridge"
private const val RULES = "fermataRules"

private fun WebResource.response() =
	WebResourceResponse(mimeType, charset, status, reason, headers, ByteArrayInputStream(body))

/** The swappable context of a WebView: its theme, not the window's light one, gives the pages their `prefers-color-scheme`. */
private class Host(base: Context, dark: Boolean = false) : MutableContextWrapper(base) {
	private var themed: Resources.Theme? = null

	var dark = dark
		set(v) {
			field = v
			themed = null
		}

	override fun setBaseContext(base: Context) {
		super.setBaseContext(base)
		themed = null
	}

	override fun getTheme(): Resources.Theme = themed ?: resources
		.newTheme()
		.apply {
			applyStyle(
				if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar,
				true
			)
		}.also { themed = it }
}

/** A composed [WebSession.Content]. */
private class Holder(val car: Boolean)

private class Script(val source: String, var handler: ScriptHandler? = null)

class AndroidWebEngine(private val context: Context) : WebEngine {
	@Volatile
	override var requestFilter: RequestFilter? = null

	private val blocked get() = WebResourceResponse(null, null, ByteArrayInputStream(ByteArray(0)))

	/** The default user agent without the marks of a mobile device and a WebView. */
	private val desktopUserAgent by lazy {
		WebSettings
			.getDefaultUserAgent(context)
			.replaceFirst(Regex("\\(.*?\\) AppleWebKit"), "(X11; Linux x86_64) AppleWebKit")
			.replace(Regex(" (Version/\\S+|Mobile)(?= )"), "")
	}

	/** The open sessions: a worker of a local origin is served by their [WebSession.localHandler]. */
	private val sessions = CopyOnWriteArraySet<AndroidWebSession>()

	private val serviceWorkers by lazy {
		ServiceWorkerController.getInstance().setServiceWorkerClient(
			object : ServiceWorkerClient() {
				// shortcut: a worker's page is unknown, so its requests count as first-party; $third-party rules miss them.
				override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
					val url = request.url.toString()
					sessions.firstNotNullOfOrNull { it.localHandler?.invoke(url) }?.let { return it.response() }
					return if (requestFilter?.allow(
							url,
							url,
							inferRequestType(url, request.requestHeaders["Accept"]),
							request.method
						) ==
						false
					) {
						blocked
					} else {
						null
					}
				}
			}
		)
	}

	override fun createSession(headless: Boolean): WebSession {
		serviceWorkers
		return AndroidWebSession(headless).also(sessions::add)
	}

	override fun clearOrigin(origin: String) {
		main.post {
			WebStorage.getInstance().deleteOrigin(origin)
			// shortcut: no per-origin delete, so only the cookies visible at `/` are expired, as host-only and as domain cookies;
			// ones of a deeper Path stay. Upgrade if an engine API deletes by origin.
			val cookies = CookieManager.getInstance()
			val host = Uri.parse(origin).host.orEmpty()
			// Without it, `__Secure-`, `__Host-` and `SameSite=None` cookies can't be overwritten.
			val secure = if (origin.startsWith("https://", true)) "; Secure" else ""
			cookies.getCookie(origin)?.split(';')?.forEach { c ->
				val name = c.substringBefore('=').trim()
				listOf("", "; Domain=$host").forEach { cookies.setCookie(origin, "$name=; Max-Age=0; Path=/$it$secure") }
			}
			cookies.flush()
		}
	}

	private inner class AndroidWebSession(private val headless: Boolean) : WebSession() {
		// WebView takes its display metrics from the context it's created with: the Application means the phone's.
		private var host =
			Host(
				if (headless) {
					context.applicationContext
				} else {
					AndroidApp.car
						?: AndroidApp.activity
						?: context
				}
			)
		private val car get() = host.baseContext as? CarInput

		// Replayed into a recreated WebView.
		private val scripts = mutableListOf<Script>()
		private var displayId = 0
		private var parked = false
		private var parking = false
		private var windowVis = View.VISIBLE
		private val release =
			Runnable {
				if (!keepAlive) view.syncVisibility()
			}

		// Before the view, which is created with it.
		override var desktopMode = false
			set(value) {
				if (field == value) return
				field = value
				view.settings.applyUserAgent()
			}
		private var view: SessionView = create()

		// Bumped when the renderer is gone: Content rebuilds its AndroidView around the new view.
		private var renders by mutableIntStateOf(0)

		// Lost its renderer while not shown: reloaded when shown again.
		private var stale = false
		private var nextReload = 0L

		// The URL of the main-frame error: its page stays in the history.
		private var failed = ""
		private val hostWindow get() = (host.baseContext as? Activity)?.window
		private var customView by mutableStateOf<View?>(null)
		private var customViewCallback: WebChromeClient.CustomViewCallback? = null

		// The phone and the car compose the same screen, but the view has one parent: the last holder shows it.
		private val holders = mutableStateListOf<Holder>()

		override var keepAlive: Boolean
			get() = super.keepAlive
			set(value) {
				if (super.keepAlive == value) return
				super.keepAlive = value
				main.removeCallbacks(release)
				if (value) view.syncVisibility() else main.postDelayed(release, 500)
			}

		init {
			addScript(bridgeScript("($BRIDGE.onmessage = e => reply(e.data), s => $BRIDGE.postMessage(s))"))
			addRuleBindings { requestFilter }
			addScript(adBlockScript("(r => (delete window.$RULES, JSON.parse(r.get(location.href) ?? 'null')))(window.$RULES)"))
		}

		private inner class SessionView : WebView(host) {
			private val checkInput = Runnable { if (onCheckIsTextEditor()) car?.startInput(this) }

			// shortcut: the page gives no signal without a script, so only a tap can open the car keyboard, and the fixed delay may miss a slow page.
			override fun onTouchEvent(e: MotionEvent): Boolean {
				if (e.actionMasked == MotionEvent.ACTION_UP && car != null) {
					removeCallbacks(checkInput)
					postDelayed(checkInput, 500)
				}
				return super.onTouchEvent(e)
			}

			// The car keyboard takes the window focus, but the page must keep accepting its input.
			override fun onWindowFocusChanged(focus: Boolean) {
				if (focus || car?.isInputActive != true) super.onWindowFocusChanged(focus)
			}

			// Android WebView suspends media when the window is hidden; keep it visible while playing.
			override fun onWindowVisibilityChanged(visibility: Int) {
				if (!parking) {
					windowVis = visibility
					onWindowVisible?.invoke(visibility == VISIBLE)
				}
				super.onWindowVisibilityChanged(pageVisibility(visibility))
			}

			// A parked page is hidden while paused, but stays in the window: it would not play in the background otherwise.
			private fun pageVisibility(window: Int) = when {
				keepAlive -> VISIBLE
				parked -> GONE
				else -> window
			}

			fun syncVisibility() {
				super.onWindowVisibilityChanged(pageVisibility(windowVis))
				customView?.dispatchWindowVisibilityChanged(windowVis)
			}

			// A stale fullscreen view would cover the page in the next window.
			override fun onDetachedFromWindow() {
				exitFullscreen()
				super.onDetachedFromWindow()
				if (parking) return
				// The window is gone. Posted: its root is iterating over the children. May be parked in another one by then.
				if (parked) main.post { if (!view.isAttachedToWindow) unpark() }
				// A session outlives its window: don't retain a destroyed activity or car context.
				host.baseContext = host.applicationContext
			}
		}

		/**
		 * Keeps the released view in the window of [owner]: Chromium hides the page of a detached one and pauses its video,
		 * and a page that resumes it gets a new decoder each time, until the system runs out of them.
		 */
		private fun park(owner: View) {
			if (parked || !owner.isAttachedToWindow) return
			val root = owner.rootView.let { it.findViewById<ViewGroup>(android.R.id.content) ?: it as? ViewGroup } ?: return
			parking = true
			try {
				// In its size: YouTube pauses the video of a page that shrinks. Above the window: no drawing, no touches.
				view.translationY = -root.height.toFloat()
				view.isFocusable = false
				view.isFocusableInTouchMode = false
				root.addView(view, 0, ViewGroup.LayoutParams(view.width, view.height))
				parked = true
			} finally {
				parking = false
			}
		}

		private fun unpark() {
			if (!parked) return
			parked = false
			(view.parent as? ViewGroup)?.removeView(view)
			view.translationY = 0f
			view.isFocusable = true
			view.isFocusableInTouchMode = true
			view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
		}

		private fun WebSettings.applyUserAgent() {
			userAgentString = if (desktopMode) desktopUserAgent else null
		}

		// A desktop page is wider than the screen: fit it and let the user zoom in. Changes the current page at once, unlike
		// the user agent, so only applied with a new one.
		private fun WebSettings.applyViewport() {
			useWideViewPort = desktopMode
			loadWithOverviewMode = desktopMode
			builtInZoomControls = desktopMode
			displayZoomControls = false
		}

		private fun create(): SessionView = SessionView().apply {
			displayId = ContextCompat.getDisplayOrDefault(host).displayId
			settings.javaScriptEnabled = true
			settings.domStorageEnabled = true
			// A detached WebView loads and runs scripts; with no user to make a gesture, a headless one plays nothing.
			settings.mediaPlaybackRequiresUserGesture = headless
			settings.applyUserAgent()
			settings.applyViewport()
			webViewClient =
				object : WebViewClient() {
					override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
						view.settings.applyViewport()
						sync(url, true)
						if (!isAddonUrl(url)) injectScriptlets(url, requestFilter)
					}

					override fun onPageFinished(view: WebView, url: String) = sync(url, false)

					// Clears the error where shouldInterceptRequest is not called: data:, about:, the back-forward cache.
					override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
						if (url != failed) update { it.copy(error = null) }
						sync(url, state.value.loading)
					}

					// Not asked for a POST, which the local pages' CSP form-action keeps on their origin.
					override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
						request.isForMainFrame && navigationFilter?.invoke(request.url.toString()) == false

					// Not of a superseded load. Unknown: cancelled; unsupported scheme: an app link, e.g. intent: or market:.
					override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
						val url = request.url.toString()
						if (request.isForMainFrame && url == pageUrl && error.errorCode != ERROR_UNKNOWN &&
							error.errorCode != ERROR_UNSUPPORTED_SCHEME
						) {
							failed = url
							update { it.copy(error = error.description.toString()) }
						}
					}

					// The default kills the app too. All views share the renderer: reloading them all at once may get it killed
					// again, so only an attached or headless one is reloaded, at most every 10 s; others are, once shown. A crash
					// would recur: attached, it waits for a retry; headless, nobody could retry it.
					override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
						val attached = view.isAttachedToWindow && !parked
						parking = true
						try {
							(view.parent as? ViewGroup)?.removeView(view)
						} finally {
							parking = false
						}
						view.destroy()
						if (parked) host.baseContext = host.applicationContext
						parked = false
						this@AndroidWebSession.view = create()
						renders++
						stale = !attached && !headless
						val now = SystemClock.uptimeMillis()
						val retry = !stale && (headless || !detail.didCrash()) && now >= nextReload
						// The new view has no history and shows no page yet; a blank error asks for a retry.
						update { WebState(it.url, it.title, error = "".takeUnless { retry || stale }) }
						if (retry) {
							nextReload = now + 10_000
							this@AndroidWebSession.reload()
						}
						return true
					}

					override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
						val url = request.url.toString()
						if (request.isForMainFrame) {
							pageUrl = url
							// Not in onPageStarted: a failed load's error page starts after onReceivedError.
							update { it.copy(error = null) }
						}
						localHandler?.invoke(url)?.let { return it.response() }
						if (request.isForMainFrame) return null
						return if (requestFilter?.allow(
								url,
								pageUrl,
								inferRequestType(url, request.requestHeaders["Accept"]),
								request.method
							) ==
							false
						) {
							blocked
						} else {
							null
						}
					}
				}
			webChromeClient =
				object : WebChromeClient() {
					override fun onReceivedTitle(view: WebView, title: String) = update { it.copy(title = title) }

					override fun onShowCustomView(video: View, callback: CustomViewCallback) {
						if (!view.isAttachedToWindow || parked || customView != null) {
							callback.onCustomViewHidden()
							return
						}
						video.keepScreenOn = true
						// In fullscreen Chromium follows the window of the video, not of the WebView.
						customView =
							object : FrameLayout(host) {
								override fun dispatchWindowVisibilityChanged(visibility: Int) =
									super.dispatchWindowVisibilityChanged(if (keepAlive) VISIBLE else visibility)
							}.apply { addView(video) }
						customViewCallback = callback
						hostWindow?.let {
							WindowCompat.getInsetsController(it, video).run {
								systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
								hide(WindowInsetsCompat.Type.systemBars())
							}
						}
						update { it.copy(fullscreen = true) }
					}

					// Chromium has just switched back to the WebView and read the real visibility of its window.
					override fun onHideCustomView() {
						dismissCustomView()
						this@apply.syncVisibility()
					}

					// DRM (e.g. Widevine), granted without asking as in Chrome, and page voice input (e.g. YouTube search): the mic,
					// behind the app's RECORD_AUDIO grant.
					override fun onPermissionRequest(request: PermissionRequest) {
						if (headless) return request.deny()
						if (RESOURCE_PROTECTED_MEDIA_ID in request.resources) {
							return request.grant(arrayOf(RESOURCE_PROTECTED_MEDIA_ID))
						}
						if (RESOURCE_AUDIO_CAPTURE !in request.resources) return request.deny()
						MainScope().launch {
							val granted = runCatching { context.requestPermissions(RECORD_AUDIO) }.getOrDefault(false)
							try {
								if (granted) request.grant(arrayOf(RESOURCE_AUDIO_CAPTURE)) else request.deny()
							} catch (e: Exception) {
								Log.w(e) { "Failed to answer permission request" }
							}
						}
					}

					// The default ones are system dialogs, which crash in the car.
					override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult) =
						js(WebDialog.Kind.ALERT, message, "", result)

					override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) =
						js(WebDialog.Kind.CONFIRM, message, "", result)

					override fun onJsPrompt(
						view: WebView,
						url: String,
						message: String,
						defaultValue: String?,
						result: JsPromptResult
					) = js(WebDialog.Kind.PROMPT, message, defaultValue.orEmpty(), result)

					// Rejected at once (headless, no Content, another dialog pending), nobody can answer: leave rather than trap.
					override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean {
						var shown = false
						show(
							WebDialog(WebDialog.Kind.CONFIRM, message) { ok, _ ->
								if (ok ||
									!shown
								) {
									result.confirm()
								} else {
									result.cancel()
								}
							}
						)
						shown = true
						return true
					}

					private fun js(kind: WebDialog.Kind, message: String, default: String, result: JsResult): Boolean {
						if (headless) {
							result.cancel()
						} else {
							show(
								WebDialog(kind, message, default) { ok, input ->
									when {
										!ok -> result.cancel()
										result is JsPromptResult -> result.confirm(input)
										else -> result.confirm()
									}
								}
							)
						}
						return true
					}
				}
			setDownloadListener { url, userAgent, disposition, mime, _ -> download(url, userAgent, disposition, mime) }
			if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
				WebViewCompat.addWebMessageListener(this, BRIDGE, setOf("*")) { _, message, origin, main, replies ->
					message.data?.let { dispatch(it, origin.toString().trimEnd('/'), main, replies::postMessage) }
				}
			} else {
				Log.w { "WebView has no message listener: script bindings are unavailable" }
			}
			// Synchronous, unlike the bridge, so that rules apply before page scripts. Page reachable: read-only.
			addJavascriptInterface(
				object {
					@JavascriptInterface
					fun get(url: String): String? = if (isAddonUrl(url)) null else requestFilter?.pageRules(url, pageUrl)
				},
				RULES
			)
			scripts.forEach { it.handler = WebViewCompat.addDocumentStartJavaScript(this, it.source, setOf("*")) }
		}

		private fun dismissCustomView() {
			if (customView == null) return
			customView = null
			customViewCallback = null
			hostWindow?.let { WindowCompat.getInsetsController(it, it.decorView).show(WindowInsetsCompat.Type.systemBars()) }
			update { it.copy(fullscreen = false) }
		}

		private fun sync(url: String, loading: Boolean) = update {
			pageUrl = url
			it.copy(url = url, loading = loading, canGoBack = view.canGoBack(), canGoForward = view.canGoForward())
		}

		private fun download(url: String, userAgent: String, disposition: String?, mime: String?) {
			runCatching {
				val request =
					DownloadManager
						.Request(Uri.parse(url))
						.setMimeType(mime)
						.addRequestHeader("User-Agent", userAgent)
						.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
				CookieManager.getInstance().getCookie(url)?.let { request.addRequestHeader("Cookie", it) }
				// Android 9 would need the storage permission for a public directory.
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
					request.setDestinationInExternalPublicDir(
						Environment.DIRECTORY_DOWNLOADS,
						URLUtil.guessFileName(url, disposition, mime)
					)
				}
				context.getSystemService(DownloadManager::class.java).enqueue(request)
			}.onFailure { Log.e(it) { "Failed to start download $url" } }
		}

		override fun load(url: String) {
			view.settings.applyViewport()
			view.loadUrl(url)
		}

		override fun back() = view.goBack()

		override fun forward() = view.goForward()

		// A view recreated after its renderer died has no page to reload.
		override fun reload() {
			if (view.url != null) {
				view.settings.applyViewport()
				view.reload()
			} else {
				pageUrl.takeIf { it.isNotEmpty() }?.let(::load)
			}
		}

		override fun exitFullscreen() {
			customViewCallback?.onCustomViewHidden()
			dismissCustomView()
		}

		// Emitted from any thread; posted, not run in place, to keep the order. A detached view has no handler.
		override fun gesture() {
			main.post {
				if (!view.isAttachedToWindow || parked) return@post
				val t = SystemClock.uptimeMillis()
				val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 2f, 2f, 0)
				val up = MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_UP, 2f, 2f, 0)
				try {
					view.dispatchTouchEvent(down)
					view.dispatchTouchEvent(up)
				} finally {
					down.recycle()
					up.recycle()
				}
			}
		}

		override fun evaluate(source: String) {
			main.post { view.evaluateJavascript(source, null) }
		}

		override fun addScript(source: String): () -> Unit {
			if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
				Log.w { "WebView has no document start scripts: script not injected" }
				return {}
			}
			val entry = Script(source, WebViewCompat.addDocumentStartJavaScript(view, source, setOf("*")))
			scripts += entry
			return {
				scripts -= entry
				entry.handler?.remove()
				entry.handler = null
			}
		}

		@Composable
		override fun Content(modifier: Modifier) = Box(modifier) {
			val car = LocalCarKeyboard.current != null
			val holder = remember { Holder(car) }
			DisposableEffect(holder) {
				// The phone, e.g. unlocked or recreated, must not take the view from the car.
				holders.add(holders.indexOfFirst { it.car && !car }.takeIf { it >= 0 } ?: holders.size, holder)
				onDispose { holders -= holder }
			}
			if (holders.lastOrNull() !== holder) {
				if (holder in holders) {
					WebElsewhere({
						holders -= holder
						holders += holder
					}, Modifier.fillMaxSize())
				}
				return@Box
			}
			val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
			val owner = LocalView.current
			key(renders) {
				AndroidView(
					factory = {
						main.removeCallbacks(release)
						val sameDisplay = ContextCompat.getDisplayOrDefault(it).displayId == displayId
						parking = sameDisplay
						try {
							unpark()
							// Detaching resets the context.
							(view.parent as? ViewGroup)?.removeView(view)
						} finally {
							parking = false
						}
						// The display is fixed on creation, and Chromium caches it per Context: a new display needs a new WebView and wrapper.
						if (!sameDisplay) {
							val saved = Bundle()
							val hasHistory = view.saveState(saved) != null
							val url = pageUrl.ifEmpty { view.url }
							view.destroy()
							host = Host(it, host.dark)
							view = create()
							if (!hasHistory || view.restoreState(saved) == null) url?.let(view::loadUrl)
						} else {
							host.baseContext = it
							if (stale) reload()
						}
						stale = false
						view
					},
					modifier = Modifier.fillMaxSize(),
					// A newer holder may have taken the view already: it is its parent then. A replaced view is destroyed.
					onRelease = { if (keepAlive && it === view && it.parent == null) park(owner) },
					update = { v ->
						if (host.dark != dark) {
							host.dark = dark
							// shortcut: Chromium reads the theme only when it recomputes the preferences, which a settings change does.
							if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
								val allowed = WebSettingsCompat.isAlgorithmicDarkeningAllowed(v.settings)
								WebSettingsCompat.setAlgorithmicDarkeningAllowed(v.settings, !allowed)
								WebSettingsCompat.setAlgorithmicDarkeningAllowed(v.settings, allowed)
							}
						}
					}
				)
			}
			// Inside the composition, not on the window root: the app's overlays stay above it and get the touches.
			customView?.let { video ->
				key(video) {
					AndroidView(
						factory = {
							(video.parent as? ViewGroup)?.removeView(video)
							video
						},
						modifier = Modifier.fillMaxSize()
					)
				}
			}
			WebDialogHost(this@AndroidWebSession)
		}

		override fun close() {
			keepAlive = false
			main.removeCallbacks(release)
			sessions.remove(this)
			super.close()
			dismissCustomView()
			unpark()
			(view.parent as? ViewGroup)?.removeView(view)
			view.destroy()
		}
	}
}
