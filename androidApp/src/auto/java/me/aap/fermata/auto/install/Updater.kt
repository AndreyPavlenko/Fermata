package me.aap.fermata.auto.install

import android.content.Context
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.AndroidApp
import me.aap.fermata.AndroidPlatform
import me.aap.fermata.R
import me.aap.fermata.core.platform.AppUpdater
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SwitchPreferenceRow

/**
 * The file of [AutoInstallAddon], which must use this store instead of its `ctx.prefs`: two stores of one file
 * overwrite each other.
 */
internal val installPrefs by lazy {
	FilePrefStore(AndroidPlatform.configDirPath / "addons" / "${AutoInstallAddon.id}.cfg", AndroidPlatform.fileSystem)
}

/** The install [state] settled from [old] on start. */
internal class Settled(val isAa: Boolean, val old: InstallState, val state: InstallState)

/** Settles a pending install and returns the saved state. */
internal fun settle(context: Context, isAa: Boolean): InstallState {
	val old = installPrefs.installState()
	return settleInstall(old, lastUpdateTime(context), isAa, System.currentTimeMillis()).also {
		if (it != old) installPrefs.saveInstallState(it)
	}
}

/** Updates Fermata and the installed [EXTRA_APPS], independently of [AutoInstallAddon]. */
object Updater : AppUpdater {
	private val scope = MainScope()
	private val found = MutableStateFlow(emptyList<ReleaseInfo>())
	private val notice = MutableStateFlow<ReleaseInfo?>(null)

	/** Main thread only: the open screen offers the updates itself. */
	private var screenShown = false

	/** Once per process. */
	internal val settled = scope.async(start = CoroutineStart.LAZY) {
		val context = AndroidApp.get()
		val isAa = withContext(Dispatchers.IO) {
			cleanupStaleUpdate(context)
			getInstallSourceSnapshot(context).isAaInstalled
		}
		val old = installPrefs.installState()
		Settled(isAa, old, settle(context, isAa))
	}

	/** Once per process: the overlay is recomposed with the activity. */
	private val autoCheck = scope.launch(start = CoroutineStart.LAZY) {
		settled.await()
		checkForUpdates(AndroidApp.get(), installPrefs).getOrNull()?.ifEmpty { null }?.let {
			found.value = it
			if (!screenShown) notice.value = it[0]
		}
	}

	/** Unlike an update of Fermata, one of another app does not restart Fermata. */
	internal fun dropInstalled() = found.update { l ->
		l.filter { r -> installedVersion(AndroidApp.get(), r.packageName)?.let { isUpdate(r.version, it) } == true }
	}

	@Composable
	override fun SettingsRow(onOpen: () -> Unit) {
		val update = found.collectAsState().value.firstOrNull()
		LinkPreferenceRow(
			Icons.Filled.SystemUpdate,
			stringResource(R.string.auto_install_updates),
			value = update?.run { if (packageName == AndroidApp.get().packageName) "v$version" else "$name v$version" },
			onClick = onOpen
		)
	}

	@Composable
	override fun Screen(onNavigateBack: () -> Unit) =
		PreferenceScreen(stringResource(R.string.auto_install_updates), onNavigateBack) {
			PreferenceRow(
				Icons.Filled.Info,
				stringResource(R.string.auto_install_version),
				summary = remember { installedVersion(AndroidApp.get()) }
			)
			// The car shares the back stack, so may show this screen too.
			if (LocalCarKeyboard.current == null) Updates()
		}

	@Composable
	private fun Updates() {
		DisposableEffect(Unit) {
			screenShown = true
			notice.value = null
			onDispose { screenShown = false }
		}
		val installs = rememberInstalls()
		var auto by remember { mutableStateOf(installPrefs.autoCheck) }
		var prerelease by remember { mutableStateOf(installPrefs.prerelease) }
		found.collectAsState().value.forEach { rel ->
			InstallRow(
				installs,
				Icons.Filled.SystemUpdate,
				stringResource(R.string.auto_install_download, rel.name, rel.version),
				rel.packageName,
				rel.name,
				isUpdate = true
			) { Result.success(rel) }
		}
		val own = installs.target == null
		PreferenceRow(
			Icons.Filled.Refresh,
			stringResource(R.string.auto_install_check),
			Modifier.semantics { liveRegion = LiveRegionMode.Polite },
			summary = if (own && installs.busy) stringResource(R.string.auto_install_checking) else installs.message(null),
			// Its own task keeps it enabled: a disabled row loses the D-pad focus.
			enabled = own || !installs.busy,
			onClick = {
				installs.task(null) {
					checkForUpdates(installs.context, installPrefs, force = true)
						.onSuccess {
							found.value = it
							if (it.isEmpty()) installs.message = installs.context.getString(R.string.auto_install_up_to_date)
						}.onFailure { installs.fail(null, it) }
				}
			}
		)
		// Flushed: an exit right after the change does not save this store.
		SwitchPreferenceRow(
			Icons.Filled.Schedule,
			stringResource(R.string.auto_install_auto_check),
			auto,
			stringResource(R.string.auto_install_auto_check_summary)
		) {
			auto = it
			installPrefs.autoCheck = it
			installPrefs.flush()
		}
		SwitchPreferenceRow(
			Icons.Filled.Science,
			stringResource(R.string.auto_install_prerelease),
			prerelease,
			stringResource(R.string.auto_install_prerelease_summary),
			enabled = !installs.busy
		) {
			prerelease = it
			installPrefs.prerelease = it
			installPrefs.flush()
			found.value = emptyList()
			if (own) installs.message = null
		}
	}

	@Composable
	override fun Overlay(onOpen: () -> Unit) {
		LaunchedEffect(Unit) { autoCheck.join() }
		if (AndroidPlatform.isTv || prompt.collectAsState().value != null) return
		val rel = notice.collectAsState().value ?: return
		val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
			8_000,
			containsIcons = false,
			containsText = true,
			containsControls = true
		) ?: 8_000L
		LaunchedEffect(rel) {
			delay(timeout)
			notice.compareAndSet(rel, null)
		}
		Snackbar(
			modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
			action = {
				TextButton(
					{
						notice.value = null
						onOpen()
					},
					colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor)
				) { Text(stringResource(R.string.auto_install_update_action)) }
			},
			dismissAction = {
				IconButton({ notice.value = null }) {
					Icon(Icons.Filled.Close, stringResource(R.string.auto_install_dismiss))
				}
			}
		) {
			Text(
				stringResource(R.string.auto_install_update_available, rel.name, rel.version),
				maxLines = 2,
				overflow = TextOverflow.Ellipsis
			)
		}
	}
}
