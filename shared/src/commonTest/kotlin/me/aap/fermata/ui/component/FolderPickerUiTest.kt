package me.aap.fermata.ui.component

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.nav.BackHandlers
import me.aap.fermata.nav.LocalBackHandlers
import me.aap.fermata.nav.Route
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalTestApi::class)
class FolderPickerUiTest {
	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun listsEntriesAndNavigatesIntoFolders() = runComposeUiTest {
		val fs = getPlatform().fileSystem
		val dir = getPlatform().cacheDirPath / "picker"
		fs.createDirectories(dir / "sub")
		fs.write(dir / "file.txt") {}
		val nav = mutableListOf<Route>()
		setContent { FolderPickerScreen(FolderPickerRoute(dir.toString()), { nav += it }, {}, {}) }
		waitUntilExactlyOneExists(hasText("sub"))
		onNodeWithText("file.txt").performClick()
		assertEquals(emptyList(), nav)
		onNodeWithText("sub").performClick()
		assertEquals(listOf<Route>(FolderPickerRoute((dir / "sub").toString())), nav)
	}

	@Test
	fun systemBackGoesToParentFolderThenLetsBackThrough() = runComposeUiTest {
		val dir = getPlatform().cacheDirPath / "picker-back"
		getPlatform().fileSystem.createDirectories(dir / "sub")
		val nav = mutableListOf<Route>()
		val handlers = BackHandlers()
		setContent {
			CompositionLocalProvider(LocalBackHandlers provides handlers) {
				FolderPickerScreen(FolderPickerRoute((dir / "sub").toString()), { nav += it }, {}, {})
			}
		}
		waitForIdle()
		assertTrue(handlers.handle())
		assertEquals(listOf<Route>(FolderPickerRoute(dir.toString())), nav)
	}

	@Test
	fun systemBackAtRootIsNotConsumed() = runComposeUiTest {
		val nav = mutableListOf<Route>()
		val handlers = BackHandlers()
		setContent {
			CompositionLocalProvider(LocalBackHandlers provides handlers) {
				FolderPickerScreen(FolderPickerRoute(), { nav += it }, {}, {})
			}
		}
		waitForIdle()
		assertFalse(handlers.handle())
		assertEquals(emptyList(), nav)
	}

	@Test
	fun remoteChooserOffersAddServer() = runComposeUiTest {
		setContent { FolderPickerScreen(FolderPickerRoute(remote = true), {}, {}, {}) }
		waitForIdle()
		// Without native code there is no remote file system to add a server of.
		if (Vfs.remote.isEmpty()) {
			onNodeWithText("Add network server").assertDoesNotExist()
		} else {
			waitUntilExactlyOneExists(hasText("Add network server"))
		}
	}

	@Test
	fun showsEmptyFolder() = runComposeUiTest {
		val dir = getPlatform().cacheDirPath / "empty"
		getPlatform().fileSystem.createDirectories(dir)
		setContent { FolderPickerScreen(FolderPickerRoute(dir.toString()), {}, {}, {}) }
		waitUntilExactlyOneExists(hasText("Empty folder"))
	}

	@Test
	fun fileSystemRootIsTitledLocalStorage() = runComposeUiTest {
		setContent { FolderPickerScreen(FolderPickerRoute("/"), {}, {}, {}) }
		// The title and the only breadcrumb.
		waitUntilAtLeastOneExists(hasText("Local Storage"))
	}

	@Test
	fun breadcrumbOpensAncestor() = runComposeUiTest {
		val dir = getPlatform().cacheDirPath / "picker-crumbs"
		getPlatform().fileSystem.createDirectories(dir / "sub")
		val nav = mutableListOf<Route>()
		setContent { FolderPickerScreen(FolderPickerRoute((dir / "sub").toString()), { nav += it }, {}, {}) }
		waitUntilExactlyOneExists(hasText("picker-crumbs") and hasClickAction())
		onNode(hasText("picker-crumbs") and hasClickAction()).performClick()
		assertEquals(listOf<Route>(FolderPickerRoute(dir.toString())), nav)
	}

	@Test
	fun errorBannerRetries() = runComposeUiTest {
		val dir = getPlatform().cacheDirPath / "picker-missing"
		val fs = getPlatform().fileSystem
		fs.deleteRecursively(dir)
		setContent { FolderPickerScreen(FolderPickerRoute(dir.toString()), {}, {}, {}) }
		waitUntilExactlyOneExists(hasText("Retry"))
		fs.createDirectories(dir)
		onNodeWithText("Retry").performClick()
		waitUntilExactlyOneExists(hasText("Empty folder"))
		onNodeWithText("Retry").assertDoesNotExist()
	}
}
