package me.aap.fermata.addons.web

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.sun.net.httpserver.HttpServer
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.addons.web.data.WebAddonFiles
import me.aap.fermata.addons.web.data.WebMedia
import me.aap.fermata.addons.web.data.WebPlayable
import me.aap.fermata.addons.web.data.isMediaUrl
import me.aap.fermata.addons.web.data.parseManifest
import me.aap.fermata.addons.web.data.webMedia
import me.aap.fermata.api.ApiException
import me.aap.fermata.api.AppActions
import me.aap.fermata.api.AppApi
import me.aap.fermata.api.addonLink
import me.aap.fermata.api.mediaLink
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.Route
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.PlayerError
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.test.FakePlayer
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession
import okio.FileSystem

private class FakeSession(val headless: Boolean) : WebSession() {
	val evals = mutableListOf<String>()
	val scripts = mutableListOf<String>()
	var url = ""
	var closed = false

	/** The data of the emitted [event]s. */
	fun events(event: String) = evals.mapNotNull {
		val prefix = "window.__fermata?._emit(${JsonPrimitive(event)}, "
		val i = it.indexOf(prefix)
		if (i < 0) null else Json.parseToJsonElement(it.substring(i + prefix.length).dropLast(1))
	}

	/** A `__fermata.call` of the page at [origin]: `{id, result}` or `{id, error}`. */
	suspend fun call(name: String, vararg args: JsonElement, origin: String = originOf(url)) = Json
		.parseToJsonElement(
			bindings.dispatch(
				buildJsonObject {
					put("id", 1)
					put("name", name)
					put("args", JsonArray(args.toList()))
				}.toString(),
				origin
			)
		).jsonObject

	override fun load(url: String) {
		this.url = url
		pageUrl = url
	}

	/** The engine starts loading [url]: later than [load], as a web view does. */
	fun started() = update { it.copy(url = url) }

	override fun back() = Unit

	override fun forward() = Unit

	override fun reload() = Unit

	override fun exitFullscreen() = Unit

	override fun addScript(source: String): () -> Unit {
		scripts += source
		return { scripts -= source }
	}

	override fun evaluate(source: String) {
		evals += source
	}

	@Composable
	override fun Content(modifier: Modifier) = Unit

	override fun close() {
		closed = true
		super.close()
	}

	private fun originOf(url: String) = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore('/')
}

@OptIn(ExperimentalCoroutinesApi::class)
class WebAddonHostTest {
	private val sessions = mutableListOf<FakeSession>()
	private val launched = mutableListOf<String>()

	/** The last store of each addon file: a new host of the addon, on a new store of its flushed file, is its restart. */
	private val stores = HashMap<String, FilePrefStore>()
	private val engine =
		object : WebEngine {
			override var requestFilter: RequestFilter? = null

			override fun createSession(headless: Boolean): WebSession = FakeSession(headless).also(sessions::add)

			override fun clearOrigin(origin: String) = Unit
		}
	private val actions =
		object : AppActions {
			override fun open(media: Media) = Unit

			override fun push(route: Route) = Unit

			override fun launch(id: String) {
				launched += id
			}

