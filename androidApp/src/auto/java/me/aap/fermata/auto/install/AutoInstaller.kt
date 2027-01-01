package me.aap.fermata.auto.install

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import java.io.IOException
import me.aap.fermata.auto.install.ApkProvider.Companion.APK_MIME
import me.aap.fermata.auto.install.adb.AdbShell
import me.aap.fermata.core.prefs.FilePrefStore
import me.aap.fermata.core.prefs.PrefStore

enum class InstallMethod { CLASSIC, ADB }

data class InstallState(
	val pendingMethod: InstallMethod? = null,
	val pendingUpdateTime: Long = 0L,
	val pendingLaunchMs: Long = 0L,
	val preferredMethod: InstallMethod? = null,
	val classicStripped: Boolean = false,
	val adbFailed: Boolean = false,
	val dontAskAgain: Boolean = false
)

enum class UiMode { INSTALLED, CLASSIC, ADB, UNSUPPORTED }

enum class WirelessStep {
	ENABLE_DEV_OPTIONS,
	GRANT_LOCAL_NETWORK,
	CONNECT_WIFI,
	ENABLE_WIRELESS,
	PAIR,
	READY
}

fun resolveWirelessStep(
	sdk: Int,
	devOptions: Boolean,
	onWifi: Boolean,
	hasLocalNetworkPermission: Boolean,
	wireless: Boolean,
	serviceFound: Boolean,
	paired: Boolean
): WirelessStep = when {
	// Android can hide the settings even when the local ADB service is running.
	!devOptions && !wireless && !serviceFound -> WirelessStep.ENABLE_DEV_OPTIONS

	sdk >= 37 && !hasLocalNetworkPermission -> WirelessStep.GRANT_LOCAL_NETWORK

	!serviceFound && !onWifi -> WirelessStep.CONNECT_WIFI

	!serviceFound -> WirelessStep.ENABLE_WIRELESS

	!paired -> WirelessStep.PAIR

	else -> WirelessStep.READY
}

data class AutoInstallUiState(
	val mode: UiMode,
	val showClassicOption: Boolean,
	val showAdbOption: Boolean,
	val showAdbFailedNote: Boolean
)

sealed interface LaunchResult {
	data object Launched : LaunchResult

	data object NeedsUnknownSourcesPermission : LaunchResult

	data class Failed(val error: Throwable) : LaunchResult
}

data class InstallSourceSnapshot(val installing: String?, val initiating: String?, val isAaInstalled: Boolean)

const val SETTLE_WINDOW_MS = 10L * 60L * 1000L

private const val VENDING = "com.android.vending"
private const val SHELL = "com.android.shell"
private const val SETTINGS = "com.android.settings"
private val EXIT = Regex("""EXIT:(\d+)""")

fun isValidInstallSource(
	installing: String?,
	initiating: String?,
	selfPkg: String,
	systemInstallers: Set<String>
): Boolean = installing == VENDING &&
	initiating != null &&
	initiating != SHELL &&
	initiating != selfPkg &&
	(initiating == VENDING || initiating in systemInstallers)

private fun InstallState.clearPending() = copy(pendingMethod = null, pendingUpdateTime = 0L, pendingLaunchMs = 0L)

/** Attributes an update to the pending launch only if it happened within [SETTLE_WINDOW_MS] of the launch. */
fun settleInstall(state: InstallState, currentUpdateTime: Long, isAa: Boolean, nowMs: Long): InstallState {
	val method = state.pendingMethod ?: return state
	if (currentUpdateTime <= state.pendingUpdateTime) {
		return if (nowMs - state.pendingLaunchMs > SETTLE_WINDOW_MS) state.clearPending() else state
	}
	val s = state.clearPending()
	return when {
		currentUpdateTime - state.pendingLaunchMs !in 0..SETTLE_WINDOW_MS -> s

		isAa -> s.copy(
			preferredMethod = method,
			adbFailed = false,
			classicStripped =
				s.classicStripped && method != InstallMethod.CLASSIC
		)

		method == InstallMethod.CLASSIC -> s.copy(classicStripped = true)

		else -> s.copy(adbFailed = true)
	}
}

fun resetForRetry(state: InstallState): InstallState =
	state.clearPending().copy(classicStripped = false, adbFailed = false)

fun selectUpdateMethod(sdk: Int, state: InstallState): InstallMethod =
	if (sdk >= 34 && !state.adbFailed && (state.preferredMethod == InstallMethod.ADB || state.classicStripped)) {
		InstallMethod.ADB
	} else {
		InstallMethod.CLASSIC
	}

