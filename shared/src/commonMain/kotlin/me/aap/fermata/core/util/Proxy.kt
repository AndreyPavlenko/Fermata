package me.aap.fermata.core.util

import me.aap.fermata.core.prefs.Level
import me.aap.fermata.core.prefs.global
import me.aap.fermata.core.prefs.setting

val ProxyEnabled = setting("proxyEnabled", false, Level.Global)
val ProxyHost = setting("proxyHost", "", Level.Global)
val ProxyPort = setting("proxyPort", 0, Level.Global)

private val hostRegex = Regex("[A-Za-z0-9._-]+")

// shortcut: IPv6 literals are rejected. Upgrade path: accept and bracket them here, and pass the bare address to http.proxyHost.
fun proxyUrl(host: String, port: Int): String? =
	if (host.matches(hostRegex) && port in 1..65535) "http://$host:$port" else null

/** Read once, as a changed setting applies after a restart. */
val activeProxyUrl: String? by lazy {
	if (!ProxyEnabled.global) {
		null
	} else {
		val host = ProxyHost.global
		val port = ProxyPort.global
		proxyUrl(host, port).also { if (it == null) Log.w { "Ignoring invalid proxy: $host:$port" } }
	}
}
