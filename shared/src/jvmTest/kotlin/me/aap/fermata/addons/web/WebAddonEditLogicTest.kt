package me.aap.fermata.addons.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.WebAddonSite
import me.aap.fermata.addons.web.data.isValidAddonId
import me.aap.fermata.addons.web.data.parseManifest
import me.aap.fermata.addons.web.ui.siteOf
import me.aap.fermata.addons.web.ui.slug

class WebAddonEditLogicTest {
	@Test
	fun slugOfLatinName() {
		assertEquals("my-addon-2", slug("  My Addon 2! "))
		assertEquals("fast", slug("2 Fast"))
		assertTrue(isValidAddonId(slug("A".repeat(70) + " b")))
	}

	@Test
	fun slugOfNonLatinNameIsBlank() {
		assertEquals("", slug("Фермата"))
		assertFalse(isValidAddonId(slug("Фермата")))
	}

	@Test
	fun validIds() {
		assertTrue(isValidAddonId("my-addon"))
		assertTrue(isValidAddonId("a1"))
	}

	@Test
	fun invalidIds() {
		listOf("", "../evil", "a/b", ".hidden", "аддон", "me.aap.addon", "addon_1", "1addon", "-a", "a-", "My").forEach {
			assertFalse(isValidAddonId(it), it)
		}
	}

	@Test
	fun siteOfEntry() {
		assertEquals(
			WebAddonSite("https://WWW.Example.com/a", listOf("www.example.com")),
			siteOf(" https://WWW.Example.com/a ", "")
		)
		assertEquals(
			WebAddonSite("https://example.com/", listOf("example.com", "*.example.com")),
			siteOf("https://example.com/", " example.com \n\n*.example.com\n")
		)
	}

	@Test
	fun siteRoundTrips() {
		val m = WebAddonManifest(id = "my", api = 1, name = "My", site = siteOf("https://example.com:8443/", ""))
		assertEquals(listOf("example.com:8443"), m.site?.origins)
		assertEquals(m, parseManifest(Json.encodeToString(m)))
		assertFalse(parseManifest(Json.encodeToString(m)).inOrigins("https://example.com/"))
	}
}