fun resolveUiState(sdk: Int, isAa: Boolean, state: InstallState): AutoInstallUiState {
	val adb = sdk >= 34 && !state.adbFailed
	return AutoInstallUiState(
		mode =
			when {
				isAa -> UiMode.INSTALLED
				state.classicStripped && !adb -> UiMode.UNSUPPORTED
				selectUpdateMethod(sdk, state) == InstallMethod.ADB -> UiMode.ADB
				else -> UiMode.CLASSIC
			},
		showClassicOption = !isAa && !state.classicStripped,
		showAdbOption = !isAa && adb,
		showAdbFailedNote = !isAa && sdk >= 34 && state.adbFailed
	)
}

private fun String.shellQuote() = "'${replace("'", "'\\''")}'"

fun buildAmStartCommand(componentFlatName: String, contentUri: String): String =
	"am start --user current -a 'android.intent.action.INSTALL_PACKAGE' -n ${componentFlatName.shellQuote()} " +
		"-d ${contentUri.shellQuote()} -t '$APK_MIME' " +
		"--es android.intent.extra.INSTALLER_PACKAGE_NAME $VENDING " +
		"--ez android.intent.extra.NOT_UNKNOWN_SOURCE true 2>&1; echo \"EXIT:\$?\""

// Android wiring

@Suppress("DEPRECATION")
internal fun PackageManager.installedInfo(pkg: String, flags: Int = 0): PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
	getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
} else {
	getPackageInfo(pkg, flags)
}

fun lastUpdateTime(context: Context): Long = context.packageManager.installedInfo(context.packageName).lastUpdateTime

/** The string [name] of the system settings, in the language the user sees there, or [fallback]. */
@SuppressLint("DiscouragedApi")
internal fun Context.settingsLabel(name: String, @StringRes fallback: Int): String = runCatching {
	val res = packageManager.getResourcesForApplication(SETTINGS)
	res.getString(res.getIdentifier(name, "string", SETTINGS))
}.getOrElse { getString(fallback) }

/** With the git hash, unlike `BuildConfig.VERSION`, or null if [pkg] is not installed. */
fun installedVersion(context: Context, pkg: String = context.packageName): String? = try {
	context.packageManager.installedInfo(pkg).versionName
} catch (_: PackageManager.NameNotFoundException) {
	null
}

fun isSplitApk(context: Context): Boolean = !context.applicationInfo.splitSourceDirs.isNullOrEmpty()

/** System activities handling the APK [uri]: ACTION_INSTALL_PACKAGE first, ACTION_VIEW as fallback. */
@Suppress("DEPRECATION")
private fun systemInstallers(context: Context, uri: Uri): Pair<String, List<ResolveInfo>>? {
	val pm = context.packageManager
	val flags = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
	return listOf(Intent.ACTION_INSTALL_PACKAGE, Intent.ACTION_VIEW).firstNotNullOfOrNull { action ->
		val intent = Intent(action).setDataAndType(uri, APK_MIME)
		val found =
			if (Build.VERSION.SDK_INT >= 33) {
				pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
			} else {
				pm.queryIntentActivities(intent, flags)
			}
		found.takeIf { it.isNotEmpty() }?.let { action to it }
	}
}

fun resolveSystemInstaller(context: Context, uri: Uri): Pair<String, ComponentName>? {
	val (action, found) = systemInstallers(context, uri) ?: return null
	val info = (found.firstOrNull { "packageinstaller" in it.activityInfo.packageName } ?: found[0]).activityInfo
	return action to ComponentName(info.packageName, info.name)
}

fun getInstallSourceSnapshot(context: Context): InstallSourceSnapshot {
	val src = context.packageManager.getInstallSourceInfo(context.packageName)
	val installers =
		systemInstallers(context, ApkProvider.selfUri(context))?.second.orEmpty().mapTo(HashSet()) {
			it.activityInfo.packageName
		}
	return InstallSourceSnapshot(
		src.installingPackageName,
		src.initiatingPackageName,
		isValidInstallSource(src.installingPackageName, src.initiatingPackageName, context.packageName, installers)
	)
}

private fun noInstaller() = LaunchResult.Failed(ActivityNotFoundException("No system package installer"))

