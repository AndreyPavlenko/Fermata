package me.aap.fermata.auto.install

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
import android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS
import android.provider.Settings.ACTION_WIFI_SETTINGS
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.AndroidPlatform
import me.aap.fermata.R
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.addon.OverlaySlot
import me.aap.fermata.auto.install.adb.ADB_CONNECT_SERVICE
import me.aap.fermata.auto.install.adb.AdbMdns
import me.aap.fermata.auto.install.adb.AdbPairingService
import me.aap.fermata.auto.install.adb.AdbShell
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.nav.AddonsRoute
import me.aap.fermata.nav.IconRef
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.SettingsRoute
import me.aap.fermata.services.requestPermissions
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.LinkPreferenceRow
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SwitchPreferenceRow

@Serializable
data object AutoInstallRoute : Route

private enum class Prompt { Setup, Stripped, Unsupported, Done }

/** The guide reinstalls Fermata, unlike one opened for the package of an update or a new app. */
private const val REINSTALL = ""

/** Found by the periodic check, offered by [AutoInstallScreen]. */
private val found = MutableStateFlow(emptyList<ReleaseInfo>())
private val updateNotice = MutableStateFlow<ReleaseInfo?>(null)
private val prompt = MutableStateFlow<Prompt?>(null)

/** Main thread only: [AutoInstallScreen] offers the update itself. */
private var screenShown = false

/** Once per process: the overlay is recomposed with the activity. */
private var checked = false

