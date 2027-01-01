package me.aap.fermata.auto.addons.speedcam

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** [limit] and [speed] in km/h, [limit] 0 if unknown; [distance] in metres. [id] changes on each activation. */
data class Alert(val type: CamType, val limit: Int, val distance: Int, val speed: Int, val id: Int, val over: Boolean)

/** Not thread-safe: one per location stream. Allocates nothing per fix but the returned [Alert]. */
class AlertEngine {
	private var db: CamDb? = null
	private var cam = -1
	private var seq = 0

	/**
	 * [types]: bit mask of the enabled [CamType.ordinal]s; [range]: alert distance in metres; [tolerance]: km/h above
	 * the limit before [Alert.over]; [bearing]: degrees, NaN if unknown, ignored below 2 m/s; [speed]: m/s.
	 * Null without an active camera.
	 */
	fun update(
		db: CamDb,
		types: Int,
		range: Int,
		tolerance: Int,
		lat: Double,
		lon: Double,
		bearing: Float,
		speed: Float
	): Alert? {
		val y = (lat * 1e6).roundToInt()
		val x = (lon * 1e6).roundToInt()
		val k = cos(Math.toRadians(lat)).coerceAtLeast(0.01)
		if (db !== this.db) {
			val old = this.db
			val c = cam
			this.db = db
			cam = -1
			// The same camera in the new db keeps the alert: no new id, no new announcement.
			if (c >= 0) {
				val cy = old!!.lat[c]
				for (i in db.lower(cy - CamDb.NEAR) until db.size) {
					if (db.lat[i] > cy + CamDb.NEAR) break
					if (CamDb.same(cy, old.lon[c], old.meta[c], db.lat[i], db.lon[i], db.meta[i], k)) {
						cam = i
						break
					}
				}
			}
		}
		val kmh = (speed * 3.6f).roundToInt()
		// The bearing is noise near standstill.
		val heading = if (speed < MIN_SPEED) Double.NaN else bearing.toDouble()

		val radius = range.toDouble()
		// Active until passed (behind), out of range or disabled; a stationary fix keeps it. The margin: GPS jitter at
		// the range must not reactivate it, repeating the announcement.
		if (cam >= 0) {
			val keep =
				measure(db, cam, y, x, k) { d, to ->
					if (d <= radius + MARGIN && (types and (1 shl (db.meta[cam] and 0xF))) != 0 &&
						(heading.isNaN() || diff(heading, to) <= 90)
					) {
						d
					} else {
						-1.0
					}
				}
			if (keep >= 0) return alert(db, cam, keep, kmh, tolerance)
			cam = -1
		}
		if (heading.isNaN()) return null

		val r = (radius / M_PER_E6).toInt()
		val rx = (r / k).toInt()
		var best = -1
		var min = radius
		// shortcut: no wrap at the 180th meridian.
		for (i in db.lower(y - r) until db.size) {
			if (db.lat[i] > y + r) break
			if (abs(db.lon[i] - x) > rx || (types and (1 shl (db.meta[i] and 0xF))) == 0) continue
			val b = db.bearing(i)
			if (b >= 0 && diff(heading, b.toDouble()) > ANGLE) continue
			val d = measure(db, i, y, x, k) { d, to -> if (diff(heading, to) <= ANGLE) d else Double.MAX_VALUE }
			if (d <= min) {
				min = d
				best = i
			}
		}
		if (best < 0) return null
		cam = best
		++seq
		return alert(db, best, min, kmh, tolerance)
	}

	private fun alert(db: CamDb, i: Int, d: Double, kmh: Int, tolerance: Int) =
		db.limit(i).let { Alert(db.type(i), it, d.roundToInt(), kmh, seq, it > 0 && kmh > it + tolerance) }

	/** [block] gets the distance in metres and the bearing to camera [i] in degrees. */
	private inline fun <R> measure(db: CamDb, i: Int, y: Int, x: Int, k: Double, block: (Double, Double) -> R): R {
		val dy = (db.lat[i] - y).toDouble()
		val dx = (db.lon[i] - x) * k
		return block(sqrt(dx * dx + dy * dy) * M_PER_E6, Math.toDegrees(atan2(dx, dy)))
	}

	private fun diff(a: Double, b: Double) = abs(((a - b) % 360 + 540) % 360 - 180)

	private companion object {
		const val MARGIN = 100.0
		const val ANGLE = 30.0
		const val MIN_SPEED = 2f

		/** Metres per 1e-6 degree of latitude. */
		const val M_PER_E6 = 0.111195
	}
}
