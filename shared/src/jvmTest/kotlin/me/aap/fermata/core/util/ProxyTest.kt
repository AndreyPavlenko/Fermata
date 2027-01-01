package me.aap.fermata.core.util

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import me.aap.fermata.test.installTestPlatform

class ProxyTest {
	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun acceptsHostnamesAndAddresses() {
		assertEquals("http://proxy.example-1.com:8080", proxyUrl("proxy.example-1.com", 8080))
		assertEquals("http://10.0.0.1:1", proxyUrl("10.0.0.1", 1))
		assertEquals("http://proxy:65535", proxyUrl("proxy", 65535))
	}

	@Test
	fun rejectsInvalidHosts() {
		listOf("", " ", "http://proxy", "pro xy", "proxy ", "proxy:80", "proxy/path", "user@proxy", "a\\b")
			.forEach { assertNull(proxyUrl(it, 8080), it) }
	}

	@Test
	fun rejectsPortsOutOfRange() {
		listOf(-1, 0, 65536).forEach { assertNull(proxyUrl("proxy", it), "$it") }
	}
}
