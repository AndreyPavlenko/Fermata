package me.aap.fermata.auto.addons.nav

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.TurnLeft
import androidx.compose.material.icons.rounded.TurnRight
import androidx.compose.material.icons.rounded.TurnSlightLeft
import androidx.compose.material.icons.rounded.TurnSlightRight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class NavAddonTest {
	private fun hint(age: Long) = NavHint(age, false, 7, 0, "300 m", "Main St")

	@Test
	fun hintExpires() = runBlocking {
		val h = hint(MAX_AGE - 50)
		assertEquals(listOf(null, h, null), flowOf(h).expiring().toList())
	}

	@Test
	fun staleHintIsNotShown() = runBlocking {
		assertEquals(listOf(null, null), flowOf(hint(MAX_AGE)).expiring().toList())
	}

	@Test
	fun repeatedHintDoesNotExpire() = runBlocking {
		val h = hint(MAX_AGE - 500)
		val repeated =
			flow {
				repeat(3) {
					emit(h)
					delay(250)
				}
				emit(null)
			}
		assertEquals(listOf(null, h, h, h, null), repeated.expiring().toList())
	}

	@Test
	fun maneuverIcons() {
		assertEquals(Icons.Rounded.TurnLeft, maneuverIcon(7))
		assertEquals(Icons.Rounded.TurnRight, maneuverIcon(8))
		assertEquals(Icons.Rounded.TurnSlightLeft, maneuverIcon(23))
		assertEquals(Icons.Rounded.TurnSlightRight, maneuverIcon(24))
		// Only unknown has no icon of its own.
		assertEquals(listOf(0), (0..42).filter { maneuverIcon(it) == Icons.Rounded.Navigation })
		assertEquals(Icons.Rounded.Navigation, maneuverIcon(99))
	}
}
