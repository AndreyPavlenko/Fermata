package me.aap.fermata.auto.addons.nav

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.TurnLeft
import androidx.compose.material.icons.rounded.TurnRight
import androidx.compose.material.icons.rounded.TurnSlightLeft
import androidx.compose.material.icons.rounded.TurnSlightRight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.aap.fermata.core.prefs.PrefStore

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
	fun nearByDistanceOrTime() {
		fun near(meters: Int, seconds: Int) = hint(0).copy(meters = meters, seconds = seconds).isNear(500, 60)
		assertTrue(near(500, 90))
		assertTrue(near(0, -1))
		assertTrue(near(900, 60))
		assertFalse(near(501, 61))
		// Unknown, or no time at the maneuver itself.
		assertFalse(near(-1, -1))
		assertFalse(near(900, 0))
	}

	@Test
	fun reroutingIsNearAndDepartIsNot() {
		assertTrue(NavHint(0, true, 0, 0, null, null).isNear(500, 60))
		// Without a distance until Google Maps has the next maneuver.
		assertFalse(NavHint(0, false, DEPART, 0, null, null, 0, 0).isNear(500, 60))
	}

	@Test
	fun lookDependsOnDistanceAndFullscreen() {
		val prefs =
			NavPrefs(
				object : PrefStore() {
					override fun <T> get(key: String, deserializer: (String) -> T): T? = null

					override fun <T> set(key: String, value: T?, serializer: (T) -> String) = Unit
				}
			)
		val near = hint(0).copy(meters = 300)
		val far = hint(0).copy(meters = 3000)
		assertEquals(NavLook.Card, prefs.look(near, false))
		assertEquals(NavLook.Card, prefs.look(far, false))
		prefs.far = NavLook.Chip
		assertEquals(NavLook.Card, prefs.look(near, false))
		assertEquals(NavLook.Chip, prefs.look(far, false))
		prefs.fullscreen = true
		assertEquals(NavLook.None, prefs.look(near, false))
		assertEquals(NavLook.Card, prefs.look(near, true))
		assertEquals(NavLook.Chip, prefs.look(far, true))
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
