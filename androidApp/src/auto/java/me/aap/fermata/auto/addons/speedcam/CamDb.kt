package me.aap.fermata.auto.addons.speedcam

import java.io.IOException
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import okio.BufferedSink
import okio.BufferedSource

/** Max 16 entries: packed in 4 bits. Names are persisted in the prefs. */
enum class CamType {
	Fixed,
	Mobile,
	RedLight,
	Section,
	Tunnel,
	RailCrossing,
	Roadworks,
	DangerZone,
	Other
	;

	companion object {
		// First match wins: "Radar Fixe FR Passage Niveau" is a rail crossing, "Radar Fixe FR Covoiturage" a carpool lane.
		private val keys =
			listOf(
				"troncon" to Section,
				"tronçon" to Section,
				"feu rouge" to RedLight,
				"passage niveau" to RailCrossing,
				"tunnel" to Tunnel,
				"chantier" to Roadworks,
				"zone de danger" to DangerZone,
				"mobile" to Mobile,
				"covoiturage" to Other,
				"poid" to Other,
				"radar" to Fixed
			)

		/**
		 * Of a Lufop name, e.g. `DE Radar Feu Rouge DE` or `Radar Fixe FR 30`; a plain `Radar BG 50` is a fixed one.
		 * Null for a section end (`Radar Troncon Fin`), which is no camera to alert of.
		 */
		fun parse(name: String) = if (name.contains("troncon fin", true) || name.contains("tronçon fin", true)) {
			null
		} else {
			keys.firstOrNull { name.contains(it.first, true) }?.second ?: Other
		}
	}
}

