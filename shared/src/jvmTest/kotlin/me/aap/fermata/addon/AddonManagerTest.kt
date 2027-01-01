package me.aap.fermata.addon

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_folders
import fermata.shared.generated.resources.service_tts
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import me.aap.fermata.api.AppActions
import me.aap.fermata.api.AppApi
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.ServiceType
import me.aap.fermata.core.service.Services
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaKind
import me.aap.fermata.media.MediaLib
import me.aap.fermata.media.MediaProvider
import me.aap.fermata.media.Playable
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.Player
import me.aap.fermata.player.PlayerFactory
import me.aap.fermata.player.SubCue
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession

@OptIn(ExperimentalCoroutinesApi::class)
class AddonManagerTest {
	private val service = ServiceType<String>("addon-test", Res.string.service_tts)

	private object Provider : MediaProvider {
		override val scheme = "addon-test"
		override val name = scheme

		override suspend fun children() = emptyList<Media>()

		override suspend fun get(id: String) = null

		override suspend fun meta(m: Media) = null
	}

	private object Search : SearchProvider {
		override val id = "test"
		override val title = "Test"

		override fun search(text: String) = emptyFlow<Media>()
	}

	private object Panel : ControlPanel {
		override val slot = PanelSlot.Dock

		override fun accepts(media: Playable, kind: MediaKind) = true

		@Composable
		override fun Content(controls: PlayerControls, media: Playable, dock: DockState?, modifier: Modifier) = Unit
	}

	private inner class TestAddon(override val id: String, override val enabledByDefault: Boolean = true) : Addon {
		override val name = id
		override val icon = IconRef.Res(Res.drawable.ic_folders)
		var flushed = 0
		var cancelled = false

		override fun start(ctx: AddonContext) {
			ctx.launcher(id, name, icon, SettingsRoute)
			ctx.launcher("second", name, icon, SettingsRoute)
			ctx.screens { }
			ctx.mediaProvider(Provider)
			ctx.service(service, ServiceProvider(id, id) { id })
			ctx.settingsPage(SettingsRoute)
			ctx.searchProvider(Search)
			ctx.playerUi(Provider.scheme) { }
			ctx.controlPanel(Panel)
			ctx.controlAction(ControlAction(id, 0) { })
			ctx.onFlush { flushed++ }
			ctx.coroutineContext.job.invokeOnCompletion { cancelled = true }
		}
	}

	private object Engine : WebEngine {
		override var requestFilter: RequestFilter? = null

		override fun createSession(headless: Boolean): WebSession = error("unused")

		override fun clearOrigin(origin: String) = Unit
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
		services.forEach(PlaybackService::release)
		Dispatchers.resetMain()
	}

	private val services = mutableListOf<PlaybackService>()

	private fun manager(vararg addons: Addon): AddonManager {
		val player =
			Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, m, _ ->
				when (m.name) {
					"getState" -> MutableStateFlow(Player.State())
					"getCues" -> emptyFlow<SubCue>()
					else -> null
				}
			} as Player
		return AddonManager(
			addons.toList(),
			AppApi(),
			PlaybackService(
				PlayerFactory {
					player
				}
			).also(services::add),
			Engine
		).also {
			it.app =
				Actions
		}
	}

	@Test
	fun stopUndoesAllContributions() {
		val a = TestAddon("a")
		val m = manager(a, TestAddon("off", enabledByDefault = false))
		m.start()
		assertEquals(listOf("a"), m.active.value.map(Addon::id))
		assertEquals(listOf("a", "a/second"), m.launchers.value.map { it.id })
		assertEquals(1, m.screens.value.size)
		assertEquals(listOf("a"), m.settingsPages.value.map { it.addon })
		assertEquals(listOf(Search), m.searchProviders.value)
		assertEquals(1, m.playerUis.value.size)
		assertEquals(listOf<ControlPanel>(Panel), m.controlPanels.value)
		assertEquals(listOf("a"), m.controlActions.value.map { it.id })
		assertTrue(Provider in MediaLib.list())
		assertEquals("a", Services.get(service))

		m.setEnabled(a, false)
		assertTrue(a.cancelled)
		assertEquals(1, a.flushed)
		assertEquals(emptyList(), m.active.value)
		assertEquals(emptyList(), m.launchers.value)
		assertEquals(emptyList(), m.screens.value)
		assertEquals(emptyList(), m.settingsPages.value)
		assertEquals(emptyList(), m.searchProviders.value)
		assertEquals(emptyList(), m.playerUis.value)
		assertEquals(emptyList(), m.controlPanels.value)
		assertEquals(emptyList(), m.controlActions.value)
		assertFalse(Provider in MediaLib.list())
		assertNull(Services.get(service))
		assertFalse(m.isEnabled(a))

		m.setEnabled(a, true)
		assertEquals(listOf("a", "a/second"), m.launchers.value.map { it.id })
		m.setEnabled(a, false)
	}

	@Test
	fun replacesAndRemovesAddons() {
		// Another id: the prefs are shared by the tests.
		val m = manager(TestAddon("b"))
		m.start()
		val b = TestAddon("b")
		m.add(b)
		assertEquals(listOf(b), m.all.value)
		assertEquals(listOf(b), m.active.value)
		assertEquals(2, m.launchers.value.size)
		m.remove(b)
		assertEquals(emptyList(), m.all.value)
		assertEquals(emptyList(), m.launchers.value)
		assertTrue(m.isEnabled(b))
	}
}
