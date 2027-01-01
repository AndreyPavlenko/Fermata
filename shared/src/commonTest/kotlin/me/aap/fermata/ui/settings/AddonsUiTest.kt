package me.aap.fermata.ui.settings

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.navigation3.runtime.EntryProviderScope
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.ic_search
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.AddonInstaller
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.api.AppApi
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.test.installTestPlatform
import me.aap.fermata.test.testPlaybackService
import me.aap.fermata.ui.component.FolderPickerRoute
import me.aap.fermata.web.RequestFilter
import me.aap.fermata.web.WebEngine
import okio.Path.Companion.toPath

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class AddonsUiTest {
	private val reload = CompletableDeferred<Unit>()
	private val setFolder = CompletableDeferred<Unit>()
	private lateinit var service: PlaybackService
	private var reloads = 0
	private var uninstallable = false
	private val uninstalled = mutableListOf<Addon>()

	private val installer =
		object : AddonInstaller {
			override fun PolymorphicModuleBuilder<Route>.routes() = Unit

			override fun kind(a: Addon) = null

			override fun canUninstall(a: Addon) = uninstallable

			override suspend fun read(zip: ByteArray) = error("unused")

			override suspend fun read(url: String) = error("unused")

			override suspend fun uninstall(a: Addon) {
				uninstalled += a
			}

			override fun EntryProviderScope<Route>.screens(nav: Navigator) = Unit

			override val createRoute = FolderPickerRoute()
			override val catalogRoute = FolderPickerRoute()
			override val reposRoute = FolderPickerRoute()

			override fun editRoute(a: Addon) = null

			override val folderPickerRoute = FolderPickerRoute()
			override val folder = MutableStateFlow("/addons".toPath())

			override suspend fun setFolder(dir: okio.Path?) = setFolder.await()

			override suspend fun reload() {
				reloads++
				reload.await()
			}
		}

	private val busy = hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		Dispatchers.setMain(UnconfinedTestDispatcher())
		service = testPlaybackService()
	}

	@AfterTest
	fun tearDown() {
		service.release()
		Dispatchers.resetMain()
	}

	private fun addons(all: List<Addon> = emptyList()) = AddonManager(
		all,
		AppApi(),
		service,
		object : WebEngine {
			override var requestFilter: RequestFilter? = null

			override fun createSession(headless: Boolean) = error("unused")

			override fun clearOrigin(origin: String) = Unit
		}
	).also { it.installer = installer }

	private val page = FolderPickerRoute()
	private val addon =
		object : Addon {
			override val id = "test"
			override val name = "Test addon"
			override val icon = IconRef.Res(Res.drawable.ic_search)

			override fun start(ctx: AddonContext) = ctx.settingsPage(page)
		}

	@Test
	fun addonRowOpensSettingsPage() = runComposeUiTest {
		val opened = mutableListOf<Route>()
		val manager = addons(listOf(addon)).also { it.start() }
		setContent { AddonsScreen(manager, { opened += it }, {}) }
		onNodeWithText("Test addon").performClick()
		waitForIdle()
		assertEquals(listOf<Route>(page), opened)
	}

	@Test
	fun uninstallInOverflowAfterConfirmation() = runComposeUiTest {
		uninstallable = true
		val manager = addons(listOf(addon)).also { it.start() }
		setContent { AddonsScreen(manager, {}, {}) }
		onNodeWithContentDescription("Settings").assertExists()
		onNodeWithText("Uninstall").assertDoesNotExist()
		onNodeWithContentDescription("Menu").performClick()
		onNodeWithText("Uninstall").performClick()
		onNodeWithText("Uninstall Test addon?").assertExists()
		onNodeWithText("Uninstall").performClick()
		waitForIdle()
		assertEquals(listOf<Addon>(addon), uninstalled)
	}

	@Test
	fun busyUntilAllJobsDone() = runComposeUiTest {
		setContent { AddonsScreen(addons(), {}, {}) }
		onNodeWithText("Reload").performClick()
		onNodeWithText("Clear").performClick()
		reload.complete(Unit)
		waitForIdle()
		onNode(busy).assertExists()
		setFolder.complete(Unit)
		waitUntilDoesNotExist(busy)
	}

	@Test
	fun failureShowsBannerAndRetries() = runComposeUiTest {
		setContent { AddonsScreen(addons(), {}, {}) }
		onNodeWithText("Reload").performClick()
		reload.completeExceptionally(IllegalStateException("boom"))
		waitUntilExactlyOneExists(hasText(FAILED))
		onNode(hasText("boom", substring = true)).assertDoesNotExist()
		onNode(busy).assertDoesNotExist()
		onNodeWithText("Retry").performClick()
		waitUntilExactlyOneExists(hasText(FAILED))
		assertEquals(2, reloads)
	}

	@Test
	fun failureOfBottomActionIsInView() = runComposeUiTest {
		val all =
			List(30) { i ->
				object : Addon by addon {
					override val id = "test$i"
				}
			}
		setContent { AddonsScreen(addons(all), {}, {}) }
		onNodeWithText("Reload").performScrollTo().performClick()
		reload.completeExceptionally(IllegalStateException("boom"))
		waitUntilExactlyOneExists(hasText(FAILED))
		onNodeWithText(FAILED).assertIsDisplayed()
		onNodeWithText("Reload").assertIsDisplayed()
	}

	@Test
	fun cancellationIsNotAnError() = runComposeUiTest {
		setContent { AddonsScreen(addons(), {}, {}) }
		onNodeWithText("Reload").performClick()
		reload.completeExceptionally(CancellationException("cancelled"))
		waitUntilDoesNotExist(busy)
		onNode(hasText(FAILED)).assertDoesNotExist()
	}

	private companion object {
		const val FAILED = "Addon action failed. See Log for details."
	}
}
