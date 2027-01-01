package me.aap.fermata.core.service

import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.service_tts
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.test.installTestPlatform

class ServicesTest {
	private val type = ServiceType<String>("test", Res.string.service_tts)

	@BeforeTest
	fun setUp() = installTestPlatform()

	@Test
	fun prefersChosenProviderElseFirst() {
		assertNull(Services.get(type))
		val a = Services.register(type, ServiceProvider("a", "A") { "a" })
		val b = Services.register(type, ServiceProvider("b", "B") { "b" })
		assertEquals("a", Services.get(type))
		appPrefs.set(type.preferred.key, "b") { it }
		assertEquals("b", Services.get(type))
		appPrefs.set(type.preferred.key, "missing") { it }
		assertEquals("a", Services.get(type))
		a.close()
		assertEquals("b", Services.get(type))
		b.close()
		assertNull(Services.get(type))
		assertEquals(listOf(type), Services.types.value.filter { it === type })
	}
}
