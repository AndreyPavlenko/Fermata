package me.aap.fermata.addons.web

import androidx.compose.runtime.Composable
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.addons.web.data.RepoAddon
import me.aap.fermata.addons.web.data.WebAddonApp
import me.aap.fermata.addons.web.data.WebAddonHomeConfig
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.WebAddonSearchConfig
import me.aap.fermata.addons.web.data.WebAddonSetting
import me.aap.fermata.addons.web.data.WebAddonSite
import me.aap.fermata.addons.web.data.parseManifest
import me.aap.fermata.addons.web.ui.catalogSections
import me.aap.fermata.api.AppActions
import me.aap.fermata.api.AppApi
import me.aap.fermata.core.platform.Platform
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.secrets.SecretStore
import me.aap.fermata.media.Media
import me.aap.fermata.nav.Route
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SubCue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession
import okio.FileSystem
import okio.Path

@OptIn(ExperimentalCoroutinesApi::class)
class WebAddonInstallerTest {
	private val fs = FileSystem.SYSTEM
	private val cfg get() = getPlatform().configDirPath

	private object Engine : WebEngine {
		override var requestFilter: RequestFilter? = null

		override fun createSession(headless: Boolean): WebSession = error("unused")

		val cleared = mutableListOf<String>()

		override fun clearOrigin(origin: String) {
			cleared += origin
		}
	}

	private object Actions : AppActions {
		override fun open(media: Media) = Unit

		override fun push(route: Route) = Unit

		override fun launch(id: String) = Unit

