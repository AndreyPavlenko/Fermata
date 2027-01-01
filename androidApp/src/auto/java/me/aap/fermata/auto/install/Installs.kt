package me.aap.fermata.auto.install

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.AndroidApp
import me.aap.fermata.R
import me.aap.fermata.auto.install.adb.AdbShell
import me.aap.fermata.ui.component.PreferenceRow

/** Instead of a package: a reinstall of Fermata, and the steps of the guide. */
internal const val REINSTALL = ""

/** The tasks of a screen, one at a time. The install state is read-modify-written on Main only. */
@Stable
internal class Installs(val context: Context, private val scope: CoroutineScope, guide: MutableState<String?>) {
	private var job by mutableStateOf<Job?>(null)
	val busy get() = job != null

	/** The package of the last task, [REINSTALL], or null for a check for updates. */
	var target by mutableStateOf<String?>(null)
		private set
	var message by mutableStateOf<String?>(null)

	/** Downloaded percents of [target]. */
	var progress by mutableStateOf<Int?>(null)
		private set

	/** The package installed by the open Wireless debugging guide, or [REINSTALL]. */
	var guide by guide

	fun message(pkg: String?) = message.takeIf { target == pkg }

	fun fail(pkg: String?, e: Throwable) {
		target = pkg
		message = context.getString(R.string.auto_install_failed, e.message ?: e.javaClass.simpleName)
	}

	fun task(pkg: String?, block: suspend () -> Unit) {
		if (busy) return
		target = pkg
		message = null
		job = scope.launch {
			try {
				block()
			} finally {
				job = null
				progress = null
			}
		}
	}

	fun cancel() = job?.cancel()

	fun reinstall(method: InstallMethod) =
		task(REINSTALL) { launch(REINSTALL, ApkProvider.selfUri(context), method, true) }

	/**
	 * Downloads and installs [pkg], or opens the guide if it is needed first. [guided]: by the guide, which has checked
	 * the connection. [plain]: the user gives up the visibility in Android Auto.
	 */
	fun install(pkg: String, guided: Boolean = false, plain: Boolean = false, release: suspend () -> Result<ReleaseInfo>) =
		task(pkg) {
			val isAa = withContext(Dispatchers.IO) { getInstallSourceSnapshot(context).isAaInstalled }
			val method = selectUpdateMethod(Build.VERSION.SDK_INT, isAa, installPrefs.installState(), plain)
			if (method == InstallMethod.ADB && !guided && !adbReady()) {
				guide = pkg
				return@task
			}
			guide = null
			progress = 0
			val error = release().fold({ rel ->
				downloadApk(context, rel) { done, total ->
					if (total > 0) (done * 100 / total).toInt().let { if (it != progress) progress = it }
				}.exceptionOrNull()
			}, { it })
			progress = null
			if (error != null) return@task fail(pkg, error)
			// Else the next start would offer the setup the user has given up.
			if (plain && pkg == context.packageName) {
				installPrefs.run { saveInstallState(installState().copy(dontAskAgain = true)) }
			}
			if (!launch(pkg, ApkProvider.updateUri(context), method, false) && method == InstallMethod.ADB) guide = pkg
		}

	private fun adbReady() =
		Build.VERSION.SDK_INT >= 34 && AdbShell.isPaired(context) && AdbShell.isWirelessDebugEnabled(context)

	private suspend fun launch(pkg: String, uri: Uri, method: InstallMethod?, reinstall: Boolean): Boolean {
		val r = if (method == InstallMethod.ADB && Build.VERSION.SDK_INT >= 34) {
			launchAdb(context, uri, installPrefs, reinstall)
		} else {
			launchClassic(context, uri, installPrefs, method, reinstall)
		}
		when (r) {
			LaunchResult.Launched -> Unit
			LaunchResult.NeedsUnknownSourcesPermission -> message = context.getString(R.string.auto_install_unknown_sources)
			is LaunchResult.Failed -> fail(pkg, r.error)
		}
		return r == LaunchResult.Launched
	}
}

@Composable
internal fun rememberInstalls(): Installs {
	val scope = rememberCoroutineScope()
	val guide = rememberSaveable { mutableStateOf<String?>(null) }
	val installs = remember { Installs(AndroidApp.get(), scope, guide) }
	LifecycleResumeEffect(Unit) {
		if (!installs.busy) clearPendingAndRevoke(installs.context, installPrefs)
		Updater.dropInstalled()
		onPauseOrDispose {}
	}
	return installs
}

/** Of an update or a new app, with its guide. A click while downloading cancels. */
@Composable
internal fun InstallRow(
	installs: Installs,
	icon: ImageVector,
	title: String,
	pkg: String,
	name: String,
	summary: String? = null,
	enabled: Boolean = true,
	isUpdate: Boolean = false,
	release: suspend () -> Result<ReleaseInfo>
) {
	val own = installs.target == pkg
	val pct = installs.progress.takeIf { own }
	PreferenceRow(
		icon,
		title,
		summary =
			if (pct != null) stringResource(R.string.auto_install_downloading, pct) else installs.message(pkg) ?: summary,
		// Its own task keeps it enabled: a disabled row loses the D-pad focus.
		enabled = enabled && (own || !installs.busy),
		onClick = { if (pct != null) installs.cancel() else installs.install(pkg, release = release) }
	)
	if (installs.guide != pkg || Build.VERSION.SDK_INT < 34) return
	WirelessGuide(
		installs,
		stringResource(R.string.auto_install_wireless),
		stringResource(R.string.auto_install_guide_why, name)
	) { installs.install(pkg, guided = true, release = release) }
	if (isUpdate) {
		PreferenceRow(
			Icons.Filled.VisibilityOff,
			stringResource(R.string.auto_install_plain),
			summary = stringResource(R.string.auto_install_plain_summary, name),
			enabled = !installs.busy,
			onClick = { installs.install(pkg, plain = true, release = release) }
		)
	}
}
