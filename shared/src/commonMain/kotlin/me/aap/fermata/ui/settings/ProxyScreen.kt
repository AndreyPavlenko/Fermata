package me.aap.fermata.ui.settings

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.settings_network
import fermata.shared.generated.resources.settings_proxy
import fermata.shared.generated.resources.settings_proxy_host
import fermata.shared.generated.resources.settings_proxy_port
import fermata.shared.generated.resources.settings_proxy_restart
import me.aap.fermata.core.util.ProxyEnabled
import me.aap.fermata.core.util.ProxyHost
import me.aap.fermata.core.util.ProxyPort
import me.aap.fermata.core.util.proxyUrl
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.ui.component.PreferenceNote
import me.aap.fermata.ui.component.PreferenceScreen
import me.aap.fermata.ui.component.SettingSwitch
import me.aap.fermata.ui.component.TextPreferenceRow
import org.jetbrains.compose.resources.stringResource

@Composable
fun ProxyScreen(onNavigateBack: () -> Unit) {
	var host by remember { mutableStateOf(MediaPrefs[null, ProxyHost]) }
	var port by remember { mutableStateOf(MediaPrefs[null, ProxyPort].takeIf { it != 0 }?.toString().orEmpty()) }
	val invalid = MediaPrefs[null, ProxyEnabled] && proxyUrl(host, port.toIntOrNull() ?: 0) == null

	// A valid host/port pair or both fields cleared is persisted; other invalid input stays in the fields
	fun persist() {
		val p = port.toIntOrNull() ?: 0
		if (proxyUrl(host, p) == null && !(host.isBlank() && port.isBlank())) return
		MediaPrefs.set(null, ProxyHost, host)
		MediaPrefs.set(null, ProxyPort, p)
	}
	PreferenceScreen(stringResource(Res.string.settings_network), onNavigateBack) {
		SettingSwitch(ProxyEnabled, null, Icons.Filled.VpnLock, stringResource(Res.string.settings_proxy))
		TextPreferenceRow(Icons.Filled.Dns, stringResource(Res.string.settings_proxy_host), host, {
			host = it.trim()
			persist()
		}, isError = invalid)
		TextPreferenceRow(
			Icons.Filled.Lan,
			stringResource(Res.string.settings_proxy_port),
			port,
			{ v ->
				if (v.length <= 5 && v.all(Char::isDigit)) {
					port = v
					persist()
				}
			},
			isError = invalid,
			keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
		)
		PreferenceNote(stringResource(Res.string.settings_proxy_restart))
	}
}
