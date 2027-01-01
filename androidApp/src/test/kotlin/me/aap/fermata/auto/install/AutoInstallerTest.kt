package me.aap.fermata.auto.install

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoInstallerTest {
	private val launch = 1_000_000L
	private val updated = 500L

	private fun pending(method: InstallMethod, base: InstallState = InstallState()) =
		base.copy(pendingMethod = method, pendingUpdateTime = updated, pendingLaunchMs = launch)

	private fun assertNoPending(s: InstallState) {
		assertEquals(Triple(null, 0L, 0L), Triple(s.pendingMethod, s.pendingUpdateTime, s.pendingLaunchMs))
		assertFalse(s.pendingReinstall)
	}

	/** The dialog of the start after an install launched from [state], [replaced] unless cancelled. */
	private fun promptAfter(
		state: InstallState,
		method: InstallMethod?,
		reinstall: Boolean,
		isAa: Boolean,
		sdk: Int = 34,
		replaced: Boolean = true
	): Prompt? {
		val old = state.launched(method, reinstall, updated, launch)
		val now = launch + if (replaced) 1 else SETTLE_WINDOW_MS + 1
		return startupPrompt(sdk, isAa, old, settleInstall(old, if (replaced) now else updated, isAa, now))
	}

	@Test
	fun amStartCommand() {
		val cmd = buildAmStartCommand("pkg/.Install", "content://auth/it's")
		assertTrue("-n 'pkg/.Install' " in cmd)
		assertTrue("-d 'content://auth/it'\\''s' " in cmd)
		assertTrue("-t 'application/vnd.android.package-archive' " in cmd)
		assertTrue(cmd.startsWith("am start --user current -a 'android.intent.action.INSTALL_PACKAGE' "))
		assertTrue(cmd.endsWith("2>&1; echo \"EXIT:\$?\""))
		assertFalse("--grant-read-uri-permission" in cmd)
	}

	@Test
	fun installSource() {
		val sys = setOf("com.google.android.packageinstaller")
		assertTrue(isValidInstallSource("com.android.vending", "com.android.vending", "self", sys))
		assertTrue(isValidInstallSource("com.android.vending", "com.google.android.packageinstaller", "self", sys))
		assertFalse(isValidInstallSource("com.android.vending", "com.android.shell", "self", sys + "com.android.shell"))
		assertFalse(isValidInstallSource("com.android.vending", "self", "self", sys + "self"))
		assertFalse(isValidInstallSource("com.android.vending", "com.other", "self", sys))
		assertFalse(isValidInstallSource("com.android.vending", null, "self", sys))
		assertFalse(isValidInstallSource("com.google.android.packageinstaller", "com.android.vending", "self", sys))
		assertFalse(isValidInstallSource(null, "com.android.vending", "self", sys))
	}

	@Test
	fun settleClassicSucceeds() {
		val s = settleInstall(
			pending(InstallMethod.CLASSIC, InstallState(classicStripped = true, adbFailed = true)),
			launch + 1,
			true,
			launch + 2
		)
		assertEquals(InstallMethod.CLASSIC, s.preferredMethod)
		assertFalse(s.classicStripped)
		assertFalse(s.adbFailed)
		assertNoPending(s)
	}

	@Test
	fun settleClassicStripped() {
		val s = settleInstall(pending(InstallMethod.CLASSIC), launch + SETTLE_WINDOW_MS, false, launch + SETTLE_WINDOW_MS)
		assertTrue(s.classicStripped)
		assertFalse(s.adbFailed)
		assertEquals(null, s.preferredMethod)
		assertNoPending(s)
	}

	@Test
	fun settleAdbSucceeds() {
		val s =
			settleInstall(
				pending(InstallMethod.ADB, InstallState(classicStripped = true, adbFailed = true)),
				launch + 1,
				true,
				launch + 2
			)
		assertEquals(InstallMethod.ADB, s.preferredMethod)
		assertTrue(s.classicStripped)
		assertFalse(s.adbFailed)
		assertNoPending(s)
	}

	@Test
	fun settleAdbFails() {
		val s = settleInstall(pending(InstallMethod.ADB, InstallState(classicStripped = true)), launch + 1, false, launch + 2)
		assertTrue(s.adbFailed)
		assertTrue(s.classicStripped)
		assertNoPending(s)
	}

	@Test
	fun settleCancelResume() = InstallMethod.entries.forEach { m ->
		val p = pending(m)
		assertEquals(p, settleInstall(p, updated, false, launch + 1))
		val expired = settleInstall(p, updated, false, launch + SETTLE_WINDOW_MS + 1)
		assertFalse(expired.classicStripped)
		assertFalse(expired.adbFailed)
		assertNoPending(expired)
	}

	@Test
	fun settleSideloadOutsideWindow() = InstallMethod.entries.forEach { m ->
		listOf(launch - 1, launch + SETTLE_WINDOW_MS + 1).forEach { t ->
			assertEquals(InstallState(), settleInstall(pending(m), t, false, t))
		}
	}

	@Test
	fun settleNoPending() {
		val s = InstallState(classicStripped = true)
		assertEquals(s, settleInstall(s, launch, true, launch))
	}

	@Test
	fun retry() {
		val failed = pending(InstallMethod.ADB, InstallState(classicStripped = true, adbFailed = true, dontAskAgain = true))
		assertEquals(UiMode.UNSUPPORTED, resolveUiState(34, false, failed).mode)
		val s = resetForRetry(failed)
		assertEquals(InstallState(dontAskAgain = true), s)
		val ui = resolveUiState(34, false, s)
		assertEquals(UiMode.CLASSIC, ui.mode)
		assertTrue(ui.showClassicOption)
	}

	@Test
	fun selectMethod() {
		assertEquals(InstallMethod.CLASSIC, selectUpdateMethod(34, InstallState()))
		assertEquals(InstallMethod.CLASSIC, selectUpdateMethod(34, InstallState(preferredMethod = InstallMethod.CLASSIC)))
		assertEquals(InstallMethod.ADB, selectUpdateMethod(34, InstallState(preferredMethod = InstallMethod.ADB)))
		assertEquals(InstallMethod.ADB, selectUpdateMethod(34, InstallState(classicStripped = true)))
		assertEquals(InstallMethod.CLASSIC, selectUpdateMethod(33, InstallState(preferredMethod = InstallMethod.ADB)))
		assertEquals(InstallMethod.CLASSIC, selectUpdateMethod(33, InstallState(classicStripped = true)))
		assertEquals(
			InstallMethod.CLASSIC,
			selectUpdateMethod(34, InstallState(preferredMethod = InstallMethod.ADB, classicStripped = true, adbFailed = true))
		)
	}

	@Test
	fun notVisibleUpdatesPlainly() {
		listOf(
			InstallState(),
			InstallState(classicStripped = true),
			InstallState(preferredMethod = InstallMethod.ADB, classicStripped = true)
		).forEach { s ->
			listOf(30, 34).forEach { assertNull(selectUpdateMethod(it, false, s)) }
			// Nothing is recorded, so the update does not change the later ones.
			val launched = s.launched(null, false, updated, launch)
			assertEquals(s, launched)
			assertEquals(s, settleInstall(launched, launch + 1, false, launch + 1))
		}
	}

	@Test
	fun visibleKeepsMethod() {
		assertEquals(InstallMethod.CLASSIC, selectUpdateMethod(34, true, InstallState()))
		assertEquals(InstallMethod.ADB, selectUpdateMethod(34, true, InstallState(classicStripped = true)))
		val s = InstallState(preferredMethod = InstallMethod.ADB)
		assertEquals(InstallMethod.ADB, selectUpdateMethod(34, true, s))
		assertEquals(pending(InstallMethod.ADB, s), s.launched(InstallMethod.ADB, false, updated, launch))
	}

	@Test
	fun plainUpdateOptsOut() {
		val s = InstallState(preferredMethod = InstallMethod.ADB, classicStripped = true)
		assertNull(selectUpdateMethod(34, true, s, plain = true))
		// Also drops the pending launch of an abandoned attempt.
		assertEquals(s, pending(InstallMethod.ADB, s).launched(null, false, updated, launch))
	}

	@Test
	fun setupIsOfferedOnce() {
		val s = InstallState()
		assertEquals(Prompt.Setup, startupPrompt(34, false, s, s))
		val asked = s.copy(dontAskAgain = true)
		assertNull(startupPrompt(34, false, asked, asked))
		assertNull(startupPrompt(34, true, s, s))
		val unsupported = InstallState(classicStripped = true, adbFailed = true)
		assertNull(startupPrompt(34, false, unsupported, unsupported))
	}

	@Test
	fun reinstallIsFollowedUp() {
		val s = InstallState(dontAskAgain = true)
		val stripped = s.copy(classicStripped = true)
		InstallMethod.entries.forEach { assertEquals(Prompt.Done, promptAfter(s, it, reinstall = true, isAa = true)) }
		assertEquals(Prompt.Stripped, promptAfter(s, InstallMethod.CLASSIC, reinstall = true, isAa = false))
		assertEquals(Prompt.Unsupported, promptAfter(s, InstallMethod.CLASSIC, reinstall = true, isAa = false, sdk = 33))
		assertEquals(Prompt.AdbFailed, promptAfter(s, InstallMethod.ADB, reinstall = true, isAa = false))
		assertEquals(Prompt.Unsupported, promptAfter(stripped, InstallMethod.ADB, reinstall = true, isAa = false))
		// Cancelled.
		InstallMethod.entries.forEach {
			assertNull(promptAfter(s, it, reinstall = true, isAa = false, replaced = false))
		}
	}

	@Test
	fun updateIsNotFollowedUp() {
		val s = InstallState(dontAskAgain = true)
		listOf(null, InstallMethod.CLASSIC, InstallMethod.ADB).forEach { m ->
			listOf(true, false).forEach { assertNull(promptAfter(s, m, reinstall = false, isAa = it)) }
		}
	}

	@Test
	fun stateIsSaved() {
		val prefs = MapPrefs()
		val s = InstallState(
			InstallMethod.ADB,
			updated,
			launch,
			pendingReinstall = true,
			InstallMethod.CLASSIC,
			classicStripped = true,
			adbFailed = true,
			dontAskAgain = true
		)
		prefs.saveInstallState(s)
		assertEquals(s, prefs.installState())
		prefs.saveInstallState(InstallState())
		assertTrue(prefs.map.isEmpty())
	}

	@Test
	fun uiLegacyUnsupported() {
		assertEquals(UiMode.CLASSIC, resolveUiState(33, false, InstallState()).mode)
		val ui = resolveUiState(33, false, InstallState(classicStripped = true))
		assertEquals(UiMode.UNSUPPORTED, ui.mode)
		assertFalse(ui.showClassicOption)
		assertFalse(ui.showAdbOption)
		assertFalse(ui.showAdbFailedNote)
	}

	@Test
	fun uiClassicThenAdbThenUnsupported() {
		var s = InstallState()
		resolveUiState(34, false, s).run {
			assertEquals(UiMode.CLASSIC, mode)
			assertTrue(showClassicOption)
			assertTrue(showAdbOption)
		}
		s = settleInstall(pending(InstallMethod.CLASSIC, s), launch + 1, false, launch + 1)
		resolveUiState(34, false, s).run {
			assertEquals(UiMode.ADB, mode)
			assertFalse(showClassicOption)
		}
		s = settleInstall(pending(InstallMethod.ADB, s), launch + 1, false, launch + 1)
		resolveUiState(34, false, s).run {
			assertEquals(UiMode.UNSUPPORTED, mode)
			assertFalse(showAdbOption)
			assertTrue(showAdbFailedNote)
		}
		// Terminal until an explicit retry: settling without a pending launch changes nothing.
		assertEquals(s, settleInstall(s, launch + 2, false, launch + 2))
	}

	@Test
	fun uiAdbFirstFallsBackToClassic() {
		var s = InstallState(preferredMethod = InstallMethod.ADB)
		assertEquals(UiMode.ADB, resolveUiState(34, false, s).mode)
		s = settleInstall(pending(InstallMethod.ADB, s), launch + 1, false, launch + 1)
		resolveUiState(34, false, s).run {
			assertEquals(UiMode.CLASSIC, mode)
			assertTrue(showClassicOption)
			assertTrue(showAdbFailedNote)
		}
	}

	@Test
	fun uiInstalled() = resolveUiState(34, true, InstallState(preferredMethod = InstallMethod.ADB)).run {
		assertEquals(UiMode.INSTALLED, mode)
		assertFalse(showClassicOption)
		assertFalse(showAdbOption)
	}

	@Test
	fun hiddenDeveloperSettings() {
		assertEquals(
			WirelessStep.GRANT_LOCAL_NETWORK,
			resolveWirelessStep(
				37,
				devOptions = false,
				onWifi = true,
				hasLocalNetworkPermission = false,
				wireless = true,
				serviceFound = false,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.PAIR,
			resolveWirelessStep(
				37,
				devOptions = false,
				onWifi = true,
				hasLocalNetworkPermission = true,
				wireless = false,
				serviceFound = true,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.READY,
			resolveWirelessStep(
				37,
				devOptions = false,
				onWifi = true,
				hasLocalNetworkPermission = true,
				wireless = false,
				serviceFound = true,
				paired = true
			)
		)
	}

	@Test
	fun wirelessSteps() {
		assertEquals(
			WirelessStep.ENABLE_DEV_OPTIONS,
			resolveWirelessStep(
				37,
				devOptions = false,
				onWifi = false,
				hasLocalNetworkPermission = false,
				wireless = false,
				serviceFound = false,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.GRANT_LOCAL_NETWORK,
			resolveWirelessStep(
				37,
				devOptions = true,
				onWifi = false,
				hasLocalNetworkPermission = false,
				wireless = false,
				serviceFound = false,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.CONNECT_WIFI,
			resolveWirelessStep(
				36,
				devOptions = true,
				onWifi = false,
				hasLocalNetworkPermission = false,
				wireless = false,
				serviceFound = false,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.ENABLE_WIRELESS,
			resolveWirelessStep(
				37,
				devOptions = true,
				onWifi = true,
				hasLocalNetworkPermission = true,
				wireless = false,
				serviceFound = false,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.ENABLE_WIRELESS,
			resolveWirelessStep(
				37,
				devOptions = true,
				onWifi = true,
				hasLocalNetworkPermission = true,
				wireless = true,
				serviceFound = false,
				paired = true
			)
		)
		assertEquals(
			WirelessStep.PAIR,
			resolveWirelessStep(
				37,
				devOptions = true,
				onWifi = true,
				hasLocalNetworkPermission = true,
				wireless = true,
				serviceFound = true,
				paired = false
			)
		)
		assertEquals(
			WirelessStep.READY,
			resolveWirelessStep(
				37,
				devOptions = true,
				onWifi = true,
				hasLocalNetworkPermission = true,
				wireless = true,
				serviceFound = true,
				paired = true
			)
		)
		// If the mDNS service is already discovered, do not block on Wi-Fi transport state.
		assertEquals(
			WirelessStep.READY,
			resolveWirelessStep(
				37,
				devOptions = true,
				onWifi = false,
				hasLocalNetworkPermission = true,
				wireless = true,
				serviceFound = true,
				paired = true
			)
		)
	}
}
