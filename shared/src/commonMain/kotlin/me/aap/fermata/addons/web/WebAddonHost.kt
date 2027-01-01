package me.aap.fermata.addons.web

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.text.intl.Locale
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.video_error
import io.ktor.http.encodeURLParameter
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.aap.fermata.BuildConfig
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.HomeChannel
import me.aap.fermata.addon.HomeItem
import me.aap.fermata.addons.web.ContextKind.APP
import me.aap.fermata.addons.web.ContextKind.BACKGROUND
import me.aap.fermata.addons.web.ContextKind.SITE
import me.aap.fermata.addons.web.WebAddonLocalServer.Companion.BACKGROUND_PAGE
import me.aap.fermata.addons.web.data.MAX_DESCRIPTION
import me.aap.fermata.addons.web.data.MAX_ID
import me.aap.fermata.addons.web.data.MAX_TITLE
import me.aap.fermata.addons.web.data.WEB_ADDON_API
import me.aap.fermata.addons.web.data.WebAddonMediaProvider
import me.aap.fermata.addons.web.data.WebAddonTool
import me.aap.fermata.addons.web.data.WebMedia
import me.aap.fermata.addons.web.data.WebPlayable
import me.aap.fermata.addons.web.data.WebPlayer
import me.aap.fermata.addons.web.data.isMediaUrl
import me.aap.fermata.addons.web.data.mediaId
import me.aap.fermata.addons.web.data.mediaScheme
import me.aap.fermata.addons.web.data.webMedia
import me.aap.fermata.api.ApiException
import me.aap.fermata.api.ApiException.Code
import me.aap.fermata.api.addonLink
import me.aap.fermata.api.mediaLink
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.secrets.secrets
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.core.util.Log
import me.aap.fermata.download.DownloadSource
import me.aap.fermata.download.ui.DownloadRoute
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.decodeId
import me.aap.fermata.player.Player
import me.aap.fermata.web.WebDialog
import me.aap.fermata.web.WebSession
import me.aap.fermata.web.guardedScript
import org.jetbrains.compose.resources.getString

/**
 * The pages of a started [WebAddon] and their JS API: the screen page ([visibleKind]), created on its first show and kept until
 * the addon stops, the background page, started on demand and stopped when idle, and the headless site pages of single calls.
 * Main thread only, unless documented.
 */
internal class WebAddonHost(val addon: WebAddon, private val ctx: AddonContext) {
	private val m = addon.manifest
	val server = WebAddonLocalServer(m, addon.files)

	/** The kind of the screen page: the app if any, else the site; null without a screen. */
	val visibleKind =
		if (m.app != null) {
			APP
		} else if (m.site != null) {
			SITE
		} else {
			null
		}
	private val entry = m.app?.let { "${server.origin}/${it.entry}" } ?: m.site?.entry
	private val mediaPrefix = "${m.mediaScheme}://"

	/** The site scripts, once read: a failed read is retried. */
	private var siteScripts: String? = null

	/** Serial, so that the secrets are written and read in the order of the calls: the store may block. */
	private val secretIo = Dispatchers.Default.limitedParallelism(1)

	/** The secrets read or written, by key; [secretIo] only. */
	private val secretCache = HashMap<String, String?>()

	/** The values of the manifest settings but the secrets, defaults included. */
	val settings = mutableStateMapOf<String, JsonElement>()
	private val rows =
		MutableStateFlow(
			ctx.prefs.get(HOME) { runCatching { Json.decodeFromString<List<HomeRow>>(it) }.getOrNull() }.orEmpty()
		)

	/** The rows of the last `home.set`, kept in the prefs; the positions and times default to the playback history. */
	val home =
		combine(rows, MediaLib.recent) { l, recent ->
			val played = recent.associateBy { it.id }
			l.map { r ->
				HomeChannel(
					r.id,
					r.title,
					r.items.map {
						val last = played[m.mediaId(it.id)]
						HomeItem(
							it.id,
							it.title,
							it.link!!,
							it.description,
							it.artwork?.takeIf(::isMediaUrl),
							it.durationMs,
							it.positionMs.takeIf { p -> p > 0 } ?: last?.positionMs ?: 0,
							it.live,
							it.kind != "audio",
							last?.time ?: 0
						)
					}
				)
			}
		}

	/** `fermata.notify`, shown by the app overlay. */
	val notice = MutableStateFlow<Notice?>(null)

	/** `ui.back` and `ui.external` of the app, done by the screen. */
	val requests = MutableSharedFlow<ScreenRequest>(extraBufferCapacity = 1)

	@Suppress("DEPRECATION") // non-composable: no LocalLocale here
	private var env = Env(Locale.current.toLanguageTag(), car = false, dark = true)
	private var visible: WebSession? = null
	private var bg: WebSession? = null

	/** The kind and the API script remover of every open page: [env] replaces the scripts. */
	private val scripts = HashMap<WebSession, Pair<ContextKind, () -> Unit>>()

	/** The consecutive timeouts of the [bg] calls: a hung page is restarted. */
	private var bgTimeouts = 0

	/** Handler keys of the background, from its last run: its `player` events start it; those are kept for the next start. */
	private val bgKeys = HashSet<String>()

