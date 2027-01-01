package me.aap.fermata.auto.addons.speedcam

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlertEngineTest {
	// 556 m to the north, limit 50.
	private val db = CamDb.Builder().apply { add(0.005, 0.0, CamType.Fixed, limit = 50) }.build(0)
	private val all = 1 shl CamType.Fixed.ordinal

	// North at 72 km/h.
	private fun AlertEngine.at(range: Int, tolerance: Int) = update(db, all, range, tolerance, 0.0, 0.0, 0f, 20f)

	@Test
	fun range() {
		val e = AlertEngine()
		assertNull(e.at(500, 0))
		val a = assertNotNull(e.at(600, 0))
		assertEquals(556, a.distance)
		// Kept within the margin, as the same alert.
		assertEquals(a.id, e.at(500, 0)?.id)
		assertNull(e.at(450, 0))
	}

	@Test
	fun tolerance() {
		assertTrue(AlertEngine().at(600, 21)!!.over)
		assertFalse(AlertEngine().at(600, 22)!!.over)
	}
}
