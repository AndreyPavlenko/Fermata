package me.aap.fermata.addons.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.WebAddonSetting
import me.aap.fermata.addons.web.ui.multiChoiceValues
import me.aap.fermata.addons.web.ui.numberOf
import me.aap.fermata.addons.web.ui.parseNumber
import me.aap.fermata.addons.web.ui.sliderSteps

class WebAddonSettingsLogicTest {
	@Test
	fun multiChoiceSkipsNonPrimitiveItems() {
		val v =
			JsonArray(listOf(JsonPrimitive("a"), JsonObject(emptyMap()), JsonArray(emptyList()), JsonNull, JsonPrimitive("b")))
		assertEquals(listOf("a", "b"), multiChoiceValues(v))
	}

	@Test
	fun multiChoiceOfNonArrayIsEmpty() {
		assertEquals(emptyList(), multiChoiceValues(JsonPrimitive("a")))
		assertEquals(emptyList(), multiChoiceValues(null))
	}

	@Test
	fun numbersAreWholeOrDenoised() {
		assertEquals("10", numberOf(10.0).content)
		assertEquals("-3", numberOf(-3.0).content)
		assertEquals("0.3", numberOf(0.1 * 3).content)
		assertEquals("2.5", numberOf(2.5).content)
		assertEquals(JsonPrimitive(1e20), numberOf(1e20))
	}

	@Test
	fun parsesNumbersInBounds() {
		val s = WebAddonSetting("n", "number", "N", min = 1.0)
		assertEquals(JsonPrimitive(5L), s.parseNumber(" 5 "))
		assertEquals(JsonPrimitive(1.5), s.parseNumber("1.5"))
		listOf("", "x", "0", "NaN", "Infinity").forEach { assertNull(s.parseNumber(it), it) }
		assertNull(s.copy(min = null, max = 10.0).parseNumber("11"))
		assertEquals(JsonPrimitive(-7L), s.copy(min = null).parseNumber("-7"))
	}

	@Test
	fun secretIdsAreScopedToTheAddon() {
		assertEquals("addon.my-addon.password", WebAddonManifest(id = "my-addon", api = 1, name = "A").secretId("password"))
	}

	@Test
	fun sliderStepsRejectsDegenerateBounds() {
		assertEquals(10, WebAddonSetting("n", "number", "N", min = 0.0, max = 1.0, step = 0.1).sliderSteps())
		assertNull(WebAddonSetting("n", "number", "N", min = 5.0, max = 5.0, step = 1.0).sliderSteps())
		assertNull(WebAddonSetting("n", "number", "N", min = 10.0, max = 5.0, step = 1.0).sliderSteps())
		assertNull(WebAddonSetting("n", "number", "N", min = 0.0, max = 10.0, step = 0.0).sliderSteps())
		assertNull(WebAddonSetting("n", "number", "N", min = 0.0, max = 10.0, step = -1.0).sliderSteps())
		assertNull(WebAddonSetting("n", "number", "N", min = 0.0, max = 1e9, step = 1.0).sliderSteps())
		assertNull(WebAddonSetting("n", "number", "N", min = Double.NaN, max = 10.0).sliderSteps())
	}
}