	/** The handler keys of [bg] once its scripts have run, null before: the calls of other keys fail at once. */
	private var bgHandlers: Set<String>? = null

	/** The background calls in flight; the idle timer runs at 0. */
	private var busy = 0
	private var idle: Job? = null

	/** Loaded instead of the entry when the screen page is created. */
	private var pending: String? = null

	/** The last page of the screen and its media, kept in the prefs to reopen it on the next start. */
	private var last = ctx.prefs.get(PAGE) { runCatching { Json.decodeFromString<SavedPage>(it) }.getOrNull() }

	/** The page reopened with its media position, until the page reports the media or leaves the page. */
	private var resume = last

	private val player =
		WebPlayer { c ->
			val s = visible
			// The page media restored on start plays in its page, which the screen reopens.
			if (s != null) {
				s.emit("player.command", c)
			} else if (c["cmd"] == PLAY) {
				ctx.app.launch(m.id)
			}
		}

	/** All the media of the addon: of `player.play`, of the screen page and of the background. */
	val media = WebAddonMediaProvider(m, ctx.prefs, player, ::callBackground)
	private val hasSource = MutableStateFlow(false)

	/** Bumped by each `download.available` of the page document, so that none is conflated; positive while it has a source. */
	private val registrations = MutableStateFlow(0)

	/** Probes the page download source on its registrations and URL changes. */
	private var probes: Job? = null

	/** Whether the last probe of the page download source for [download] returned a valid source. */
	val downloadable = hasSource.asStateFlow()

	/** Of `storage`, by scope, as kept in the prefs. */
	private val stores = HashMap<String, Map<String, JsonElement>>()
	private val calls = HashMap<Long, Call>()
	private var seq = 0L

