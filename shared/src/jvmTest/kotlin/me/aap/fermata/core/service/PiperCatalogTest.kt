package me.aap.fermata.core.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PiperCatalogTest {
	private val cat =
		listOf("de_DE", "en_GB", "en_US", "pt_BR", "pt_PT").let { langs ->
			PiperCatalog(
				langs.map { PiperVoice("$it-v-low", it, "v", "low", files = emptyList()) },
				langs.associateWith { "$it-v-low" }
			)
		}

	@Test
	fun resolve() {
		assertEquals("de_DE", cat.resolve("de-DE", "en-US"))
		assertEquals("en_GB", cat.resolve("en", "en-GB"))
		assertEquals("en_US", cat.resolve("en", "en-US"))
		assertEquals("en_GB", cat.resolve("en", "de-AT"))
		assertEquals("pt_BR", cat.resolve("pt-BR", "pt-PT"))
		assertEquals("pt_PT", cat.resolve("pt-PT", "pt-BR"))
		assertEquals("pt_PT", cat.resolve("pt_PT", "en-US"))
		assertEquals("pt_BR", cat.resolve(null, "pt-BR"))
		assertEquals(TtsException.LANG_NOT_SUPPORTED, assertFailsWith<TtsException> { cat.resolve("fr-FR", "fr-FR") }.code)
	}
}
