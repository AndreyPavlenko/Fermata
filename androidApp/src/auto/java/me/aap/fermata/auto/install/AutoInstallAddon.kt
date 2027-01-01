package me.aap.fermata.auto.install

import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.AndroidApp
import me.aap.fermata.AndroidPlatform
import me.aap.fermata.R
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.OverlaySlot
import me.aap.fermata.nav.AddonsRoute
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen

@Serializable
data object AutoInstallRoute : Route

/** The open startup dialog. */
internal val prompt = MutableStateFlow<Prompt?>(null)

/** Once per process: the overlay is recomposed with the activity. */
private var prompted = false

/** Makes Fermata visible in Android Auto. The updates are in [Updater]. */
object AutoInstallAddon : Addon {
	override val id = "auto_install"
	override val name = "Android Auto install"
	override val icon = IconRef.Image { ICON.encodeToByteArray() }

	override fun PolymorphicModuleBuilder<Route>.routes() =
		subclass(AutoInstallRoute::class, AutoInstallRoute.serializer())

	override fun start(ctx: AddonContext) {
		ctx.settingsPage(AutoInstallRoute)
		ctx.screens { nav ->
			entry<AutoInstallRoute> {
				PreferenceScreen(stringResource(R.string.auto_install_title), nav::back) { AutoInstallScreen() }
			}
		}
		ctx.overlay(OverlaySlot.Free) {
			if (LocalCarKeyboard.current == null && !AndroidPlatform.isTv) {
				LaunchedEffect(Unit) {
					val s = Updater.settled.await()
					if (prompted) return@LaunchedEffect
					prompted = true
					val p = startupPrompt(Build.VERSION.SDK_INT, s.isAa, s.old, s.state)
					if (p == Prompt.Setup) installPrefs.run { saveInstallState(installState().copy(dontAskAgain = true)) }
					prompt.value = p
				}
				prompt.collectAsState().value?.let { StartupDialog(it, ctx) }
			}
		}
	}
}

@Composable
private fun StartupDialog(p: Prompt, ctx: AddonContext) {
	val close = { prompt.value = null }
	AlertDialog(
		close,
		{
			if (p.action == null) {
				TextButton(close) { Text(stringResource(R.string.auto_install_ok)) }
			} else {
				TextButton({
					close()
					ctx.app.push(SettingsRoute)
					ctx.app.push(AddonsRoute)
					ctx.app.push(AutoInstallRoute)
				}) { Text(stringResource(p.action)) }
			}
		},
		when {
			p == Prompt.Setup -> {
				{
					TextButton({
						close()
						AndroidApp.get().config.addons.setEnabled(AutoInstallAddon, false)
					}) { Text(stringResource(R.string.auto_install_not_needed)) }
				}
			}

			p.action != null -> {
				{ TextButton(close) { Text(stringResource(R.string.adb_cancel)) } }
			}

			else -> null
		},
		{ Text(stringResource(p.title)) },
		{ Text(stringResource(p.text)) }
	)
}

@Composable
private fun AutoInstallScreen() {
	val scope = rememberCoroutineScope()
	val installs = rememberInstalls()
	val context = installs.context
	val split = remember { isSplitApk(context) }
	var src by remember { mutableStateOf<InstallSourceSnapshot?>(null) }
	var state by remember { mutableStateOf(installPrefs.installState()) }
	var missing by remember { mutableStateOf(emptyList<ExtraApp>()) }

	LifecycleResumeEffect(Unit) {
		val job = scope.launch {
			// The startup prompt needs the state before the install is settled here.
			Updater.settled.await()
			val s = withContext(Dispatchers.IO) {
				missing = EXTRA_APPS.filter { installedVersion(context, it.packageName) == null }
				getInstallSourceSnapshot(context)
			}
			if (!installs.busy) state = settle(context, s.isAaInstalled)
			src = s
		}
		onPauseOrDispose { job.cancel() }
	}

	val s = src ?: return
	val aa = s.isAaInstalled
	val ui = resolveUiState(Build.VERSION.SDK_INT, aa, state)
	val guide = ui.showAdbOption && !split &&
		(installs.guide == REINSTALL || (installs.guide == null && ui.mode == UiMode.ADB))
	val unknown = stringResource(R.string.auto_install_unknown)
	PreferenceRow(
		if (aa) Icons.Filled.CheckCircle else Icons.Filled.Warning,
		stringResource(if (aa) R.string.auto_install_visible else R.string.auto_install_not_visible),
		summary = stringResource(R.string.auto_install_source, s.installing ?: unknown, s.initiating ?: unknown)
	)
	// The guide shows its errors itself.
	if (!aa && !guide) installs.message(REINSTALL)?.let { PreferenceNote(it, true) }
	when {
		aa -> Unit

		split -> PreferenceNote(stringResource(R.string.auto_install_split), true)

		ui.mode == UiMode.UNSUPPORTED -> {
			PreferenceNote(stringResource(R.string.auto_install_unsupported), true)
			PreferenceRow(
				Icons.Filled.Refresh,
				stringResource(R.string.auto_install_retry),
				enabled = !installs.busy,
				onClick = {
					state = resetForRetry(installPrefs.installState()).also(installPrefs::saveInstallState)
					installs.reinstall(InstallMethod.CLASSIC)
				}
			)
		}

		else -> {
			if (ui.showAdbFailedNote) PreferenceNote(stringResource(R.string.auto_install_adb_failed))
			if (ui.showClassicOption) {
				PreferenceRow(
					Icons.Filled.InstallMobile,
					stringResource(R.string.auto_install_classic),
					summary = stringResource(R.string.auto_install_classic_summary),
					enabled = !installs.busy,
					onClick = { installs.reinstall(InstallMethod.CLASSIC) }
				)
			}
			if (guide && Build.VERSION.SDK_INT >= 34) {
				WirelessGuide(installs, stringResource(R.string.auto_install_adb), null) {
					installs.reinstall(InstallMethod.ADB)
				}
			} else if (ui.showAdbOption) {
				LinkPreferenceRow(
					Icons.Filled.DeveloperMode,
					stringResource(R.string.auto_install_adb),
					stringResource(R.string.auto_install_adb_summary),
					enabled = !installs.busy
				) { installs.guide = REINSTALL }
			}
		}
	}

	if (missing.isNotEmpty()) PreferenceHeader(stringResource(R.string.auto_install_apps))
	missing.forEach { app ->
		InstallRow(
			installs,
			Icons.Filled.InstallMobile,
			stringResource(R.string.auto_install_app, app.name),
			app.packageName,
			app.name,
			stringResource(if (aa) app.summary else R.string.auto_install_app_not_visible),
			aa
		) { findRelease(app, installPrefs) }
	}
}

/** Material `system_update`. */
private const val ICON =
	"""<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#FF000000" android:pathData="M17,1.01L7,1c-1.1,0 -2,0.9 -2,2v18c0,1.1 0.9,2 2,2h10c1.1,0 2,-0.9 2,-2V3c0,-1.1 -0.9,-1.99 -2,-1.99zM17,19H7V5h10v14zM16,13h-3V8h-2v5H8l4,4 4,-4z"/></vector>"""