private fun AddonContext.openAutoInstall() {
	app.push(SettingsRoute)
	app.push(AddonsRoute)
	app.push(AutoInstallRoute)
}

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
				PreferenceScreen(stringResource(R.string.auto_install_title), nav::back) { AutoInstallScreen(ctx.prefs) }
			}
		}
		ctx.overlay(OverlaySlot.Free) {
			if (LocalCarKeyboard.current == null && !AndroidPlatform.isTv) {
				val context = LocalContext.current.applicationContext
				LaunchedEffect(Unit) {
					if (checked) return@LaunchedEffect
					checked = true
					prompt.value = startupPrompt(context, ctx.prefs)
					checkForUpdates(context, ctx.prefs).getOrNull()?.ifEmpty { null }?.let {
						found.value = it
						if (!screenShown) updateNotice.value = it[0]
					}
				}
				prompt.collectAsState().value?.let { StartupDialog(it, ctx) }
			}
		}
		ctx.overlay {
			if (LocalCarKeyboard.current == null && !AndroidPlatform.isTv && prompt.collectAsState().value == null) {
				val rel = updateNotice.collectAsState().value ?: return@overlay
				val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
					8_000,
					containsIcons = false,
					containsText = true,
					containsControls = true
				) ?: 8_000L
				LaunchedEffect(rel) {
					delay(timeout)
					updateNotice.compareAndSet(rel, null)
				}
				Snackbar(
					modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
					action = {
						TextButton(
							{
								updateNotice.value = null
								ctx.openAutoInstall()
							},
							colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor)
						) { Text(stringResource(R.string.auto_install_update_action)) }
					},
					dismissAction = {
						IconButton({ updateNotice.value = null }) {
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
	}
}

/** Settles a pending install and returns the saved state. */
private fun settle(context: Context, prefs: PrefStore, isAa: Boolean): InstallState {
	val old = prefs.installState()
	return settleInstall(old, lastUpdateTime(context), isAa, System.currentTimeMillis()).also {
		if (it != old) prefs.saveInstallState(it)
	}
}

/** Called on Main: the install state is read-modify-written there only. */
private suspend fun startupPrompt(context: Context, prefs: PrefStore): Prompt? {
	val isAa = withContext(Dispatchers.IO) {
		cleanupStaleUpdate(context)
		getInstallSourceSnapshot(context).isAaInstalled
	}
	val old = prefs.installState()
	val s = settle(context, prefs, isAa)
	return when {
		// The first successful setup only, not every update.
		isAa -> Prompt.Done.takeIf { old.preferredMethod == null && s.preferredMethod != null }

		s.dontAskAgain -> null

		resolveUiState(Build.VERSION.SDK_INT, false, s).mode == UiMode.UNSUPPORTED -> Prompt.Unsupported

		s.classicStripped -> Prompt.Stripped

		else -> Prompt.Setup
	}
}

@Composable
private fun StartupDialog(p: Prompt, ctx: AddonContext) {
	val close: (Boolean) -> Unit = { dontAsk ->
		prompt.value = null
		if (dontAsk) ctx.prefs.saveInstallState(ctx.prefs.installState().copy(dontAskAgain = true))
	}
	val setup = p == Prompt.Setup || p == Prompt.Stripped
	val dismiss = { close(p == Prompt.Unsupported) }
	val (title, text) = when (p) {
		Prompt.Setup -> R.string.auto_install_setup to R.string.auto_install_setup_text
		Prompt.Stripped -> R.string.auto_install_setup to R.string.auto_install_stripped_text
		Prompt.Unsupported -> R.string.auto_install_unsupported_title to R.string.auto_install_unsupported
		Prompt.Done -> R.string.auto_install_done to R.string.auto_install_done_text
	}
	AlertDialog(
		dismiss,
		{
			if (setup) {
				TextButton({
					close(false)
					ctx.openAutoInstall()
				}) {
					Text(
						stringResource(if (p == Prompt.Setup) R.string.auto_install_setup_action else R.string.auto_install_continue)
					)
				}
			} else {
				TextButton(dismiss) { Text(stringResource(R.string.auto_install_ok)) }
			}
		},
		if (setup) {
			{ TextButton({ close(true) }) { Text(stringResource(R.string.auto_install_dont_ask)) } }
		} else {
			null
		},
		{ Text(stringResource(title)) },
		{ Text(stringResource(text)) }
	)
}

@Composable
private fun AutoInstallScreen(prefs: PrefStore) {
	DisposableEffect(Unit) {
		screenShown = true
		updateNotice.value = null
		onDispose { screenShown = false }
	}
	val context = LocalContext.current.applicationContext
	val scope = rememberCoroutineScope()
	val split = remember { isSplitApk(context) }
	val version = remember { installedVersion(context) }
	var src by remember { mutableStateOf<InstallSourceSnapshot?>(null) }
	var state by remember { mutableStateOf(prefs.installState()) }
	// The package installed by the open Wireless debugging guide or [REINSTALL].
	var guide by rememberSaveable { mutableStateOf<String?>(null) }
	var manual by remember { mutableStateOf(false) }
	var job by remember { mutableStateOf<Job?>(null) }
	var checking by remember { mutableStateOf(false) }
	var progress by remember { mutableStateOf<Int?>(null) }
	var missing by remember { mutableStateOf(emptyList<ExtraApp>()) }
	// The package being updated or installed, or the last one.
	var target by remember { mutableStateOf<String?>(null) }
	// Of the Android Auto section, and of the check, update and install rows.
	var message by remember { mutableStateOf<String?>(null) }
	var updateNote by remember { mutableStateOf<String?>(null) }
	var prerelease by remember { mutableStateOf(prefs.prerelease) }

	fun failed(e: Throwable) = context.getString(R.string.auto_install_failed, e.message ?: e.javaClass.simpleName)

	fun adbReady() = Build.VERSION.SDK_INT >= 34 && AdbShell.isPaired(context) && AdbShell.isWirelessDebugEnabled(context)

	fun openIntent(intent: Intent) {
		runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
			.onFailure { message = failed(it) }
	}

	fun task(pkg: String? = null, block: suspend () -> Unit) {
		target = pkg
		message = null
		updateNote = null
		job = scope.launch {
			try {
				block()
			} finally {
				job = null
				checking = false
				progress = null
			}
		}
	}

	@RequiresApi(34)
	fun startPairing() {
		task {
			if (context.requestPermissions(POST_NOTIFICATIONS)) {
				AdbPairingService.start(context)
				openIntent(wirelessSettings())
			} else {
				openIntent(appSettings(context))
				message = context.getString(R.string.auto_install_permission_denied)
			}
		}
	}

	suspend fun install(uri: Uri, adb: Boolean): String? = when (
		val r =
			if (adb && Build.VERSION.SDK_INT >= 34) launchAdb(context, uri, prefs) else launchClassic(context, uri, prefs)
	) {
		LaunchResult.Launched -> null
		LaunchResult.NeedsUnknownSourcesPermission -> context.getString(R.string.auto_install_unknown_sources)
		is LaunchResult.Failed -> failed(r.error)
	}

	// The install state is read-modify-written on Main only, as by the install actions, and not while one runs.
	LifecycleResumeEffect(Unit) {
		if (job == null) clearPendingAndRevoke(context, prefs)
		// Unlike an update of Fermata, one of another app does not restart Fermata.
		found.update { l ->
			l.filter { r -> installedVersion(context, r.packageName)?.let { isUpdate(r.version, it) } == true }
		}
		val resumeJob = scope.launch {
			val s = withContext(Dispatchers.IO) {
				missing = EXTRA_APPS.filter { installedVersion(context, it.packageName) == null }
				getInstallSourceSnapshot(context)
			}
			if (job == null) state = settle(context, prefs, s.isAaInstalled)
			src = s
		}
		onPauseOrDispose { resumeJob.cancel() }
	}

	val s = src ?: return
	val aa = s.isAaInstalled
	val ui = resolveUiState(Build.VERSION.SDK_INT, aa, state)
	val busy = job != null

	fun reinstall(adb: Boolean) = task { message = install(ApkProvider.selfUri(context), adb) }

	@Composable
	fun Guide(install: () -> Unit) {
		if (Build.VERSION.SDK_INT >= 34) {
			WirelessGuide(context, busy, ::openIntent, ::startPairing, { manual = true }, install)
		}
	}

	// Of an update or a new app. A tap while downloading cancels.
	@Composable
	fun InstallRow(
		icon: ImageVector,
		title: String,
		pkg: String,
		summary: String?,
		enabled: Boolean,
		release: suspend () -> Result<ReleaseInfo>
	) {
		val pct = progress.takeIf { pkg == target }
		val adb = selectUpdateMethod(Build.VERSION.SDK_INT, state) == InstallMethod.ADB

		fun start() {
			guide = null
			task(pkg) {
				progress = 0
				val error = release().fold({ rel ->
					downloadApk(context, rel) { done, total ->
						if (total > 0) (done * 100 / total).toInt().let { if (it != progress) progress = it }
					}.exceptionOrNull()
				}, { it })
				progress = null
				updateNote =
					if (error == null) {
						install(ApkProvider.updateUri(context), adb).also { if (adb && it != null) guide = pkg }
					} else {
						failed(error)
					}
			}
		}
		PreferenceRow(
			icon,
			title,
			summary =
				if (pct != null) {
					stringResource(R.string.auto_install_downloading, pct)
				} else {
					updateNote.takeIf { pkg == target } ?: summary
				},
			enabled = (enabled && !busy) || pct != null,
			onClick = {
				when {
					pct != null -> job?.cancel()
					adb && !adbReady() -> guide = pkg
					else -> start()
				}
			}
		)
		if (guide == pkg) Guide(::start)
	}

	PreferenceHeader(stringResource(R.string.auto_install_aa))
	val unknown = stringResource(R.string.auto_install_unknown)
	PreferenceRow(
		if (aa) Icons.Filled.CheckCircle else Icons.Filled.Warning,
		stringResource(if (aa) R.string.auto_install_visible else R.string.auto_install_not_visible),
		summary = stringResource(R.string.auto_install_source, s.installing ?: unknown, s.initiating ?: unknown)
	)
	message?.let { PreferenceNote(it, true) }
	when {
		aa -> Unit

		split -> PreferenceNote(stringResource(R.string.auto_install_split), true)

		ui.mode == UiMode.UNSUPPORTED -> {
			PreferenceNote(stringResource(R.string.auto_install_unsupported), true)
			PreferenceRow(Icons.Filled.Refresh, stringResource(R.string.auto_install_retry), enabled = !busy, onClick = {
				state = resetForRetry(prefs.installState()).also(prefs::saveInstallState)
				reinstall(false)
			})
		}

		else -> {
			if (ui.showAdbFailedNote) PreferenceNote(stringResource(R.string.auto_install_adb_failed))
			if (ui.showClassicOption) {
				PreferenceRow(
					Icons.Filled.InstallMobile,
					stringResource(R.string.auto_install_classic),
					summary = stringResource(R.string.auto_install_classic_summary),
					enabled = !busy,
					onClick = { reinstall(false) }
				)
			}
			if (ui.showAdbOption) {
				if (guide == REINSTALL || (guide == null && ui.mode == UiMode.ADB)) {
					Guide { reinstall(true) }
				} else {
					LinkPreferenceRow(
						Icons.Filled.DeveloperMode,
						stringResource(R.string.auto_install_adb),
						stringResource(R.string.auto_install_adb_summary),
						enabled = !busy
					) { guide = REINSTALL }
				}
			}
		}
	}

	if (manual && Build.VERSION.SDK_INT >= 34) {
		var port by remember { mutableStateOf("") }
		var code by remember { mutableStateOf("") }
		var portFocused by remember { mutableStateOf(false) }
		var codeFocused by remember { mutableStateOf(false) }
		var portTouched by remember { mutableStateOf(false) }
		var codeTouched by remember { mutableStateOf(false) }
		val p = port.toIntOrNull()?.takeIf { it in 1..65535 }
		val valid = p != null && code.length == 6
		val portError = portTouched && p == null
		val codeError = codeTouched && code.length != 6
		val focus = LocalFocusManager.current
		val close = { manual = false }
		val submit = {
			if (p != null && code.length == 6) {
				close()
				task { AdbShell.pair(context, p, code).onFailure { e -> message = failed(e) } }
			}
		}
		AlertDialog(
			close,
			{ TextButton(submit, enabled = valid) { Text(stringResource(R.string.auto_install_pair_ok)) } },
			{ TextButton(close) { Text(stringResource(R.string.adb_cancel)) } },
			{ Text(stringResource(R.string.auto_install_manual)) },
			{
				Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
					Text(stringResource(R.string.auto_install_manual_text))
					OutlinedTextField(
						port,
						{ v -> if (v.length <= 5 && v.all(Char::isDigit)) port = v },
						Modifier.fillMaxWidth().onFocusChanged {
							if (it.isFocused) {
								portFocused = true
							} else if (portFocused) {
								portTouched =
									true
							}
						},
						singleLine = true,
						isError = portError,
						supportingText = if (portError) {
							{ Text(stringResource(R.string.auto_install_port_error)) }
						} else {
							null
						},
						keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
						keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Next) }),
						label = { Text(stringResource(R.string.auto_install_port)) }
					)
					OutlinedTextField(
						code,
						{ v -> if (v.length <= 6 && v.all(Char::isDigit)) code = v },
						Modifier.fillMaxWidth().onFocusChanged {
							if (it.isFocused) {
								codeFocused = true
							} else if (codeFocused) {
								codeTouched =
									true
							}
						},
						singleLine = true,
						isError = codeError,
						supportingText = if (codeError) {
							{ Text(stringResource(R.string.auto_install_code_error)) }
						} else {
							null
						},
						keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
						keyboardActions = KeyboardActions(onDone = {
							if (valid) {
								submit()
							} else {
								portTouched = true
								codeTouched = true
							}
						}),
						label = { Text(stringResource(R.string.auto_install_code)) }
					)
				}
			}
		)
	}

	PreferenceHeader(stringResource(R.string.auto_install_updates))
	PreferenceRow(Icons.Filled.Info, stringResource(R.string.auto_install_version), summary = version)
	SwitchPreferenceRow(
		Icons.Filled.Science,
		stringResource(R.string.auto_install_prerelease),
		prerelease,
		stringResource(R.string.auto_install_prerelease_summary),
		enabled = !busy
	) {
		prerelease = it
		prefs.prerelease = it
		found.value = emptyList()
		updateNote = null
	}
	val updates = found.collectAsState().value
	if (updates.isEmpty()) {
		PreferenceRow(
			Icons.Filled.SystemUpdate,
			stringResource(R.string.auto_install_check),
			summary = if (checking) stringResource(R.string.auto_install_checking) else updateNote.takeIf { target == null },
			enabled = !busy,
			onClick = {
				task {
					checking = true
					checkForUpdates(context, prefs, force = true)
						.onSuccess {
							found.value = it
							if (it.isEmpty()) updateNote = context.getString(R.string.auto_install_up_to_date)
						}.onFailure { updateNote = failed(it) }
				}
			}
		)
	}
	updates.forEach { rel ->
		InstallRow(
			Icons.Filled.SystemUpdate,
			stringResource(R.string.auto_install_download, rel.name, rel.version),
			rel.packageName,
			null,
			true
		) { Result.success(rel) }
	}

	if (missing.isNotEmpty()) PreferenceHeader(stringResource(R.string.auto_install_apps))
	missing.forEach { app ->
		InstallRow(
			Icons.Filled.InstallMobile,
			stringResource(R.string.auto_install_app, app.name),
			app.packageName,
			stringResource(if (aa) app.summary else R.string.auto_install_app_not_visible),
			aa
		) { findRelease(app, prefs) }
	}
}

private fun appSettings(context: Context) =
	Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

/** Developer options, scrolled to Wireless debugging where supported, not the page left open by a previous step. */
private fun wirelessSettings() = Intent(ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
	.putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
	.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)

/**
 * Only the current step has an action, so none can be skipped. The steps are checked again on return to Fermata.
 * The user can confirm Developer options if Android hides its state.
 */
@RequiresApi(34)
@Composable
private fun WirelessGuide(
	context: Context,
	busy: Boolean,
	onOpen: (Intent) -> Unit,
	onPair: () -> Unit,
	onManual: () -> Unit,
	onInstall: () -> Unit
) {
	val scope = rememberCoroutineScope()
	var devOptions by remember { mutableStateOf(AdbShell.isDeveloperOptionsEnabled(context)) }
	var devConfirmed by rememberSaveable { mutableStateOf(false) }
	var localNet by remember { mutableStateOf(AdbShell.hasLocalNetworkPermission(context)) }
	var wireless by remember { mutableStateOf(AdbShell.isWirelessDebugEnabled(context)) }
	var paired by remember { mutableStateOf(AdbShell.isPaired(context)) }
	var onWifi by remember {
		mutableStateOf(
			runCatching {
				val cm = context.getSystemService(ConnectivityManager::class.java)
				cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
			}.getOrDefault(true)
		)
	}
	var servicePort by remember { mutableStateOf<Int?>(null) }
	var probeNonce by remember { mutableIntStateOf(0) }
	var probing by remember { mutableStateOf(wireless && localNet) }

	// Also after pairing manually or a failed install, which may unpair.
	LifecycleResumeEffect(busy) {
		if (!busy) {
			devOptions = AdbShell.isDeveloperOptionsEnabled(context)
			localNet = AdbShell.hasLocalNetworkPermission(context)
			wireless = AdbShell.isWirelessDebugEnabled(context)
			paired = AdbShell.isPaired(context)
			servicePort = null
			probeNonce++
		}
		onPauseOrDispose {}
	}

	DisposableEffect(Unit) {
		val cm = context.getSystemService(ConnectivityManager::class.java)
		if (cm == null) {
			onDispose {}
		} else {
			val wifiNetworks = HashSet<Network>()
			val cb = object : ConnectivityManager.NetworkCallback() {
				override fun onAvailable(network: Network) {
					wifiNetworks.add(network)
					onWifi = true
				}

				override fun onLost(network: Network) {
					wifiNetworks.remove(network)
					onWifi = wifiNetworks.isNotEmpty()
				}
			}
			val registered = runCatching {
				cm.registerNetworkCallback(
					NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
					cb
				)
			}.isSuccess
			onDispose {
				if (registered) {
					try {
						cm.unregisterNetworkCallback(cb)
					} catch (_: Exception) {}
				}
			}
		}
	}

	// Probe even when Android reports Wireless debugging as off.
	DisposableEffect(localNet, probeNonce) {
		servicePort = null
		if (!localNet) {
			onDispose {}
		} else {
			val mdns = AdbMdns(context, ADB_CONNECT_SERVICE) { port -> servicePort = port }
			mdns.start()
			onDispose { mdns.stop() }
		}
	}

	LaunchedEffect(wireless, localNet, probeNonce, servicePort) {
		if (!wireless || !localNet || servicePort != null) {
			probing = false
		} else {
			probing = true
			delay(5_000L)
			probing = false
		}
	}

	val step = resolveWirelessStep(
		sdk = Build.VERSION.SDK_INT,
		devOptions = devOptions || devConfirmed,
		onWifi = onWifi,
		hasLocalNetworkPermission = localNet,
		wireless = wireless,
		serviceFound = servicePort != null,
		paired = paired
	)

	val devLabel = remember { context.settingsLabel("development_settings_title", R.string.auto_install_dev_options) }
	val wirelessLabel = remember { context.settingsLabel("enable_adb_wireless", R.string.auto_install_wireless) }
	val pairLabel = remember { context.settingsLabel("adb_pair_method_code_title", R.string.auto_install_pair_with_code) }
	val buildLabel = remember {
		if (Build.MANUFACTURER.equals("Xiaomi", true)) {
			context.settingsLabel("os_version", R.string.auto_install_os_version)
		} else {
			context.settingsLabel("build_number", R.string.auto_install_build_number)
		}
	}
	val checking = step == WirelessStep.ENABLE_WIRELESS && probing

	PreferenceHeader(stringResource(R.string.auto_install_guide))
	PreferenceNote(stringResource(R.string.auto_install_guide_text))
	WirelessStep.entries.filter { it != WirelessStep.GRANT_LOCAL_NETWORK || Build.VERSION.SDK_INT >= 37 }
		.forEachIndexed { i, s ->
			val current = s == step
			val done = s < step || (s == WirelessStep.PAIR && paired)
			val loading = current && (busy || checking)
			val stateDesc = stringResource(
				when {
					loading -> R.string.auto_install_checking
					current -> R.string.auto_install_step_current
					done -> R.string.auto_install_step_done
					else -> R.string.auto_install_step_pending
				}
			)
			val title = when (s) {
				WirelessStep.ENABLE_DEV_OPTIONS -> stringResource(R.string.auto_install_step_turn_on, devLabel)
				WirelessStep.GRANT_LOCAL_NETWORK -> stringResource(R.string.auto_install_step_local_network)
				WirelessStep.CONNECT_WIFI -> stringResource(R.string.auto_install_step_wifi)
				WirelessStep.ENABLE_WIRELESS -> stringResource(R.string.auto_install_step_turn_on, wirelessLabel)
				WirelessStep.PAIR -> stringResource(R.string.auto_install_step_pair)
				WirelessStep.READY -> stringResource(R.string.auto_install_step_install)
			}
			PreferenceRow(
				when {
					done -> Icons.Filled.CheckCircle
					current -> Icons.Filled.RadioButtonChecked
					else -> Icons.Filled.RadioButtonUnchecked
				},
				"${i + 1}. $title",
				Modifier.semantics(mergeDescendants = true) {
					stateDescription = stateDesc
					if (current) liveRegion = LiveRegionMode.Polite
				},
				summary = if (!current) {
					null
				} else {
					when (s) {
						WirelessStep.ENABLE_DEV_OPTIONS -> stringResource(R.string.auto_install_guide_dev_options, buildLabel)

						WirelessStep.GRANT_LOCAL_NETWORK -> stringResource(R.string.auto_install_guide_local_network)

						WirelessStep.CONNECT_WIFI -> stringResource(R.string.auto_install_guide_wifi)

						WirelessStep.ENABLE_WIRELESS -> when {
							checking -> stringResource(R.string.auto_install_checking)
							wireless -> stringResource(R.string.auto_install_guide_no_service, wirelessLabel)
							else -> stringResource(R.string.auto_install_guide_wireless, wirelessLabel)
						}

						WirelessStep.PAIR -> stringResource(R.string.auto_install_guide_pair, wirelessLabel, pairLabel)

						WirelessStep.READY -> stringResource(R.string.auto_install_guide_install)
					}
				},
				enabled = current || done,
				trailing = if (loading) {
					{ CircularProgressIndicator(Modifier.size(20.dp).clearAndSetSemantics {}, strokeWidth = 2.dp) }
				} else {
					null
				}
			)
			if (current && !loading) {
				// Aligned with the text of the row.
				FlowRow(Modifier.padding(start = 66.dp, end = 16.dp, bottom = 8.dp), Arrangement.spacedBy(8.dp)) {
					Button({
						when (s) {
							WirelessStep.ENABLE_DEV_OPTIONS -> onOpen(Intent(ACTION_DEVICE_INFO_SETTINGS))

							WirelessStep.GRANT_LOCAL_NETWORK -> scope.launch {
								if (context.requestPermissions(ACCESS_LOCAL_NETWORK)) localNet = true else onOpen(appSettings(context))
							}

							WirelessStep.CONNECT_WIFI -> onOpen(Intent(ACTION_WIFI_SETTINGS))

							WirelessStep.ENABLE_WIRELESS -> onOpen(wirelessSettings())

							WirelessStep.PAIR -> onPair()

							WirelessStep.READY -> onInstall()
						}
					}) {
						Text(
							stringResource(
								when (s) {
									WirelessStep.ENABLE_DEV_OPTIONS -> R.string.auto_install_open_about
									WirelessStep.GRANT_LOCAL_NETWORK -> R.string.auto_install_grant_permission
									WirelessStep.CONNECT_WIFI -> R.string.auto_install_open_wifi
									WirelessStep.ENABLE_WIRELESS -> R.string.auto_install_open_dev
									WirelessStep.PAIR -> R.string.auto_install_start_pairing
									WirelessStep.READY -> R.string.auto_install_install
								}
							)
						)
					}
					if (s == WirelessStep.ENABLE_DEV_OPTIONS) {
						TextButton({ devConfirmed = true }) { Text(stringResource(R.string.auto_install_continue)) }
					} else if (s == WirelessStep.PAIR) {
						TextButton(onManual) { Text(stringResource(R.string.auto_install_manual)) }
					} else if (s == WirelessStep.ENABLE_WIRELESS && wireless) {
						TextButton({ probeNonce++ }) { Text(stringResource(R.string.auto_install_check_again)) }
					}
				}
			}
		}
}

/** Material `system_update`. */
private const val ICON =
	"""<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#FF000000" android:pathData="M17,1.01L7,1c-1.1,0 -2,0.9 -2,2v18c0,1.1 0.9,2 2,2h10c1.1,0 2,-0.9 2,-2V3c0,-1.1 -0.9,-1.99 -2,-1.99zM17,19H7V5h10v14zM16,13h-3V8h-2v5H8l4,4 4,-4z"/></vector>"""