			override fun playUrl(url: String) = Unit
		}
	private lateinit var playback: PlaybackService
	private lateinit var scope: CoroutineScope

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
		playback = PlaybackService(PlayerFactory { FakePlayer() })
		scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	}

	@AfterTest
	fun tearDown() {
		scope.cancel()
		playback.release()
		Dispatchers.resetMain()
	}

	private fun host(manifest: String, files: Map<String, String> = emptyMap()): WebAddonHost {
		val m = parseManifest(manifest)
		val prefs =
			FilePrefStore(getPlatform().configDirPath / "${m.id}.cfg", FileSystem.SYSTEM).also {
				stores.put(m.id, it)?.flush()
			}
		val ctx =
			Proxy.newProxyInstance(AddonContext::class.java.classLoader, arrayOf(AddonContext::class.java)) { _, method, _ ->
				when (method.name) {
					"getCoroutineContext" -> scope.coroutineContext
					"getPrefs" -> prefs
					"getWeb" -> engine
					"getPlayback" -> playback
					"getApp" -> actions
					else -> error("Unexpected ${method.name}")
				}
			} as AddonContext
		val installer = WebAddonInstaller(AddonManager(emptyList(), AppApi(), playback, engine))
		val addon =
			WebAddon(
				m,
				WebAddonFiles { files[it]?.encodeToByteArray() ?: error("No $it") },
				WebAddonSource.CUSTOM,
				null,
				installer
			)
		return WebAddonHost(addon, ctx)
	}

	private val site =
		"""
		{"id":"tv","api":1,"name":"TV","site":{"entry":"https://a.example.com/","origins":["a.example.com"]},
		"background":"bg.js","media":{},"settings":[{"key":"user","type":"string","title":"U","default":"u"},
		{"key":"pass","type":"secret","title":"P"}],"home":{}}
		""".trimIndent()

	private val app =
		"""
		{"id":"app","api":1,"name":"App","app":{"entry":"index.html"},"background":["bg.js","lib.mjs"],"permissions":["microphone"]}
		""".trimIndent()

	private fun FakeSession.lastCall() = events("rpc.call").last().jsonObject

	private fun stream(id: String) = buildJsonObject {
		put("id", id)
		put("title", id.uppercase())
		put("url", "https://cdn.example.com/$id.m3u8")
	}

	@Test
	fun localServer() {
		val reads = mutableListOf<String>()
		val files = mapOf("index.html" to "<html/>", "app.js" to "js", "img/a.png" to "png")
		val s =
			WebAddonLocalServer(parseManifest(app)) { p ->
				reads += p
				files[p]?.encodeToByteArray() ?: error("No $p")
			}
		val csp =
			"default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; " +
				"img-src 'self' https: http: data: blob:; media-src 'self' https: http: blob:; " +
				"connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'"
		listOf("https://app.addon/index.html", "https://app.addon/", "https://app.addon").forEach { u ->
			val r = assertNotNull(s.serve(u), u)
			assertEquals(200 to "text/html", r.status to r.mimeType, u)
			assertEquals("<html/>", r.body.decodeToString())
			assertEquals(
				mapOf(
					"Content-Security-Policy" to csp,
					"X-Content-Type-Options" to "nosniff",
					"Cache-Control" to "no-store"
				),
				r.headers
			)
		}
		assertEquals(
			"text/javascript" to "js",
			s.serve("https://app.addon/app.js?v=1#x")!!.let {
				it.mimeType to
					it.body.decodeToString()
			}
		)
		assertEquals("image/png", s.serve("https://app.addon/img/a.png")?.mimeType)
		val bg = assertNotNull(s.serve("https://app.addon/__bg.html"))
		assertEquals("text/html", bg.mimeType)
		assertContains(
			bg.body.decodeToString(),
			"<script src=\"/bg.js\"></script><script type=\"module\" src=\"/lib.mjs\"></script>"
		)
		reads.clear()
		listOf(
			"missing.js",
			"../addon.json",
			"%2e%2e/addon.json",
			"img/../app.js",
			"img%2F..%2Fapp.js",
			".hidden"
		).forEach { p ->
			val r = assertNotNull(s.serve("https://app.addon/$p"), p)
			assertEquals(404, r.status, p)
			assertEquals(csp, r.headers["Content-Security-Policy"])
		}
		assertEquals(listOf("missing.js"), reads)
		listOf("https://other.addon/app.js", "https://app.addon.example.com/app.js", "http://app.addon/app.js").forEach {
			assertNull(s.serve(it), it)
		}
	}

	@Test
	fun mediaUrls() {
		listOf("http://192.168.1.10:8096/a.m3u8", "https://cdn.example.com/v.mp4", "http://localhost/x").forEach {
			assertTrue(isMediaUrl(it), it)
		}
		listOf(
			"file:///sdcard/a.mp4",
			"content://media/1",
			"javascript:alert(1)",
			"data:video/mp4;base64,AA",
			"http:///a",
			"https://a b",
			"ftp://a/b"
		).forEach { assertFalse(isMediaUrl(it), it) }
		val media = { url: String ->
			Json.parseToJsonElement("""{"id":"1","title":"T","url":"$url","durationMs":1.5,"subtitle":null}""")
		}
		assertEquals(1L, webMedia(media("http://10.0.0.2/live.ts")).durationMs)
		listOf("file:///a.mp4", "javascript:alert(1)").forEach {
			assertFailsWith<IllegalArgumentException>(it) { webMedia(media(it)) }
		}
		assertFailsWith<IllegalArgumentException> {
			webMedia(Json.parseToJsonElement("""{"id":"1","title":"T","subtitles":[{"url":"file:///a.vtt"}]}"""))
		}
	}

	@Test
	fun skipRangesValidated() {
		val parse = { ranges: String -> webMedia(Json.parseToJsonElement("""{"id":"1","title":"T","skip":[$ranges]}""")) }
		val range = { start: Int, end: Int -> """{"startMs":$start,"endMs":$end}""" }
		val limit = List(1000) { range(it, it + 1) }.joinToString(",")
		assertEquals(1000, parse(limit).skip.size)
		listOf(range(-1, 1), range(1, 1), range(2, 1), "$limit,${range(1000, 1001)}").forEach {
			assertFailsWith<IllegalArgumentException> { parse(it) }
		}
	}

	@Test
	fun resolvedSkips() = runTest {
		val h = host(site)
		val item = h.media.play(listOf(WebMedia("a", "A")), 0)
		val ranges = async(start = CoroutineStart.UNDISPATCHED) { item.skips() }
		val bg = sessions.single()
		bg.call("rpc.ready", JsonPrimitive("media.resolve"))
		val result = Json.parseToJsonElement(
			"""{"url":"https://x/a","skip":[{"startMs":50.8,"endMs":90.2},{"startMs":0,"endMs":20}]}"""
		)
		bg.call("rpc.result", bg.lastCall().getValue("id"), result, JsonNull)
		assertEquals(listOf(0L..20L, 50L..90L), ranges.await())
		assertEquals("https://x/a", item.url())
		val m = webMedia(JsonObject(stream("b") + result.jsonObject))
		listOf(m.copy(live = true), m.copy(archived = true)).forEach {
			assertTrue(h.media.play(listOf(it), 0).skips().isEmpty())
		}
		h.session()
		host(app).session()
		sessions.forEach {
			val features = it.scripts.single().substringAfter("\"features\":[").substringBefore(']')
			assertContains(features, "\"skip\"")
		}
	}

	@Test
	fun downloadAndPlayRejectUnsafeUrls() = runTest {
		val s = host(site).session() as FakeSession
		val media = { url: String ->
			buildJsonObject {
				put("id", "1")
				put("title", "T")
				put("url", url)
			}
		}
		assertContains(s.call("download.start", media("file:///etc/passwd"))["error"].toString(), "Unsupported media url")
		assertContains(
			s.call("player.play", JsonArray(listOf(media("javascript:alert(1)"))))["error"].toString(),
			"Unsupported media url"
		)
		assertEquals(JsonNull, s.call("download.start", media("http://192.168.1.10/a.mp4"))["result"])
	}

	@Test
	fun siteCapabilities() = runTest {
		val h = host(site)
		val s = h.session() as FakeSession
		assertEquals(ContextKind.SITE, h.visibleKind)
		assertFalse(s.headless)
		val settings = s.call("settings.get")["result"]!!.jsonObject
		assertEquals(JsonObject(mapOf("user" to JsonPrimitive("u"))), settings)
		listOf("settings.set", "stt.recognize", "tts.speak", "ui.open", "ui.external", "ui.back").forEach { b ->
			assertEquals(
				"Unknown binding: $b",
				s.call(b, JsonPrimitive("user"), JsonPrimitive("x"))["error"]?.jsonPrimitive?.content
			)
		}
		listOf("media.children", "search.query", "home.refresh", "runtime.x", "player.progress").forEach { k ->
			assertContains(
				s.call("rpc.ready", JsonPrimitive(k))["error"].toString(),
				"Not a handler of the site page",
				message = k
			)
		}
		assertContains(s.call("settings.get", origin = "https://evil.example.com")["error"].toString(), "Forbidden origin")
		assertEquals(JsonNull, s.call("storage.set", JsonPrimitive("k"), JsonPrimitive("site"))["result"])
		assertEquals(JsonPrimitive("site"), s.call("storage.get", JsonPrimitive("k"))["result"])
		// The background does not see the site storage, and the reverse.
		val r = async(start = CoroutineStart.UNDISPATCHED) { h.callBackground("media", "children", JsonArray(emptyList())) }
		val bg = sessions.last()
		assertTrue(bg.headless)
		assertEquals("https://tv.addon/__bg.html", bg.url)
		assertNotNull(bg.localHandler)
		assertEquals(JsonNull, bg.call("rpc.ready", JsonPrimitive("media.children"))["result"])
		val c = bg.lastCall()
		assertEquals("media.children", c["key"]?.jsonPrimitive?.content)
		assertNull(c["context"])
		bg.call("rpc.result", c.getValue("id"), JsonArray(listOf(JsonPrimitive(1))), JsonNull)
		assertEquals(JsonArray(listOf(JsonPrimitive(1))), r.await())
		// After the call: their IO lets the virtual time reach its timeout.
		assertEquals(JsonNull, bg.call("storage.get", JsonPrimitive("k"))["result"])
		assertTrue(bg.call("settings.get")["result"]!!.jsonObject.containsKey("pass"))
		assertContains(
			bg.call("rpc.ready", JsonPrimitive("download.source"))["error"].toString(),
			"Not a handler of the background page"
		)
		assertEquals(
			"Unknown binding: player.report",
			bg.call("player.report", JsonObject(emptyMap()))["error"]?.jsonPrimitive?.content
		)
		assertEquals(
			"Unknown binding: ui.confirm",
			bg.call("ui.confirm", JsonPrimitive("?"))["error"]?.jsonPrimitive?.content
		)
	}

	@Test
	fun appCapabilities() = runTest {
		val h = host(app)
		val s = h.session() as FakeSession
		assertEquals("https://app.addon/index.html", s.url)
		assertNotNull(s.localHandler)
		assertEquals(JsonNull, s.call("rpc.ready", JsonPrimitive("runtime.x"))["result"])
		assertContains(
			s.call("rpc.ready", JsonPrimitive("media.children"))["error"].toString(),
			"Not a handler of the app page"
		)
		// The microphone permission grants the binding; the service is missing here.
		assertEquals("No speech recognition", s.call("stt.recognize")["error"]?.jsonPrimitive?.content)
		assertContains(s.call("ui.external", JsonPrimitive("javascript:alert(1)"))["error"].toString(), "Not an http(s) URL")
	}

	@Test
	fun pagesStayOnTheirOrigin() = runTest {
		val h = host(app)
		val s = h.session() as FakeSession
		val nav = assertNotNull(s.navigationFilter)
		assertTrue(nav("https://app.addon/page.html"))
		// A foreign page of the app opens in the browser, asked by the screen.
		val ext = async(start = CoroutineStart.UNDISPATCHED) { h.requests.first() }
		listOf("https://evil.example.com/", "https://app.addon.evil.com/", "javascript:alert(1)").forEach {
			assertFalse(nav(it), it)
		}
		assertEquals("https://evil.example.com/", assertIs<ScreenRequest.External>(ext.await()).url)
		assertContains(s.scripts.single(), "\"car\":false")
		h.env(car = true, dark = false)
		assertEquals(JsonPrimitive(true), s.events("env").single().jsonObject["car"])
		assertContains(s.scripts.single(), "\"car\":true")
		val r =
			async(
				start = CoroutineStart.UNDISPATCHED
			) { runCatching { h.callBackground("runtime", "x", JsonArray(emptyList())) } }
		assertFalse(assertNotNull(sessions.last().navigationFilter)("https://evil.example.com/"))
		h.close()
		r.await()
		// The site may navigate anywhere, but gets the events only on its origins.
		val siteHost = host(site)
		siteHost.env(car = true, dark = true)
		val site = siteHost.session() as FakeSession
		assertContains(site.scripts.single(), "\"car\":true")
		assertNull(site.navigationFilter)
		site.emit("visible", JsonPrimitive(true))
		site.load("https://evil.example.com/")
		site.emit("visible", JsonPrimitive(false))
		assertEquals(listOf<JsonElement>(JsonPrimitive(true)), site.events("visible"))
	}

	@Test
	fun pageIsVisibleWhileAnyScreenShowsIt() = runTest {
		val h = host(site)
		val s = h.session() as FakeSession
		listOf(true, true, false).forEach(h::visible)
		assertEquals(listOf<JsonElement>(JsonPrimitive(true)), s.events("visible"))
		s.onWindowVisible!!(false)
		h.visible(false)
		s.onWindowVisible!!(true)
		assertEquals(listOf(true, false, false).map(::JsonPrimitive), s.events("visible"))
	}

	@Test
	fun missingHandlerFailsOnLoad() = runTest {
		val h = host(app)
		val pending =
			async(start = CoroutineStart.UNDISPATCHED) {
				runCatching { h.callBackground("runtime", "none", JsonArray(emptyList())) }
			}
		val bg = sessions.single()
		bg.call("rpc.ready", JsonPrimitive("runtime.x"))
		assertEquals(JsonNull, bg.call("rpc.loaded")["result"])
		assertEquals(ApiException.Code.Unsupported, (pending.await().exceptionOrNull() as ApiException).code)
		// After the load, at once and without a call to the page.
		val calls = bg.events("rpc.call").size
		assertEquals(
			ApiException.Code.Unsupported,
			assertFailsWith<ApiException> {
				h.callBackground("runtime", "y", JsonArray(emptyList()))
			}.code
		)
		assertEquals(calls, bg.events("rpc.call").size)
		val ok = async(start = CoroutineStart.UNDISPATCHED) { h.callBackground("runtime", "x", JsonArray(emptyList())) }
		bg.call("rpc.result", bg.lastCall().getValue("id"), JsonPrimitive("ok"), JsonNull)
		assertEquals(JsonPrimitive("ok"), ok.await())
	}

	@Test
	fun runtimeRpc() = runTest {
		val h = host(app)
		val s = h.session() as FakeSession
		val r =
			async(start = CoroutineStart.UNDISPATCHED) {
				s.call("runtime.call", JsonPrimitive("sum"), JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))))
			}
		val bg = sessions.last()
		assertTrue(bg.headless)
		bg.call("rpc.ready", JsonPrimitive("runtime.sum"))
		val c = bg.lastCall()
		assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), c["args"])
		// The handler learns the kind of its caller.
		assertEquals(JsonPrimitive("app"), c["context"])
		bg.call("rpc.result", c.getValue("id"), JsonPrimitive(3), JsonNull)
		assertEquals(JsonPrimitive(3), r.await()["result"])
		// The background calls the app.
		val back = async(start = CoroutineStart.UNDISPATCHED) { bg.call("runtime.call", JsonPrimitive("ping")) }
		s.call("rpc.ready", JsonPrimitive("runtime.ping"))
		val p = s.lastCall()
		assertEquals(JsonPrimitive("background"), p["context"])
		s.call("rpc.result", p.getValue("id"), JsonNull, JsonPrimitive("boom"))
		assertEquals("boom", back.await()["error"]?.jsonPrimitive?.content)
	}

	@Test
	fun backgroundTimeoutAndIdle() = runTest {
		val h = host(app)
		val r =
			async(start = CoroutineStart.UNDISPATCHED) {
				runCatching { h.callBackground("runtime", "none", JsonArray(emptyList())) }
			}
		val bg = sessions.single()
		advanceTimeBy(21_000)
		assertTrue(r.await().exceptionOrNull() is ApiException)
		val id =
			bg
				.events("rpc.call")
				.single()
				.jsonObject
				.getValue("id")
				.jsonPrimitive.long
		assertEquals(listOf<JsonElement>(JsonPrimitive(id)), bg.events("rpc.cancel"))
		assertFalse(bg.closed)
		advanceTimeBy(61_000)
		assertTrue(bg.closed)
		val again = async(start = CoroutineStart.UNDISPATCHED) { h.callBackground("runtime", "x", JsonArray(emptyList())) }
		val bg2 = sessions.last()
		assertTrue(bg !== bg2)
		bg2.call("rpc.ready", JsonPrimitive("runtime.x"))
		bg2.call("rpc.result", bg2.lastCall().getValue("id"), JsonPrimitive("ok"), JsonNull)
		assertEquals(JsonPrimitive("ok"), again.await())
		// Two consecutive timeouts restart a hung background without waiting for idle.
		repeat(2) {
			val t =
				async(start = CoroutineStart.UNDISPATCHED) {
					runCatching { h.callBackground("runtime", "hang", JsonArray(emptyList())) }
				}
			advanceTimeBy(21_000)
			assertTrue(t.await().exceptionOrNull() is ApiException)
		}
		assertTrue(bg2.closed)
	}

	@Test
	fun searchOnlyResolvesMedia() = runTest {
		val h = host("""{"id":"s","api":1,"name":"S","background":"bg.js","search":{}}""")
		val r =
			async(start = CoroutineStart.UNDISPATCHED) {
				h.callBackground("media", "resolve", JsonArray(listOf(JsonPrimitive("1"))))
			}
		val bg = sessions.single()
		assertEquals(JsonNull, bg.call("rpc.ready", JsonPrimitive("media.resolve"))["result"])
		bg.call("rpc.result", bg.lastCall().getValue("id"), JsonPrimitive("https://x/1.mp4"), JsonNull)
		assertEquals(JsonPrimitive("https://x/1.mp4"), r.await())
	}

	@Test
	fun playedQueueResumesAfterRestart() = runTest {
		val s = host(site).session() as FakeSession
		assertEquals(
			JsonNull,
			s.call("player.play", JsonArray(listOf(stream("a"), stream("b"))), JsonPrimitive(0))["result"]
		)
		val a = assertIs<WebPlayable>(playback.current.value)
		assertEquals("addon-tv://a", a.id)
		// The next episode, then a restart.
		val b = assertNotNull(MediaLib.adjacent(a, true))
		playback.play(b)
		MediaLib.setPosition(b, 7_000, 60_000)
		assertEquals(JsonPrimitive(7_000L), s.call("library.position", JsonPrimitive("b"))["result"])
		val r = assertIs<WebPlayable>(host(site).media.get(assertNotNull(MediaLib.last)))
		assertEquals("https://cdn.example.com/b.m3u8", r.url())
		assertEquals("addon-tv://a", MediaLib.adjacent(r, false)?.id)
		// The website can't have the background resolve the media.
		val bare =
			buildJsonObject {
				put("id", "c")
				put("title", "C")
			}
		assertContains(s.call("player.play", JsonArray(listOf(bare)))["error"].toString(), "No media url")
	}

	@Test
	fun pageMediaResumesAfterRestart() = runTest {
		val report = { pos: Int ->
			buildJsonObject {
				put("id", "k")
				put("title", "Talk")
				put("status", "playing")
				put("positionMs", pos)
				put("durationMs", 60_000)
			}
		}
		val s = host(site).session() as FakeSession
		s.started()
		s.call("player.report", report(30_000))
		assertEquals("addon-tv://k", playback.current.value?.id)
		playback.stop()
		val h = host(site)
		val p = assertIs<Playable>(h.media.get("addon-tv://k"))
		assertTrue(p.ownUi)
		assertEquals("Talk", p.name)
		// The page has its own next: no background media is its sibling.
		assertNull(MediaLib.adjacent(p, true))
		assertTrue(sessions.none { it.headless })
		// Without its page, it plays by opening the screen, whose page is sought once it reports the media.
		playback.play(p)
		assertEquals(listOf("tv"), launched)
		val s2 = h.session() as FakeSession
		assertEquals("https://a.example.com/", s2.url)
		s2.started()
		s2.call("player.report", report(0))
		val seek =
			buildJsonObject {
				put("cmd", "seek")
				put("value", 30_000)
			}
		assertContains(s2.events("player.command"), seek)
	}

	@Test
	fun failedPlaybackOnlyReportsLocalIdAndDataToOwner() = runTest {
		val h = host(site)
		val s = h.session() as FakeSession
		val other = host(app)
		val foreign = other.session() as FakeSession
		val signed = "https://cdn.example.com/video?signature=secret"
		val m = WebMedia("a", "Blocked video", data = JsonPrimitive(42))
		playback.play(h.media.play(listOf(m), 0))
		val bg = sessions.single { it.headless }
		bg.call("rpc.ready", JsonPrimitive("media.resolve"))
		assertEquals(JsonNull, bg.call("rpc.ready", JsonPrimitive("player.error"))["result"])
		bg.call("rpc.result", bg.lastCall().getValue("id"), JsonNull, JsonPrimitive("Blocked: $signed"))
		val expected = Json.parseToJsonElement("""{"id":"a","data":42}""")
		assertEquals(expected, s.events("player.error").single())
		assertEquals(JsonPrimitive("player.error"), bg.lastCall()["key"])
		assertEquals(JsonArray(listOf(expected)), bg.lastCall()["args"])
		val notice = assertNotNull(h.notice.value)
		assertTrue(notice.error)
		assertContains(notice.text, m.title)
		assertFalse(signed in notice.text)
		assertTrue(foreign.events("player.error").isEmpty())
		assertNull(other.notice.value)

		playback.play(other.media.play(listOf(m.copy(url = signed, data = null)), 0))
		(playback.player as FakePlayer).fail(PlayerError(PlayerError.Domain.Source, message = signed))
		assertEquals(Json.parseToJsonElement("""{"id":"a","data":null}"""), foreign.events("player.error").single())
		assertNull(other.notice.value)
		assertEquals(1, s.events("player.error").size)
	}

	@Test
	fun backgroundPlayerEventsAfterRestart() = runTest {
		val h = host(app)
		val r =
			async(
				start = CoroutineStart.UNDISPATCHED
			) { runCatching { h.callBackground("runtime", "x", JsonArray(emptyList())) } }
		val bg = sessions.single()
		bg.call("rpc.ready", JsonPrimitive("player.stopped"))
		bg.call("rpc.loaded")
		r.await()
		h.close()
		val s = host(app).session() as FakeSession
		s.call("player.play", JsonArray(listOf(stream("a"))))
		val n = sessions.size
		playback.stop()
		// The restarted addon starts its background for the event.
		assertEquals("https://app.addon/__bg.html", sessions.drop(n).single().url)
	}

	@Test
	fun homeRows() = runTest {
		val h = host(site)
		val s = h.session() as FakeSession
		val rows =
			Json.parseToJsonElement(
				"""
					[{"id":"r","title":"Row","items":[
					{"id":"a","title":"A","link":"https://a.example.com/w/a","positionMs":5,"live":true,"kind":"audio","artwork":"https://i/a.png"},
					{"id":"b","title":"B"},
					{"id":"c","title":"C","link":"addon-tv://c"},
					{"id":"d","title":"D","link":"https://evil.example.com/"},
					{"id":"e","title":"E","link":"javascript:alert(1)"}]}]
				""".trimIndent()
			)
		assertEquals(JsonNull, s.call("home.set", rows)["result"])
		val items =
			h.home
				.first()
				.single()
				.items
		assertEquals(listOf("a", "b", "c"), items.map { it.id })
		val a = items[0]
		assertEquals(addonLink("tv", "https://a.example.com/w/a"), a.link)
		assertEquals(listOf(5L, 1L, 0L), listOf(a.positionMs, if (a.live) 1L else 0L, if (a.video) 1L else 0L))
		assertEquals(mediaLink("addon-tv://b"), items[1].link)
		assertEquals(mediaLink("addon-tv://c"), items[2].link)
		assertContains(s.call("home.set", JsonArray(listOf(JsonObject(emptyMap()))))["error"].toString(), "No valid rows")
	}

	@Test
	fun fetchRedirects() = runTest {
		val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val port = srv.address.port
		val respond: (String, Int, Map<String, String>, ByteArray) -> Unit = { path, status, headers, body ->
			srv.createContext(path) { e ->
				headers.forEach { (k, v) -> e.responseHeaders.add(k, v) }
				e.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
				e.responseBody.use { it.write(body) }
			}
		}
		respond("/ok", 200, mapOf("Content-Type" to "text/plain; charset=utf-8"), "hi".encodeToByteArray())
		respond("/bin", 200, mapOf("Content-Type" to "application/octet-stream"), byteArrayOf(0, 1, 2))
		respond("/hop", 302, mapOf("Location" to "/ok"), ByteArray(0))
		respond("/loop", 302, mapOf("Location" to "/loop"), ByteArray(0))
		respond("/out", 302, mapOf("Location" to "http://localhost:$port/ok"), ByteArray(0))
		respond("/cross", 302, mapOf("Location" to "http://localhost:$port/echo"), ByteArray(0))
		srv.createContext("/echo") { e ->
			val b =
				e.requestHeaders.keys
					.joinToString(",") { it.lowercase() }
					.encodeToByteArray()
			e.responseHeaders.add("Content-Type", "text/plain")
			e.sendResponseHeaders(200, b.size.toLong())
			e.responseBody.use { it.write(b) }
		}
		srv.start()
		try {
			val m = parseManifest("""{"id":"f","api":1,"name":"F","background":"bg.js","hosts":["http://127.0.0.1:$port"]}""")
			val base = "http://127.0.0.1:$port"
			val ok = m.fetch("$base/hop", null)
			assertEquals(
				listOf("200", "hi", "false", "$base/ok"),
				listOf("status", "body", "base64", "url").map {
					ok.getValue(it).jsonPrimitive.content
				}
			)
			val bin = m.fetch("$base/bin", null)
			assertEquals(
				"AAEC" to "true",
				bin.getValue("body").jsonPrimitive.content to bin.getValue("base64").jsonPrimitive.content
			)
			assertContains(
				assertFailsWith<IllegalArgumentException> {
					m.fetch("$base/out", null)
				}.message!!,
				"Host not allowed: http://localhost:$port/ok"
			)
			assertContains(
				assertFailsWith<IllegalArgumentException> {
					m.fetch("$base/loop", null)
				}.message!!,
				"Too many redirects"
			)
			assertFailsWith<IllegalArgumentException> { m.fetch("http://localhost:$port/ok", null) }
			// The credentials stay on their origin.
			val both =
				parseManifest(
					"""{"id":"f","api":1,"name":"F","background":"bg.js","hosts":["http://127.0.0.1:$port","http://localhost:$port"]}"""
				)
			val creds = listOf("Authorization", "Cookie", "Proxy-Authorization", "X-Keep")
			val init = buildJsonObject { put("headers", JsonObject(creds.associateWith { JsonPrimitive("v") })) }
			assertEquals(
				setOf("x-keep"),
				both
					.fetch("$base/cross", init)
					.getValue("body")
					.jsonPrimitive.content
					.split(',')
					.toSet() intersect
					creds.map { it.lowercase() }.toSet()
			)
		} finally {
			srv.stop(0)
		}
	}
}
