package me.aap.fermata.nav

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class HandleBackTest {
	@Test
	fun latestHandlerRunsFirstAndStopsAtConsume() = runComposeUiTest {
		val handlers = BackHandlers()
		val log = mutableListOf<String>()
		var showTop by mutableStateOf(true)
		setContent {
			CompositionLocalProvider(LocalBackHandlers provides handlers) {
				HandleBack {
					log += "bottom"
					false
				}
				if (showTop) {
					HandleBack {
						log += "top"
						true
					}
				}
			}
		}
		waitForIdle()
		assertTrue(handlers.handle(), "top handler consumes back")
		assertEquals(listOf("top"), log, "bottom must not run after top consumed")
	}

	@Test
	fun removedHandlerNoLongerRuns() = runComposeUiTest {
		val handlers = BackHandlers()
		val log = mutableListOf<String>()
		var showTop by mutableStateOf(true)
		setContent {
			CompositionLocalProvider(LocalBackHandlers provides handlers) {
				HandleBack {
					log += "bottom"
					false
				}
				if (showTop) {
					HandleBack {
						log += "top"
						true
					}
				}
			}
		}
		waitForIdle()
		showTop = false
		waitForIdle()
		assertFalse(handlers.handle(), "no handler consumes back")
		assertEquals(listOf("bottom"), log, "disposed handler must not run")
	}
}