	init {
		m.settings.forEach { s ->
			if (s.type != "secret") {
				settings[s.key] =
					ctx.prefs.get(SETTING + s.key) { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: s.default
			}
		}
		ctx.prefs.get(BG_EVENTS) { it.split(',') }?.let(bgKeys::addAll)
		last?.let { p -> p.key?.let { media.page(it, p.title ?: it) } }
		ctx.launch(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
			ctx.playback.failures.collect { failure ->
				val p = failure.media as? WebPlayable ?: return@collect
				if (p.provider !== media) return@collect
				event(
					"error",
					buildJsonObject {
						put("id", p.media.id)
						put("data", p.media.data ?: JsonNull)
					}
				)
				if (failure.opening) notice.value = Notice("${getString(Res.string.video_error)}: ${p.media.title}", true)
			}
		}
		ctx.launch(Dispatchers.Main) {
			var prev: WebPlayable? = null
			var duration = 0L
			var bucket = -1L
			launch {
				ctx.playback.state.collect { s ->
					if (prev != null && s.durationMs > 0L) duration = s.durationMs
					val p = prev
					if (p != null && s.status == Player.State.Status.Playing && s.positionMs / PROGRESS_STEP != bucket) {
						bucket = s.positionMs / PROGRESS_STEP
						event(
							"progress",
							buildJsonObject {
								put("id", p.media.id)
								put("positionMs", s.positionMs)
								put("durationMs", s.durationMs)
								put("data", p.media.data ?: JsonNull)
							}
						)
					}
				}
			}
			// The position is saved before the current media changes.
			ctx.playback.current.collect { c ->
				val next = (c as? WebPlayable)?.takeIf { it.provider === media }
				prev?.takeIf { it.id != c?.id }?.let { p ->
					event(
						"stopped",
						buildJsonObject {
							put("id", p.media.id)
							put("positionMs", MediaLib.position(p))
							put("durationMs", duration)
							put("data", p.media.data ?: JsonNull)
							put("next", next?.media?.id)
						}
					)
				}
				if (c?.id != prev?.id) {
					duration = 0L
					bucket = -1L
				}
				prev = next
			}
		}
	}

	/** A `player` event of the addon media, to the screen page and to the background if it handled it in its last run. */
	private fun event(name: String, data: JsonObject) {
		visible?.emit("player.$name", data)
		if ("player.$name" in bgKeys) {
			ctx.launch(Dispatchers.Main) {
				runCatching {
					callBackground("player", name, JsonArray(listOf(data)))
				}.onFailure { Log.d(it) { "${m.id}: player.$name" } }
			}
		}
	}

	/** The screen page, created on the first call. */
	suspend fun session(): WebSession {
		visible?.let { return it }
		val kind = checkNotNull(visibleKind) { "${m.name} has no screen" }
		if (kind == SITE) loadSiteScripts()
		visible?.let { return it }
		val s = open(kind, pending ?: last?.url?.takeIf(::inVisible) ?: entry!!, false)
		s.onWindowVisible = { if (screenVisible) visible?.emit("visible", JsonPrimitive(it)) }
		visible = s
		pending = null
		// Latest wins: a newer registration or URL cancels the running probe, which can't set the flag after that.
		probes =
			ctx.launch(Dispatchers.Main) {
				launch {
					s.state.map { it.url }.distinctUntilChanged().collect { u ->
						// Empty until the engine starts loading the page.
						if (u.isNotEmpty() && u != resume?.url) resume = null
						if (u != last?.url && inVisible(u)) save(SavedPage(u))
					}
				}
				combine(registrations, s.state.map { it.url }.distinctUntilChanged()) { r, _ -> r }.collectLatest { r ->
					hasSource.value = false // the previous page's source until probed
					hasSource.value = r > 0 &&
						try {
							source(s) != null
						} catch (e: CancellationException) {
							throw e
						} catch (e: Exception) {
							false
						}
				}
			}
		return s
	}

	/**
	 * Calls the background handler `<ns>.<method>` with [args] spread as its JS arguments and returns its untrusted result, after
	 * starting the background if stopped; any thread. The handlers are registered by `fermata.media.provide` (`media`:
	 * `children(parentId | null)`, `item(id)`, `resolve(id)`, `epg(id, timeMs)`, `archive(id, startMs)`), `search.provide`
	 * (`search.query(query)`), `home.onRefresh` (`home.refresh()`), `tools.handle` (`tools.<name>(args)`), `runtime.handle`
	 * (`runtime.<name>(...)`) and `player.on` (`player.progress|stopped|error(event)`). Every handler gets the options
	 * `{ signal, context? }` as its last argument, after all of [args]; `context` is the kind of the calling page of a `runtime` call.
	 * A call waits for a handler registered later, for at most [RPC_TIMEOUT], or until the background scripts have run without it.
	 * Throws [ApiException] on a JS error, no handler, the timeout, or the stop of the addon.
	 */
	suspend fun callBackground(ns: String, method: String, args: JsonArray, from: ContextKind? = null): JsonElement =
		withContext(Dispatchers.Main) {
			check(m.background.isNotEmpty()) { "${m.name} has no background" }
			if (!ctx.isActive) throw stopped()
			busy++
			idle?.cancel()
			try {
				val s =
					bg ?: open(BACKGROUND, "${server.origin}/$BACKGROUND_PAGE", true).also {
						bg = it
						bgHandlers = null
						bgTimeouts = 0
					}
				request(s, "$ns.$method", args, from = from)
			} finally {
				if (--busy == 0) {
					idle =
						ctx.launch(Dispatchers.Main) {
							delay(IDLE_TIMEOUT)
							stopBackground()
						}
				}
			}
		}

	private fun stopBackground() {
		bg?.let(::close)
		bg = null
	}

	/** Loads [url] in the screen page, or on its creation. */
	fun load(url: String) {
		val s = visible
		if (s != null) s.load(url) else pending = url
	}

	/** Loads the entry of the screen page. */
	fun main() {
		entry?.let(::load)
	}

	/** Whether the screen page shows [url]: a page of the bundle for the app, of the origins for the site. */
	fun inVisible(url: String) = if (visibleKind == APP) isLocal(url) else visibleKind == SITE && m.inOrigins(url)

	private fun isLocal(url: String) = url.startsWith("${server.origin}/") && url.none { it <= ' ' || it == '\\' }

	/** Tells the pages of a change of the car or theme, as seen by the screen. */
	@Suppress("DEPRECATION") // non-composable: no LocalLocale here
	fun env(car: Boolean, dark: Boolean) {
		val e = Env(Locale.current.toLanguageTag(), car, dark)
		if (e == env) return
		env = e
		scripts.entries.forEach {
			val (kind, remove) = it.value
			remove()
			it.setValue(kind to addScript(it.key, kind))
			it.key.emit("env", e.json)
		}
	}

	// The phone and the car may show the screen at once.
	private var screens = 0
	private val screenVisible get() = screens > 0

	/** Tells the screen page whether it is shown, as one more or one less screen does. */
	fun visible(shown: Boolean) {
		val was = screenVisible
		screens += if (shown) 1 else -1
		if (screenVisible != was) visible?.emit("visible", JsonPrimitive(shown))
	}

	private fun save(p: SavedPage) {
		last = p
		ctx.prefs.set(PAGE, p) { Json.encodeToString(it) }
	}

	/** Runs the manifest tool [t] with the untrusted [args]. */
	suspend fun call(t: WebAddonTool, args: JsonObject): JsonElement {
		if (!ctx.isActive) throw stopped()
		val url =
			t.url?.let { u ->
				PLACEHOLDER.replace(u) { r ->
					(args[r.groupValues[1]] as? JsonPrimitive)
						?.takeUnless { it is JsonNull }
						?.content
						?.encodeURLParameter()
						.orEmpty()
				}
			}
		val a = JsonArray(listOf(args))
		try {
			if (t.handler == "background") {
				if (url == null) return callBackground("tools", t.name, a)
				loadSiteScripts()
				val s = open(SITE, url, true)
				return try {
					request(s, "tools.${t.name}", a)
				} finally {
					close(s)
				}
			}
			ctx.app.launch(m.id)
			// A loading page gets the call when its handler is registered, not the page being left; a fragment change loads no page.
			val same =
				url == null || visible
					?.state
					?.value
					?.url
					?.substringBefore('#') == url.substringBefore('#')
			url?.let(::load)
			return if (t.handler != null) request(session(), "tools.${t.name}", a, same) else JsonNull
		} catch (e: CancellationException) {
			// The addon scope's cancellation is a failure of the call; the caller's own propagates.
			currentCoroutineContext().ensureActive()
			throw stopped()
		}
	}

	/**
	 * Delivers the call of the handler [key] to [s], now if [emit], and again whenever the page registers the handler; [from] is
	 * the kind of the calling page, if any.
	 */
	private suspend fun request(
		s: WebSession,
		key: String,
		args: JsonArray,
		emit: Boolean = true,
		from: ContextKind? = null
	): JsonElement {
		if (s === bg && bgHandlers?.contains(key) == false) throw noHandler(key)
		val id = ++seq
		val c =
			Call(
				s,
				key,
				buildJsonObject {
					put("id", id)
					put("key", key)
					put("args", args)
					from?.let { put("context", it.name.lowercase()) }
				}
			)
		calls[id] = c
		try {
			if (emit) s.emit(RPC_CALL, c.msg)
			val r = withTimeoutOrNull(RPC_TIMEOUT) { c.result.await() }
			if (s === bg) {
				bgTimeouts = if (r == null) bgTimeouts + 1 else 0
				// The next call starts a new one.
				if (bgTimeouts >= MAX_BG_TIMEOUTS) stopBackground()
			}
			return r ?: throw ApiException(Code.Failed, "No result of $key in $RPC_TIMEOUT")
		} finally {
			// Aborted in the page on the timeout or the caller's cancellation; a closed page has failed its calls.
			calls.remove(id)
			if (!c.result.isCompleted) s.emit("rpc.cancel", JsonPrimitive(id))
		}
	}

	/** Opens the download of the page media, asked from its download source; false if the page has none. */
	suspend fun download(): Boolean {
		val src = source(session()) ?: return false.also { hasSource.value = false }
		ctx.app.push(DownloadRoute(src))
		return true
	}

	private suspend fun source(s: WebSession) = request(s, DOWNLOAD, JsonArray(emptyList()))
		.takeUnless {
			it is JsonNull
		}?.let { sourceOf(webMedia(it)) }

	/** Refreshes the home rows by the background, or by the refresh page loaded headless unless the screen page is open. */
	suspend fun refresh() = withContext(Dispatchers.Main) {
		val url = m.home?.refresh
		if (url == null) {
			// The handler may return the rows instead of setting them.
			(callBackground("home", "refresh", JsonArray(emptyList())) as? JsonArray)?.let(::setRows)
			return@withContext
		}
		loadSiteScripts()
		if (visible != null) return@withContext
		val done = CompletableDeferred<Unit>()
		val s = open(SITE, url, true, done)
		try {
			withTimeoutOrNull(REFRESH_TIMEOUT) { done.await() }
		} finally {
			close(s)
		}
	}

	/** Reads the [siteScripts] for [script] unless read already. */
	private suspend fun loadSiteScripts() {
		if (siteScripts == null) {
			siteScripts = m.site?.scripts.orEmpty().map { addon.files.read(it).decodeToString() }.joinToString("\n;\n")
		}
	}

	/** The prelude of [kind] with the current [env], followed by the site scripts after [loadSiteScripts]. */
	private fun script(kind: ContextKind): String {
		val info =
			buildJsonObject {
				put("id", m.id)
				put("version", m.version)
				put("api", WEB_ADDON_API)
				put("app", BuildConfig.VERSION)
				put("platform", getPlatform().name)
				put("context", kind.name.lowercase())
				env.json.forEach { (k, v) -> put(k, v) }
				put(
					"features",
					JsonArray(
						listOfNotNull(
							"settings",
							"storage",
							"fetch",
							"player",
							"skip",
							"library",
							"download",
							"home",
							"tools",
							"runtime",
							"ui",
							"media".takeIf { kind == BACKGROUND && m.media != null },
							"search".takeIf { kind == BACKGROUND && m.search != null },
							"tts".takeIf { kind != SITE && Services.get(TextToSpeech)?.isAvailable == true },
							"stt".takeIf { kind == APP && MICROPHONE in m.permissions && Services.get(SpeechToText)?.isAvailable == true }
						).map(::JsonPrimitive)
					)
				)
			}
		val prelude = apiPrelude(kind, info)
		return if (kind == SITE) prelude + "\n;\n" + siteScripts.orEmpty() else prelude
	}

	private fun originsOf(kind: ContextKind) = if (kind == SITE) m.originPatterns else listOf(server.origin)

	private fun addScript(s: WebSession, kind: ContextKind) = s.addScript(guardedScript(script(kind), originsOf(kind)))

	/** A page of [kind] at [url] with its API [script]; with [done], completed by `home.set`. */
	private fun open(kind: ContextKind, url: String, headless: Boolean, done: CompletableDeferred<Unit>? = null) =
		ctx.web.createSession(headless).also { s ->
			val origins = originsOf(kind)
			if (kind != SITE) {
				s.localHandler = server::serve
				// The pages of the bundle get the secrets: they never leave it, the other ones open in the browser.
				s.navigationFilter = { u ->
					val ok = isLocal(u) || u == "about:blank"
					if (!ok) {
						if (kind == APP &&
							isMediaUrl(u)
						) {
							requests.tryEmit(ScreenRequest.External(u))
						} else {
							Log.w { "${m.id}: blocked navigation to $u" }
						}
					}
					ok
				}
			}
			s.bindings.origins = origins
			bind(s, kind, headless, done)
			scripts[s] = kind to addScript(s, kind)
			s.load(url)
		}

	/** Fails the calls of [s] and closes it. */
	private fun close(s: WebSession) {
		scripts -= s
		calls.values.filter { it.s === s }.forEach { it.result.completeExceptionally(stopped()) }
		s.close()
	}

	fun setSetting(key: String, value: JsonElement) {
		settings[key] = value
		ctx.prefs.set(
			SETTING + key,
			value.takeUnless { v ->
				m.settings.any { it.key == key && it.default == v }
			}
		) { it.toString() }
		emitSettings(false)
	}

	/** The secret setting [key], null if unset. */
	suspend fun secret(key: String) = withContext(secretIo) {
		// A failed read is retried.
		if (key in
			secretCache
		) {
			secretCache[key]
		} else {
			runCatching { secrets[m.secretId(key)] }.onSuccess { secretCache[key] = it }.getOrNull()
		}
	}

	/** Saves the secret setting [key], removed if [value] is null or empty, and tells the pages that get the secrets. */
	fun setSecret(key: String, value: String?) = ctx
		.launch(secretIo) {
			// Read again if the write fails.
			secretCache -= key
			secrets[m.secretId(key)] = value
			secretCache[key] = value?.ifEmpty { null }
		}.also { emitSettings(true) }

	/** Sends `settings` to the pages, only to those that get the secrets after a change of a [secret]. */
	private fun emitSettings(secret: Boolean) {
		ctx.launch(Dispatchers.Main) {
			if (!secret && visibleKind == SITE) visible?.emit("settings", settingsOf(SITE))
			if (bg == null && (visibleKind != APP || visible == null)) return@launch
			val all = settingsOf(BACKGROUND)
			listOfNotNull(visible?.takeIf { visibleKind == APP }, bg).forEach { it.emit("settings", all) }
		}
	}

	/** The site gets no secret. Main thread. */
	private suspend fun settingsOf(kind: ContextKind): JsonObject {
		val v = settings.toMap()
		if (kind == SITE) return JsonObject(v)
		return JsonObject(v + m.settings.filter { it.type == "secret" }.associate { it.key to JsonPrimitive(secret(it.key)) })
	}

	private fun stored(scope: String) = stores.getOrPut(scope) {
		ctx.prefs.get(scope) { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
			?: emptyMap()
	}

	private fun store(scope: String, next: Map<String, JsonElement>) {
		val text = JsonObject(next).toString()
		require(text.length <= MAX_STORAGE) { "The storage exceeds $MAX_STORAGE chars" }
		stores[scope] = next
		ctx.prefs.set(scope, text.takeIf { next.isNotEmpty() }) { it }
	}

	fun close() {
		if (ctx.playback.current.value
				?.provider === media
		) {
			ctx.playback.stop()
		}
		idle?.cancel()
		listOfNotNull(visible, bg).forEach(::close)
		visible = null
		bg = null
		// A copy: a caller resumed in place removes its call.
		calls.values.toList().forEach { it.result.completeExceptionally(stopped()) }
		probes?.cancel()
		registrations.value = 0
		hasSource.value = false
	}

	private fun stopped() = ApiException(Code.Failed, "${m.name} is stopped")

	private fun noHandler(key: String) = ApiException(Code.Unsupported, "${m.name} has no handler of $key")

	/** Whether a page of [kind] may handle the calls of [key]. */
	private fun ContextKind.handles(key: String, headless: Boolean): Boolean {
		val name = key.substringAfter('.', "")
		return when (key.substringBefore('.')) {
			"tools" -> {
				m.tools.any { t ->
					t.name == name &&
						when (t.handler) {
							"page" -> this != BACKGROUND
							"background" -> if (t.url == null) this == BACKGROUND else this == SITE && headless
							else -> false
						}
				}
			}

			"runtime" -> {
				this != SITE && name.isNotEmpty()
			}

			"download" -> {
				this != BACKGROUND && key == DOWNLOAD
			}

			// Search results resolve and replay by the media handlers.
			"media" -> {
				this == BACKGROUND && (m.media != null || m.search != null) && name in MEDIA_METHODS
			}

			"search" -> {
				this == BACKGROUND && m.search != null && name == "query"
			}

			"home" -> {
				this == BACKGROUND && m.home != null && m.home.refresh == null && name == "refresh"
			}

			"player" -> {
				this == BACKGROUND && (name == "progress" || name == "stopped" || name == "error")
			}

			else -> {
				false
			}
		}
	}

	/** The bindings of [kind], per the capability matrix; a [headless] page has no user to report media or answer. */
	private fun bind(s: WebSession, kind: ContextKind, headless: Boolean, done: CompletableDeferred<Unit>?) =
		s.bindings.run {
			// Of a background.
			val handlers = HashSet<String>()
			add("rpc.ready") { a ->
				val key = a.string(0)
				require(kind.handles(key, headless)) { "Not a handler of the ${kind.name.lowercase()} page: $key" }
				if (kind == BACKGROUND) {
					bgKeys += key
					handlers += key
				}
				calls.values.forEach { c -> if (c.s === s && c.key == key && !c.result.isCompleted) s.emit(RPC_CALL, c.msg) }
				JsonNull
			}
			if (kind == BACKGROUND) {
				// Sent on the load of the page, after all its scripts: a handler registered later is missed.
				add("rpc.loaded") {
					if (s === bg) {
						bgHandlers = handlers
						bgKeys.retainAll(handlers)
						ctx.prefs.set(
							BG_EVENTS,
							bgKeys.filter { it.startsWith("player.") }.sorted().ifEmpty { null }
						) { it.joinToString(",") }
					}
					calls.values.filter { it.s === s && it.key !in handlers }.forEach {
						it.result.completeExceptionally(
							noHandler(it.key)
						)
					}
					JsonNull
				}
			}
			add("rpc.result") { a ->
				val c =
					(a.getOrNull(0) as? JsonPrimitive)?.longOrNull?.let(calls::get)?.takeIf { it.s === s } ?: return@add JsonNull
				val r = a.getOrNull(1) ?: JsonNull
				val err = a.stringOrNull(2)
				when {
					err != null -> {
						c.result.completeExceptionally(ApiException(Code.Failed, err.take(MAX_DESCRIPTION)))
					}

					// Passed to the LLM.
					c.key.startsWith(
						"tools."
					) && r.toString().length > MAX_TOOL_RESULT -> {
						c.result.completeExceptionally(
							ApiException(Code.Failed, "The result exceeds $MAX_TOOL_RESULT chars")
						)
					}

					else -> {
						c.result.complete(r)
					}
				}
				JsonNull
			}
			add("log") { a ->
				val msg = "${m.id}: ${a.string(1)}"
				when (a.string(0)) {
					"e" -> Log.e { msg }
					"w" -> Log.w { msg }
					"i" -> Log.i { msg }
					else -> Log.d { msg }
				}
				JsonNull
			}
			add("notify") { a ->
				// Named: a site script must not pass for the app.
				val n =
					Notice("${m.name}: ${a.string(0).take(MAX_TITLE)}", (a.getOrNull(1) as? JsonPrimitive)?.booleanOrNull == true)
				Log.i { "${m.id}: ${n.text}" }
				notice.value = n
				JsonNull
			}
			add("settings.get") { settingsOf(kind) }
			if (kind != SITE) {
				add("settings.set") { a ->
					val k = a.string(0)
					val v = a.getOrNull(1) ?: JsonNull
					val st = m.settings.firstOrNull { it.key == k } ?: error("Unknown setting: $k")
					val p = v as? JsonPrimitive
					val str = p?.takeIf { it.isString }?.content
					val num = p?.takeUnless { it.isString }
					val valid =
						v is JsonNull ||
							when (st.type) {
								"bool" -> {
									num?.booleanOrNull != null
								}

								"number" -> {
									num?.doubleOrNull?.let { (st.min == null || it >= st.min) && (st.max == null || it <= st.max) } ==
										true
								}

								"choice" -> {
									st.options.any { it.value == str }
								}

								"multi" -> {
									(v as? JsonArray)?.all { e -> st.options.any { (e as? JsonPrimitive)?.content == it.value } } == true
								}

								else -> {
									str != null
								}
							}
					require(valid) { "Invalid value of $k" }
					if (st.type ==
						"secret"
					) {
						setSecret(k, p?.contentOrNull).join()
					} else {
						setSetting(k, v.takeUnless { it is JsonNull } ?: st.default)
					}
					JsonNull
				}
			}
			// The site has its own scope: third-party scripts of the site must not read nor poison the state of the addon.
			val scope = if (kind == SITE) SITE_STORAGE else STORAGE
			val key = { a: JsonArray -> a.string(0).also { require(it.length <= MAX_ID) { "Too long key" } } }
			add("storage.get") { a -> stored(scope)[key(a)] ?: JsonNull }
			add("storage.set") { a ->
				val k = key(a)
				val v = a.getOrNull(1) ?: JsonNull
				store(scope, if (v is JsonNull) stored(scope) - k else stored(scope) + (k to v))
				JsonNull
			}
			add("storage.remove") { a ->
				store(scope, stored(scope) - key(a))
				JsonNull
			}
			add("storage.keys") { JsonArray(stored(scope).keys.map(::JsonPrimitive)) }
			add("fetch") { a -> m.fetch(a.string(0), a.getOrNull(1) as? JsonObject) }
			add("player.play") { a ->
				val items = (a.getOrNull(0) as? JsonArray ?: error("No media")).map(::webMedia)
				// The site may be the website: the background resolves only for the pages of the bundle.
				require(items.all { it.url != null } || (kind != SITE && media.resolves)) { "No media url" }
				ctx.playback.play(
					media.play(items, (a.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: 0),
					(a.getOrNull(2) as? JsonPrimitive)?.longOrNull
				)
				JsonNull
			}
			add("library.position") { a -> JsonPrimitive(MediaLib.position(m.mediaId(a.string(0)))) }
			add("library.recent") {
				JsonArray(
					MediaLib.recent.value.mapNotNull { r ->
						if (!r.id.startsWith(mediaPrefix)) return@mapNotNull null
						buildJsonObject {
							put("id", decodeId(r.id.substring(mediaPrefix.length)))
							put("positionMs", r.positionMs)
							put("durationMs", r.durationMs)
							put("time", r.time)
						}
					}
				)
			}
			add("download.start") { a ->
				ctx.app.push(DownloadRoute(sourceOf(webMedia(a.getOrNull(0) ?: error("No media")))))
				JsonNull
			}
			add("home.set") { a ->
				done?.complete(Unit)
				setRows(a.getOrNull(0) as? JsonArray ?: error("No rows"))
				JsonNull
			}
			add("runtime.call") { a ->
				val name = a.string(0).also { require(it.isNotEmpty()) { "No name" } }
				val args = a.getOrNull(1) as? JsonArray ?: JsonArray(emptyList())
				// The background calls the app; the other pages call the background.
				if (kind != BACKGROUND) return@add callBackground("runtime", name, args, kind)
				request(
					visible?.takeIf {
						visibleKind == APP
					} ?: error("${m.name} app is not open"),
					"runtime.$name",
					args,
					from = kind
				)
			}
			if (kind != SITE) {
				add("ui.open") { a ->
					val t = a.string(0)
					when {
						t.startsWith(mediaPrefix) -> {
							ctx.app.open(MediaLib.get(t) ?: error("Not found: $t"))
						}

						inVisible(t) -> {
							load(t)
							ctx.app.launch(m.id)
						}

						else -> {
							error("Not a page of ${m.name}: $t")
						}
					}
					JsonNull
				}
				add("tts.speak") { a ->
					tts().speak(a.string(0), a.stringOrNull(1))
					JsonNull
				}
				add("tts.languages") { JsonArray(tts().languages().map(::JsonPrimitive)) }
			}
			if (kind != BACKGROUND) {
				add("ui.gesture") {
					s.gesture()
					JsonNull
				}
				add("ui.openSettings") {
					ctx.app.push(WebAddonSettingsRoute(m.id))
					JsonNull
				}
				add("ui.confirm") { a ->
					if (headless) return@add JsonPrimitive(false)
					val r = CompletableDeferred<Boolean>()
					val d = WebDialog(WebDialog.Kind.CONFIRM, a.string(0).take(MAX_DESCRIPTION)) { ok, _ -> r.complete(ok) }
					s.show(d)
					try {
						JsonPrimitive(r.await())
					} finally {
						s.complete(d, false)
					}
				}
			}
			if (kind == APP) {
				val screen = { r: ScreenRequest ->
					check(requests.subscriptionCount.value > 0) { "${m.name} is not shown" }
					requests.tryEmit(r)
					JsonNull
				}
				add("ui.back") { screen(ScreenRequest.Back) }
				add("ui.external") { a ->
					screen(
						ScreenRequest.External(
							a.string(0).also {
								require(isMediaUrl(it)) { "Not an http(s) URL: $it" }
							}
						)
					)
				}
				if (MICROPHONE in m.permissions) {
					add("stt.recognize") { a ->
						val stt = Services.get(SpeechToText)?.takeIf { it.isAvailable } ?: error("No speech recognition")
						var final = emptyList<String>()
						stt
							.recognize(a.stringOrNull(0))
							.onEach { r ->
								when (r) {
									SpeechToText.Result.Ready -> {
										s.emit("stt.ready", JsonNull)
									}

									is SpeechToText.Result.Partial -> {
										s.emit("stt.partial", JsonPrimitive(r.text))
									}

									is SpeechToText.Result.Final -> {
										final = r.texts
										s.emit("stt.final", JsonArray(r.texts.map(::JsonPrimitive)))
									}
								}
							}.collect()
						JsonArray(final.map(::JsonPrimitive))
					}
				}
			}
			if (kind == BACKGROUND || headless) return@run
			// Sent by every document of the page, after its scripts: a reset and a registration in one ordered message.
			add("download.available") { a ->
				val n = abs(registrations.value) + 1
				registrations.value = if ((a.getOrNull(0) as? JsonPrimitive)?.booleanOrNull == true) n else -n
				JsonNull
			}
			add("player.report") { a ->
				val known = player.page.key
				val page = player.report(a.getOrNull(0) as? JsonObject ?: error("No state"))
				val st = player.state.value
				val playing = st.status == Player.State.Status.Playing || st.status == Player.State.Status.Buffering
				visible?.keepAlive = playing
				// New media of the page: make it the current one, so the notification and car controls follow it.
				if (page.key.isNotEmpty() && (
						page.key != known || ctx.playback.current.value
							?.player !== player
						) && playing
				) {
					ctx.playback.play(media.page(page.key, page.title))
				}
				val url = s.state.value.url
				val r = resume
				if (page.key.isEmpty() || !inVisible(url)) return@add JsonNull
				if (r != null) {
					// Waits for the duration of the reopened media: the page can't seek before.
					if (r.key != page.key || st.durationMs > 0L) {
						resume = null
						if (r.key == page.key && abs(r.positionMs - st.positionMs) > RESUME_MIN &&
							r.positionMs < st.durationMs - RESUME_MIN
						) {
							player.seekTo(r.positionMs)
						}
					}
				} else {
					val l = last
					// Throttled: each save restarts the prefs save delay.
					if (l?.key != page.key || l.url != url || st.status != Player.State.Status.Playing ||
						abs(st.positionMs - l.positionMs) >= PROGRESS_STEP
					) {
						SavedPage(url, page.key, st.positionMs, page.title).takeIf { it != l }?.let(::save)
					}
				}
				JsonNull
			}
		}

	/** Only a literal [] clears: a page the script no longer understands must not wipe the saved rows. */
	private fun setRows(l: JsonArray) {
		val r =
			l
				.asSequence()
				.mapNotNull { c ->
					val o = c as? JsonObject ?: return@mapNotNull null
					val items =
						(o["items"] as? JsonArray)
							.orEmpty()
							.asSequence()
							// Played by the link: no stream, credentials nor data kept in the prefs.
							.mapNotNull { v ->
								runCatching { webMedia(v) }.getOrNull()?.let { i ->
									homeLink(i)?.let { i.copy(link = it, url = null, headers = emptyMap(), subtitles = emptyList(), data = null) }
								}
							}.distinctBy(WebMedia::id)
							.take(MAX_ITEMS)
							.toList()
					val id = o.string("id")?.takeIf { it.isNotBlank() && it.length <= MAX_ID } ?: return@mapNotNull null
					val title =
						o
							.string("title")
							?.trim()
							?.take(MAX_TITLE)
							?.ifEmpty { null } ?: return@mapNotNull null
					HomeRow(id, title, items).takeIf { items.isNotEmpty() }
				}.distinctBy(HomeRow::id)
				.take(MAX_ROWS)
				.toList()
		require(r.isNotEmpty() || l.isEmpty()) { "No valid rows" }
		if (r != rows.value) {
			rows.value = r
			ctx.prefs.set(HOME, r.takeIf { it.isNotEmpty() }) { Json.encodeToString(it) }
		}
	}

	/** The app link of the home item [i]: its media id, or its page; the media of [i] if no link, when the addon provides media. */
	private fun homeLink(i: WebMedia): String? {
		val l = i.link ?: return m.media?.let { mediaLink(m.mediaId(i.id)) }
		return when {
			l.startsWith(mediaPrefix) && l.length <= MAX_ID -> mediaLink(l)
			inVisible(l) -> addonLink(m.id, l)
			else -> null
		}
	}

	private fun sourceOf(i: WebMedia) =
		DownloadSource(i.url ?: error("No media url"), i.title, i.subtitleFiles, i.endMs, i.headers)

	private fun tts() = Services.get(TextToSpeech)?.takeIf { it.isAvailable } ?: error("No text to speech")

	private companion object {
		const val SETTING = "setting."
		const val STORAGE = "storage"
		const val SITE_STORAGE = "site-storage"
		const val MAX_STORAGE = 1024 * 1024
		const val PROGRESS_STEP = 15_000L
		const val HOME = "home"
		const val PAGE = "page"
		const val BG_EVENTS = "bg-events"
		const val RESUME_MIN = 5_000L
		const val MAX_ROWS = 5
		const val MAX_ITEMS = 30
		const val MAX_TOOL_RESULT = 64 * 1024
		const val MICROPHONE = "microphone"
		const val RPC_CALL = "rpc.call"
		const val DOWNLOAD = "download.source"
		const val MAX_BG_TIMEOUTS = 2
		val MEDIA_METHODS = setOf("children", "item", "resolve", "epg", "archive")
		val RPC_TIMEOUT = 20.seconds
		val IDLE_TIMEOUT = 60.seconds
		val REFRESH_TIMEOUT = 30.seconds
		val PLACEHOLDER = Regex("\\{([A-Za-z0-9_]+)\\}")
		val PLAY = JsonPrimitive("play")
	}
}

/** A request of the app page done by its screen. */
internal sealed interface ScreenRequest {
	data object Back : ScreenRequest

	class External(val url: String) : ScreenRequest
}

/** A `fermata.notify` message. */
internal class Notice(val text: String, val error: Boolean)

private data class Env(val locale: String, val car: Boolean, val dark: Boolean) {
	val json =
		buildJsonObject {
			put("locale", locale)
			put("car", car)
			put("dark", dark)
		}
}

/** A pending call of the handler [key] in [s]; [msg] is the `rpc.call` event. */
private class Call(val s: WebSession, val key: String, val msg: JsonObject) {
	val result = CompletableDeferred<JsonElement>()
}

/** A validated row of `home.set`, as kept in the prefs; the item links are app links. */
@Serializable
private data class HomeRow(val id: String, val title: String, val items: List<WebMedia>)

/** The last page of the screen; [key], [positionMs] and [title] of its media, if any. */
@Serializable
private data class SavedPage(
	val url: String,
	val key: String? = null,
	val positionMs: Long = 0,
	val title: String? = null
)

private fun JsonArray.string(i: Int) = getOrNull(i)?.jsonPrimitive?.content ?: error("Missing argument $i")

private fun JsonArray.stringOrNull(i: Int) = (getOrNull(i) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.string(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull
