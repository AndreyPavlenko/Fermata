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
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.aap.fermata.R
import me.aap.fermata.auto.install.adb.ADB_CONNECT_SERVICE
import me.aap.fermata.auto.install.adb.AdbMdns
import me.aap.fermata.auto.install.adb.AdbPairingService
import me.aap.fermata.auto.install.adb.AdbShell
import me.aap.fermata.services.requestPermissions
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.PreferenceHeader
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceRow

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
internal fun WirelessGuide(installs: Installs, header: String, text: String?, onInstall: () -> Unit) {
	val context = installs.context
	val scope = rememberCoroutineScope()

	fun open(intent: Intent) {
		runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
			.onFailure { installs.fail(REINSTALL, it) }
	}

	fun pair() = installs.task(REINSTALL) {
		if (context.requestPermissions(POST_NOTIFICATIONS)) {
			AdbPairingService.start(context)
			open(wirelessSettings())
		} else {
			open(appSettings(context))
			installs.message = context.getString(R.string.auto_install_permission_denied)
		}
	}

	var manual by remember { mutableStateOf(false) }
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
	LifecycleResumeEffect(installs.busy) {
		if (!installs.busy) {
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

	PreferenceHeader(header)
	installs.message(REINSTALL)?.let { PreferenceNote(it, true) }
	text?.let { PreferenceNote(it) }
	PreferenceNote(stringResource(R.string.auto_install_guide_text))
	WirelessStep.entries.filter { it != WirelessStep.GRANT_LOCAL_NETWORK || Build.VERSION.SDK_INT >= 37 }
		.forEachIndexed { i, s ->
			val current = s == step
			val done = s < step || (s == WirelessStep.PAIR && paired)
			val loading = current && (installs.busy || checking)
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
							WirelessStep.ENABLE_DEV_OPTIONS -> open(Intent(ACTION_DEVICE_INFO_SETTINGS))

							WirelessStep.GRANT_LOCAL_NETWORK -> scope.launch {
								if (context.requestPermissions(ACCESS_LOCAL_NETWORK)) localNet = true else open(appSettings(context))
							}

							WirelessStep.CONNECT_WIFI -> open(Intent(ACTION_WIFI_SETTINGS))

							WirelessStep.ENABLE_WIRELESS -> open(wirelessSettings())

							WirelessStep.PAIR -> pair()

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
						TextButton({ manual = true }) { Text(stringResource(R.string.auto_install_manual)) }
					} else if (s == WirelessStep.ENABLE_WIRELESS && wireless) {
						TextButton({ probeNonce++ }) { Text(stringResource(R.string.auto_install_check_again)) }
					}
				}
			}
		}
	if (manual) ManualPairing(installs) { manual = false }
}

@RequiresApi(34)
@Composable
private fun ManualPairing(installs: Installs, onClose: () -> Unit) {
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
	val submit = {
		if (p != null && code.length == 6) {
			onClose()
			installs.task(REINSTALL) { AdbShell.pair(installs.context, p, code).onFailure { installs.fail(REINSTALL, it) } }
		}
	}
	AlertDialog(
		onClose,
		{ TextButton(submit, enabled = valid) { Text(stringResource(R.string.auto_install_pair_ok)) } },
		{ TextButton(onClose) { Text(stringResource(R.string.adb_cancel)) } },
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
							portTouched = true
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
							codeTouched = true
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