		override fun playUrl(url: String) = Unit
	}

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
	}

	@AfterTest
	fun tearDown() {
		appPrefs.set<String>("addons.folder", null, Codec.string.encode)
		services.forEach(PlaybackService::release)
		Dispatchers.resetMain()
	}

	private val services = mutableListOf<PlaybackService>()

	private fun manager(): AddonManager {
		val player =
			Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, m, _ ->
				when (m.name) {
					"getState" -> MutableStateFlow(Player.State())
					"getCues" -> emptyFlow<SubCue>()
					else -> null
				}
			} as Player
		return AddonManager(
			emptyList(),
			AppApi(),
			PlaybackService(PlayerFactory { player }).also(services::add),
			Engine
		).also {
			it.app =
				Actions
		}
	}

	private fun addon(dir: Path, name: String) {
		fs.createDirectories(dir)
		fs.write(dir / "addon.json") {
			writeUtf8(
				"""{"id":"${dir.name}","api":1,"name":"$name","site":{"entry":"https://a.example.com","origins":["*.example.com"]}}"""
			)
		}
	}

	@Test
	fun priority() {
		val folder = cfg / "folder"
		listOf("a", "b", "c").forEach { addon(cfg / "addons" / it, "installed") }
		listOf("a", "b").forEach { addon(cfg / "custom-addons" / it, "custom") }
		addon(folder / "a", "folder")
		appPrefs.set("addons.folder", folder.toString(), Codec.string.encode)
		val l = WebAddonInstaller(manager()).load()
		assertEquals(listOf("a" to "folder", "b" to "custom", "c" to "installed"), l.map { it.id to it.name })
		assertEquals(listOf(WebAddonSource.FOLDER, WebAddonSource.CUSTOM, WebAddonSource.INSTALLED), l.map { it.source })
	}

	@Test
	fun saveCustom() = runTest {
		val mgr = manager()
		val i = WebAddonInstaller(mgr)
		val m =
			WebAddonManifest(
				id = "my",
				api = 0,
				name = "My",
				site = WebAddonSite("https://a.example.com", listOf("a.example.com"))
			)
		val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0)
		i.saveCustom(m, "js1", png)
		val a = i.load().single()
		assertEquals(WebAddonSource.CUSTOM, a.source)
		assertEquals(1, a.manifest.api)
		assertEquals("icon.png", a.manifest.icon)
		assertEquals(listOf("script.js"), a.manifest.site?.scripts)
		assertEquals("js1", a.files.read("script.js").decodeToString())
		assertFailsWith<IllegalArgumentException> {
			i.saveCustom(m.copy(site = m.site?.copy(entry = "https://b.example.com")), "js", null)
		}
		assertFailsWith<IllegalArgumentException> { i.saveCustom(m, "js", "GIF89a".encodeToByteArray()) }
		i.saveCustom(m.copy(name = "My2"), "js2", null)
		val b = mgr.all.value.single() as WebAddon
		assertEquals("my" to "My2", b.id to b.name)
		assertNull(b.manifest.icon)
		assertEquals("js2", b.files.read("script.js").decodeToString())
	}

	@Test
	fun installsHttpsOnly() = runTest {
		val i = WebAddonInstaller(manager())
		listOf("http://example.com/a.zip", "file:///a.zip", "ftp://example.com/a.zip").forEach {
			assertFailsWith<IllegalArgumentException> { i.read(it) }
		}
	}

	@Test
	fun installsBundle() = runTest {
		val mgr = manager()
		val i = WebAddonInstaller(mgr)
		val manifest =
			"""{"id":"app","api":1,"name":"App","app":{"entry":"ui/index.html"},"background":["bg.js","lib/util.js"],"media":{}}"""
		val files =
			mapOf(
				"addon.json" to manifest,
				"ui/index.html" to "<html/>",
				"bg.js" to "bg",
				"lib/util.js" to "util",
				"ui/app.css" to ""
			)
		val a = i.install(i.read(zip(files))) as WebAddon
		assertEquals(WebAddonSource.INSTALLED, a.source)
		files.forEach { (p, s) -> assertEquals(s, a.files.read(p).decodeToString(), p) }
		assertFailsWith<IllegalArgumentException> { i.read(zip(files - "lib/util.js")) }
		assertFailsWith<IllegalArgumentException> { i.read(zip(files + ("../x" to ""))) }
		assertFailsWith<IllegalArgumentException> {
			i.read(zip(files + (1..64).associate { "f$it.txt" to "" }))
		}
	}

	private val store = mutableMapOf<String, String>()

	private val m =
		WebAddonManifest(
			id = "my",
			api = 1,
			name = "My",
			site = WebAddonSite("https://a.example.com", listOf("a.example.com")),
			settings = listOf(WebAddonSetting("pass", "secret", "Password"), WebAddonSetting("user", "string", "User"))
		)

	/** The addon data [assertWiped] checks. */
	private fun addData() {
		store[m.secretId("pass")] = "x"
		store["addon.other.pass"] = "y"
		fs.createDirectories(cfg / "addons")
		fs.write(cfg / "addons" / "my.cfg") { writeUtf8("{}") }
		Engine.cleared.clear()
	}

	private fun assertWiped() {
		assertEquals(mapOf("addon.other.pass" to "y"), store)
		assertFalse(fs.exists(cfg / "addons" / "my.cfg"))
		assertEquals(listOf("https://my.addon"), Engine.cleared)
	}

	@Test
	fun uninstallRemovesData() = runTest {
		secretPlatform()
		val i = WebAddonInstaller(manager())
		val a = i.saveCustom(m, "js", null)
		addData()
		i.uninstall(a)
		assertWiped()
	}

	@Test
	fun replaceOfOtherSourceWipes() = runTest {
		secretPlatform()
		val i = WebAddonInstaller(manager())
		val d = cfg / "addons" / "my"
		val json =
			"""{"id":"my","api":1,"name":"Zip","site":{"entry":"https://a.example.com","origins":["*.example.com"]}}"""
		fs.createDirectories(d)
		fs.write(d / "addon.json") {
			writeUtf8(json.replace("}}", """},"settings":[{"key":"pass","type":"secret","title":"P"}]}"""))
		}
		fs.write(d / ".origin.json") { writeUtf8("""{"repo":"o/r","path":"my","sha":"1"}""") }
		i.reload()
		addData()
		val e = i.read(zip(mapOf("addon.json" to json)))
		assertEquals(RepoEntryState.UPDATE, e.state)
		assertTrue(e.needsConsent)
		assertTrue(e.wipe)
		assertEquals("Zip", i.install(e).name)
		assertWiped()
	}

	@Test
	fun zipOverZipKeepsData() = runTest {
		secretPlatform()
		val i = WebAddonInstaller(manager())
		val json =
			"""{"id":"my","api":1,"name":"Zip","site":{"entry":"https://a.example.com","origins":["*.example.com"]}}"""
		i.install(i.read(zip(mapOf("addon.json" to json))))
		i.reload()
		addData()
		val e = i.read(zip(mapOf("addon.json" to json.replace("Zip", "Zip2"))))
		assertEquals(RepoEntryState.UPDATE, e.state)
		assertTrue(e.needsConsent)
		assertFalse(e.wipe)
		assertEquals("Zip2", i.install(e).name)
		assertEquals("x", store[m.secretId("pass")])
		assertTrue(fs.exists(cfg / "addons" / "my.cfg"))
		assertTrue(Engine.cleared.isEmpty())
	}

	@Test
	fun shadowingCustomIsKept() = runTest {
		secretPlatform()
		val i = WebAddonInstaller(manager())
		i.saveCustom(m, "js", null)
		addData()
		val e =
			i.read(
				zip(
					mapOf(
						"addon.json" to
							"""{"id":"my","api":1,"name":"Zip","site":{"entry":"https://a.example.com","origins":["a.example.com"]}}"""
					)
				)
			)
		assertEquals(RepoEntryState.NOT_INSTALLED, e.state)
		assertFalse(e.wipe)
		i.install(e)
		assertTrue(fs.exists(cfg / "custom-addons" / "my" / "addon.json"))
		assertEquals("x", store[m.secretId("pass")])
		assertTrue(Engine.cleared.isEmpty())
	}

	private fun secretPlatform() {
		val dir = cfg
		installPlatform(
			object : Platform {
				override val name = "test"
				override val isAndroid = false

				override fun formatLocalTime(epochMs: Long) = error("unused")

				override val configDirPath = dir
				override val cacheDirPath = dir
				override val fileSystem = fs
				override val roots: List<Path> = emptyList()

				@Composable
				override fun folderPicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

				@Composable
				override fun filePicker(onResult: (Path?) -> Unit): () -> Unit = { onResult(null) }

				override fun exitApp() = Unit

				override fun setFullscreen(fullscreen: Boolean) = Unit

				override fun keepScreenOn(active: Boolean) = Unit

				override val secrets =
					object : SecretStore {
						override fun get(id: String) = store[id]

						override fun set(id: String, value: String?): Boolean {
							if (value.isNullOrEmpty()) store.remove(id) else store[id] = value
							return true
						}
					}
			}
		)
	}

	@Test
	fun catalogSections() {
		fun entry(path: String, old: WebAddonManifest? = null) = RepoEntry(
			WebAddonManifest(path.substringAfter('/'), 1, path, permissions = listOf("microphone")),
			if (old == null) RepoEntryState.NOT_INSTALLED else RepoEntryState.UPDATE,
			old,
			RepoAddon("owner/name", "", path, "", emptyMap()),
			null
		)
		val old = WebAddonManifest("d", 1, "d")
		val l = listOf(entry("Examples/a"), entry("Video/b"), entry("Music/c"), entry("Video/d", old))
		assertEquals(
			listOf("Pending" to listOf(l[3]), "Video" to listOf(l[1]), "Music" to listOf(l[2]), "Examples" to listOf(l[0])),
			catalogSections(l, "Pending").toList()
		)
	}

	@Test
	fun widens() {
		val old =
			parseManifest(
				"""
				{"id":"a","api":1,"name":"A","site":{"entry":"https://example.com/","origins":["example.com"]},"background":"bg.js",
				"hosts":["api.example.com"],"links":["https://example.com/w/*"],"media":{},
				"tools":[{"name":"t","description":"T","handler":"page","confirm":true}]}
				""".trimIndent()
			)
		assertFalse(widensPermissions(old, old))
		assertFalse(widensPermissions(old, old.copy(name = "B", hosts = emptyList(), media = null, tools = emptyList())))
		assertFalse(widensPermissions(old, old.copy(tools = old.tools.map { it.copy(description = "U") })))
		listOf(
			old.copy(site = old.site?.copy(origins = listOf("example.com", "*.example.com"))),
			old.copy(hosts = listOf("http://192.168.1.1")),
			old.copy(permissions = listOf("microphone")),
			old.copy(links = listOf("https://example.com/*")),
			old.copy(tools = old.tools.map { it.copy(confirm = false) }),
			old.copy(tools = old.tools + old.tools[0].copy(name = "u")),
			old.copy(search = WebAddonSearchConfig()),
			old.copy(home = WebAddonHomeConfig())
		).forEach { assertTrue(widensPermissions(old, it), it.toString()) }
		assertTrue(widensPermissions(old.copy(media = null), old))
		assertTrue(widensPermissions(old.copy(background = emptyList()), old))
		assertTrue(
			widensPermissions(old.copy(site = null, app = null), old.copy(site = null, app = WebAddonApp("index.html")))
		)
		assertTrue(
			widensPermissions(
				old.copy(tools = listOf(old.tools[0].copy(handler = null, url = "https://example.com/"))),
				old.copy(tools = listOf(old.tools[0].copy(handler = "page", url = "https://example.com/")))
			)
		)
		assertTrue(
			widensPermissions(
				old.copy(home = WebAddonHomeConfig("https://example.com/a")),
				old.copy(home = WebAddonHomeConfig("https://example.com/b"))
			)
		)
	}

	private fun zip(files: Map<String, String>) = ByteArrayOutputStream()
		.also { b ->
			ZipOutputStream(b).use { z ->
				files.forEach { (p, s) ->
					z.putNextEntry(ZipEntry(p))
					z.write(s.encodeToByteArray())
					z.closeEntry()
				}
			}
		}.toByteArray()

	@Test
	fun sniffsIcons() {
		assertEquals("xml", iconExt(" \n<vector/>".encodeToByteArray()))
		assertEquals("png", iconExt(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0)))
		assertEquals("jpg", iconExt(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
		assertNull(iconExt("GIF89a".encodeToByteArray()))
	}
}
