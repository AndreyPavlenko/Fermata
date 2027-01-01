package me.aap.fermata.app

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class DockModeTest {
	@Test
	fun modes() {
		assertEquals(DockMode.Hidden, dockMode(400.dp, 800.dp, false, true))
		assertEquals(DockMode.Bar, dockMode(400.dp, 800.dp, true, false))
		assertEquals(DockMode.Bottom, dockMode(400.dp, 456.dp, true, true))
		assertEquals(DockMode.Bar, dockMode(400.dp, 455.dp, true, true))
		assertEquals(DockMode.End, dockMode(680.dp, 400.dp, true, true))
		assertEquals(DockMode.Bar, dockMode(679.dp, 400.dp, true, true))
		assertEquals(DockMode.Bar, dockMode(1280.dp, 480.dp, true, false))
	}
}
