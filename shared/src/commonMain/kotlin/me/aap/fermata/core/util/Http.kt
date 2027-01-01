package me.aap.fermata.core.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.http

internal val http by lazy {
	HttpClient(CIO) {
		// shortcut: LAN playlist URLs also go through the proxy. Upgrade path: a selector-based engine.
		activeProxyUrl?.let { url -> engine { proxy = ProxyBuilder.http(url) } }
	}
}
