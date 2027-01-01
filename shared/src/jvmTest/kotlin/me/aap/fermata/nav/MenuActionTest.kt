package me.aap.fermata.nav

import kotlin.test.Test
import kotlin.test.assertEquals
import me.aap.fermata.BuildConfig

class MenuActionTest {
	@Test
	fun defaultsInvokeTheirCallbacks() {
		val calls = mutableListOf<String>()
		val callbacks = MenuCallbacks({ calls += "url" }, { calls += "last" }, { calls += "donate" }, { calls += "exit" })
		val menu = menuDefaults(callbacks)
		assertEquals(
			listOfNotNull(
				"play-url",
				"last-played",
				"donate".takeIf {
					BuildConfig.DONATE
				},
				"exit"
			),
			menu.map(MenuAction::id)
		)
		menu.forEach { it.onClick() }
		assertEquals(listOfNotNull("url", "last", "donate".takeIf { BuildConfig.DONATE }, "exit"), calls)
	}
}