/** Immutable, sorted by latitude; coordinates in degrees * 1e6. Any thread may read it. */
class CamDb private constructor(
	internal val lat: IntArray,
	internal val lon: IntArray,
	/** [CamType.ordinal] | limit km/h << 4 | (required bearing + 1, 0 if any) << 12. */
	internal val meta: IntArray,
	/** Import or download time, epoch ms. */
	val time: Long
) {
	val size get() = lat.size

	fun type(i: Int) = CamType.entries[meta[i] and 0xF]

	/** Km/h, 0 if unknown. */
	fun limit(i: Int) = (meta[i] shr 4) and 0xFF

	/** Degrees of the travel direction the camera checks, -1 if any. */
	fun bearing(i: Int) = (meta[i] shr 12) - 1

	/** The first index with a latitude >= [lat]. */
	internal fun lower(lat: Int): Int {
		var lo = 0
		var hi = size
		while (lo < hi) {
			val m = (lo + hi) ushr 1
			if (this.lat[m] < lat) lo = m + 1 else hi = m
		}
		return lo
	}

	fun write(sink: BufferedSink) {
		sink
			.writeInt(MAGIC)
			.writeInt(VERSION)
			.writeLong(time)
			.writeInt(size)
		arrayOf(lat, lon, meta).forEach { a -> a.forEach(sink::writeInt) }
	}

	companion object {
		private const val MAGIC = 0x53434442 // SCDB
		private const val VERSION = 1
		private const val MAX_CAMS = 2_000_000
		private const val MAX_BYTES = 256L shl 20
		private const val MAX_LINE = 512
		private const val LIMIT = 0xFF0
		private val LIMITS = 5..250

		/** About 30 m, in 1e-6 degrees of latitude. */
		internal const val NEAR = 270

		/** Whether the cameras are the same one: same type, within [NEAR], not opposite bearings. [k]: cos of the latitude. */
		internal fun same(lat1: Int, lon1: Int, meta1: Int, lat2: Int, lon2: Int, meta2: Int, k: Double): Boolean {
			if ((meta1 xor meta2) and 0xF != 0) return false
			val dy = (lat1 - lat2).toDouble()
			val dx = (lon1 - lon2) * k
			if (dx * dx + dy * dy > NEAR * NEAR) return false
			val b1 = meta1 ushr 12
			val b2 = meta2 ushr 12
			return b1 == 0 || b2 == 0 || abs((b1 - b2 + 540) % 360 - 180) < 90
		}

		/**
		 * Sorted by latitude, the latest [time]. Drops the [same] cameras; the kept one takes the limit and the bearing of the
		 * dropped one, when unknown. A single non-empty input is returned as is.
		 */
		fun merge(dbs: List<CamDb>): CamDb {
			val src = dbs.filter { it.size > 0 }
			if (src.size == 1) return src[0]
			val n = src.sumOf { it.size }
			val lat = IntArray(n)
			val lon = IntArray(n)
			val meta = IntArray(n)
			val pos = IntArray(src.size)
			var size = 0
			// k-way merge; the duplicates are among the last outputs, within NEAR of latitude.
			next@ while (true) {
				var s = -1
				for (i in src.indices) if (pos[i] < src[i].size && (s < 0 || src[i].lat[pos[i]] < src[s].lat[pos[s]])) s = i
				if (s < 0) break
				val d = src[s]
				val i = pos[s]++
				val y = d.lat[i]
				val x = d.lon[i]
				val m = d.meta[i]
				val k = cos(Math.toRadians(y * 1e-6))
				var j = size
				while (--j >= 0 && lat[j] >= y - NEAR) {
					if (same(lat[j], lon[j], meta[j], y, x, m, k)) {
						var t = meta[j]
						if (t and LIMIT == 0) t = t or (m and LIMIT)
						if (t ushr 12 == 0) t = t or (m and 0xFFF.inv())
						meta[j] = t
						continue@next
					}
				}
				lat[size] = y
				lon[size] = x
				meta[size++] = m
			}
			return CamDb(lat.copyOf(size), lon.copyOf(size), meta.copyOf(size), dbs.maxOfOrNull { it.time } ?: 0)
		}

		fun read(src: BufferedSource): CamDb {
			if (src.readInt() != MAGIC || src.readInt() != VERSION) throw IOException("Unsupported speed camera db")
			val time = src.readLong()
			val n = src.readInt()
			if (n !in 0..MAX_CAMS) throw IOException("Corrupted speed camera db")
			val lat = IntArray(n) { src.readInt() }
			val lon = IntArray(n) { src.readInt() }
			val meta = IntArray(n) { src.readInt() }
			// The query relies on the order, the accessors on the packing.
			if ((0..<n).any {
					(it > 0 && lat[it] < lat[it - 1]) || abs(lat[it]) > 90_000_000 || abs(lon[it]) > 180_000_000 ||
						(meta[it] and 0xF) >= CamType.entries.size || (meta[it] ushr 12) > 360
				}
			) {
				throw IOException("Corrupted speed camera db")
			}
			return CamDb(lat, lon, meta, time)
		}
	}

	/** Not thread-safe. Input is untrusted: invalid points are skipped, the size is capped. */
	class Builder {
		private var lat = IntArray(4096)
		private var lon = IntArray(4096)
		private var meta = IntArray(4096)
		private var size = 0
		private var bytes = 0L

		/** [bearing]: required travel direction in degrees, -1 if any. [limit]: km/h, 0 if unknown. */
		fun add(lat: Double, lon: Double, type: CamType, bearing: Int = -1, limit: Int = 0) {
			if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return
			if (size == MAX_CAMS) throw IOException("Too many speed cameras")
			if (size == this.lat.size) {
				val n = (size * 2).coerceAtMost(MAX_CAMS)
				this.lat = this.lat.copyOf(n)
				this.lon = this.lon.copyOf(n)
				meta = meta.copyOf(n)
			}
			this.lat[size] = (lat * 1e6).roundToInt()
			this.lon[size] = (lon * 1e6).roundToInt()
			meta[size++] =
				type.ordinal or ((if (limit in LIMITS) limit else 0) shl 4) or ((if (bearing in 0..359) bearing + 1 else 0) shl 12)
		}

		/** Of a Lufop [name], see [CamType.parse]. [limit]: explicit one, else the trailing number of [name]. */
		fun add(lat: Double, lon: Double, name: String, bearing: Int = -1, limit: Int = 0) {
			val s = name.trimEnd()
			add(
				lat,
				lon,
				CamType.parse(s) ?: return,
				bearing,
				if (limit in
					LIMITS
				) {
					limit
				} else {
					// A separate token: a road number, as in `A7`, is no limit. Limits are multiples of 5.
					s.substringAfterLast(' ').toIntOrNull()?.takeIf { it % 5 == 0 } ?: 0
				}
			)
		}

		/** Lufop ASC lines: `lon, lat, "name"`. Malformed and over-long lines are skipped. */
		fun addAsc(input: InputStream) {
			val buf = ByteArray(8192)
			val line = ByteArray(MAX_LINE)
			var n = 0
			var skip = false
			val flush = {
				if (!skip) {
					val s = String(line, 0, n, Charsets.UTF_8)
					val c1 = s.indexOf(',')
					val c2 = s.indexOf(',', c1 + 1)
					if (c1 > 0 && c2 > 0) {
						val x = s.substring(0, c1).trim().toDoubleOrNull()
						val y = s.substring(c1 + 1, c2).trim().toDoubleOrNull()
						if (x != null && y != null) add(y, x, s.substring(c2 + 1).trim().removeSurrounding("\""))
					}
				}
				n = 0
				skip = false
			}
			while (true) {
				val r = input.read(buf)
				if (r < 0) break
				bytes += r
				if (bytes > MAX_BYTES) throw IOException("Speed camera data is too large")
				for (i in 0 until r) {
					when (val b = buf[i]) {
						'\n'.code.toByte() -> flush()
						else -> if (n < MAX_LINE) line[n++] = b else skip = true
					}
				}
			}
			flush()
		}

		fun build(time: Long): CamDb {
			val order = LongArray(size) { (lat[it].toLong() shl 32) or it.toLong() }.apply { sort() }
			return CamDb(
				IntArray(size) { lat[order[it].toInt()] },
				IntArray(size) { lon[order[it].toInt()] },
				IntArray(size) { meta[order[it].toInt()] },
				time
			)
		}
	}
}