@Suppress("DEPRECATION")
fun launchClassic(context: Context, uri: Uri, prefs: PrefStore): LaunchResult {
	if (!context.packageManager.canRequestPackageInstalls()) {
		return try {
			context.startActivity(
				Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
					.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
			)
			LaunchResult.NeedsUnknownSourcesPermission
		} catch (e: Exception) {
			LaunchResult.Failed(e)
		}
	}
	val (action, cmp) = resolveSystemInstaller(context, uri) ?: return noInstaller()
	val state = prefs.installState()
	prefs.saveInstallState(
		state.copy(
			pendingMethod = InstallMethod.CLASSIC,
			pendingUpdateTime = lastUpdateTime(context),
			pendingLaunchMs = System.currentTimeMillis()
		)
	)
	return try {
		context.startActivity(
			Intent(action).apply {
				component = cmp
				setDataAndType(uri, APK_MIME)
				addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
				putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, VENDING)
				putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
			}
		)
		LaunchResult.Launched
	} catch (e: Exception) {
		prefs.saveInstallState(state.clearPending())
		LaunchResult.Failed(e)
	}
}

@RequiresApi(34)
suspend fun launchAdb(context: Context, uri: Uri, prefs: PrefStore): LaunchResult {
	val (_, cmp) = resolveSystemInstaller(context, uri) ?: return noInstaller()
	listOf(SHELL, cmp.packageName).forEach { context.grantUriPermission(it, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
	var launched = false
	try {
		val out = AdbShell.runShell(context, buildAmStartCommand(cmp.flattenToString(), uri.toString()))
		val res = out.getOrElse { return LaunchResult.Failed(it) }
		// am start may report "Error: ..." and still exit with 0 on some releases.
		if (EXIT.findAll(res).lastOrNull()?.groupValues?.get(1) != "0" || "Error" in res) {
			return LaunchResult.Failed(IOException(res.trim()))
		}
		prefs.saveInstallState(
			prefs.installState().copy(
				pendingMethod = InstallMethod.ADB,
				pendingUpdateTime = lastUpdateTime(context),
				pendingLaunchMs = System.currentTimeMillis()
			)
		)
		launched = true
		return LaunchResult.Launched
	} finally {
		if (!launched) context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
	}
}

/** On resume after a cancelled install: clears the pending launch if the app was not updated. */
fun clearPendingAndRevoke(context: Context, prefs: PrefStore) {
	val state = prefs.installState()
	if (state.pendingMethod == null || lastUpdateTime(context) != state.pendingUpdateTime) return
	listOf(ApkProvider.selfUri(context), ApkProvider.updateUri(context)).forEach {
		context.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
	}
	prefs.saveInstallState(state.clearPending())
}

private const val PENDING_METHOD = "pending_method"
private const val PENDING_UPDATE_TIME = "pending_update_time"
private const val PENDING_LAUNCH_MS = "pending_launch_ms"
private const val PREFERRED_METHOD = "preferred_method"
private const val CLASSIC_STRIPPED = "classic_stripped"
private const val ADB_FAILED = "adb_failed"
private const val DONT_ASK_AGAIN = "dont_ask_again"

private fun PrefStore.method(key: String) = get(key) { v -> InstallMethod.entries.firstOrNull { it.name == v } }

private fun PrefStore.long(key: String) = get(key, String::toLongOrNull) ?: 0L

internal fun PrefStore.bool(key: String) = get(key, String::toBoolean) ?: false

/** Defaults are removed, as by the delegated prefs. */
internal fun <T : Any> PrefStore.put(key: String, value: T?) = set(key, value) { it.toString() }

fun PrefStore.installState() = InstallState(
	pendingMethod = method(PENDING_METHOD),
	pendingUpdateTime = long(PENDING_UPDATE_TIME),
	pendingLaunchMs = long(PENDING_LAUNCH_MS),
	preferredMethod = method(PREFERRED_METHOD),
	classicStripped = bool(CLASSIC_STRIPPED),
	adbFailed = bool(ADB_FAILED),
	dontAskAgain = bool(DONT_ASK_AGAIN)
)

/** Flushed synchronously: the package installer may kill the process right after. */
fun PrefStore.saveInstallState(state: InstallState) {
	put(PENDING_METHOD, state.pendingMethod)
	put(PENDING_UPDATE_TIME, state.pendingUpdateTime.takeIf { it != 0L })
	put(PENDING_LAUNCH_MS, state.pendingLaunchMs.takeIf { it != 0L })
	put(PREFERRED_METHOD, state.preferredMethod)
	put(CLASSIC_STRIPPED, state.classicStripped.takeIf { it })
	put(ADB_FAILED, state.adbFailed.takeIf { it })
	put(DONT_ASK_AGAIN, state.dontAskAgain.takeIf { it })
	(this as? FilePrefStore)?.flush()
}
