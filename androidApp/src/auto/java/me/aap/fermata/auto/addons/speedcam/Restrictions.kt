package me.aap.fermata.auto.addons.speedcam

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.core.model.writeAtomically
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log
import okio.Buffer
import okio.Path
import okio.Source
import okio.buffer
import okio.source

/** Territories where camera alerts are prohibited. Main thread only, unless noted. */
class Restrictions(private val ctx: AddonContext) {
	sealed interface State {
		/** No zones yet: everything is restricted. */
		data object Loading : State

		/** [user]: from the user file, else from OpenStreetMap. [time]: of the file or download, epoch ms. */
		data class Ready(val user: Boolean, val time: Long) : State

		/** No zones and the download failed: everything is restricted. */
		data class Error(val message: String) : State
	}

	private val lock = Mutex()
	private val fs = getPlatform().fileSystem
	private val dir = getPlatform().configDirPath / "addons"
	private val cacheFile = dir / "speedcam-zones.json"
	private val userFile = dir / "speedcam-zones-user.json"
	private val _state = MutableStateFlow<State>(State.Loading)
	private var osm: Zones? = null
	private var usr: Zones? = null
	private var job: Job? = null
	private var tracking = false

	@Volatile
	private var zones: Zones? = null

	val state: StateFlow<State> = _state.asStateFlow()

	private val init =
		ctx.launch(Dispatchers.Main) {
			lock.withLock {
				val (u, o) = withContext(Dispatchers.IO) { load(userFile, null) to load(cacheFile, IDS) }
				usr = u
				osm = o
				update()
			}
		}

	/** Main thread. Downloads and refreshes the OpenStreetMap zones while on. */
	fun track(on: Boolean) {
		tracking = on
		// Restarted on each start: resets the retry delay.
		job?.cancel()
		sync()
	}

	/** True unless the zones are known and none holds the point. Any thread, no allocation. */
	fun restricted(lat: Double, lon: Double): Boolean {
		val z = zones ?: return true
		val lats = z.lats
		val lons = z.lons
		val box = z.box
		for (p in 0 until z.polys.size - 1) {
			val b = p * 4
			if (lat < box[b] || lat > box[b + 1] || lon < box[b + 2] || lon > box[b + 3]) continue
			// Even-odd over all rings: holes cancel out.
			var inside = false
			for (r in z.polys[p] until z.polys[p + 1]) {
				val end = z.rings[r + 1]
				var j = end - 1
				for (i in z.rings[r] until end) {
					if ((lats[i] > lat) != (lats[j] > lat) &&
						lon < (lons[j] - lons[i]) * (lat - lats[i]) / (lats[j] - lats[i]) + lons[i]
					) {
						inside = !inside
					}
					j = i
				}
			}
			if (inside) return true
		}
		return false
	}

	/** Installs a user GeoJSON file, which replaces the OpenStreetMap data. Throws on an invalid file, keeping the current zones. */
	suspend fun import(path: Path) = lock.withLock {
		val z =
			withContext(Dispatchers.IO) {
				val b = bytes(fs.source(path))
				val z = parse(b, System.currentTimeMillis(), null)
				fs.createDirectories(dir)
				writeAtomically(userFile) { it.writeAll(b) }
				z
			}
		job?.cancel()
		usr = z
		update()
	}

	/** Removes the user file: back to the OpenStreetMap data. */
	suspend fun clear() = lock.withLock {
		withContext(Dispatchers.IO) { fs.delete(userFile) }
		usr = null
		update()
		sync()
	}

	private fun update() {
		val z = usr ?: osm
		zones = z
		_state.value = if (z == null) State.Loading else State.Ready(usr != null, z.time)
	}

	/**
	 * While tracking and the user file is not in use: downloads when the data is missing or older than [MAX_AGE],
	 * retrying after [AreaCamProvider.RETRY], doubled per consecutive failure up to [AreaCamProvider.MAX_RETRY].
	 */
	private fun sync() {
		if (!tracking || usr != null || job?.isActive == true) return
		job =
			ctx.launch(Dispatchers.Main) {
				init.join()
				var retry = AreaCamProvider.RETRY
				while (true) {
					delay((osm?.time ?: 0) + MAX_AGE - System.currentTimeMillis())
					try {
						osm =
							withContext(Dispatchers.IO) {
								val b = http(URL) { bytes(it.source()) }
								val z = parse(b, System.currentTimeMillis(), IDS)
								fs.createDirectories(dir)
								writeAtomically(cacheFile) { it.writeAll(b) }
								z
							}
						update()
						retry = AreaCamProvider.RETRY
					} catch (e: Exception) {
						if (e is CancellationException) throw e
						Log.e(e) { "Failed to download restricted zones" }
						if (zones == null) _state.value = State.Error(e.message ?: e.toString())
						delay(retry)
						retry = minOf(retry * 2, AreaCamProvider.MAX_RETRY)
					}
				}
			}
	}

	/** Null if missing or invalid. */
	private fun load(p: Path, ids: LongArray?) = try {
		if (fs.exists(p)) parse(bytes(fs.source(p)), fs.metadata(p).lastModifiedAtMillis ?: 0, ids) else null
	} catch (e: Exception) {
		Log.e(e) { "Failed to load restricted zones from $p" }
		null
	}

	private fun bytes(s: Source) = s.buffer().use {
		if (it.request(MAX_SIZE + 1)) throw IOException("File too large")
		Buffer().apply { it.readAll(this) }
	}

	/** Throws IOException unless [b] is valid GeoJSON holding a feature with polygons for each of [ids]. Leaves [b] unread. */
	private fun parse(b: Buffer, time: Long, ids: LongArray?): Zones {
		val p = Parser(JsonReader(b.peek().inputStream().reader()))
		try {
			if (p.obj(0) !in TYPES) throw IOException("Unsupported GeoJSON type")
		} catch (e: RuntimeException) {
			throw IOException("Invalid GeoJSON", e)
		}
		if (ids != null && !ids.all { it in p.ids }) throw IOException("Incomplete zones")
		return p.zones(time)
	}

	/**
	 * Polygon `p` holds rings `polys[p] until polys[p + 1]`, ring `r` holds vertices `rings[r] until rings[r + 1]`;
	 * box: min lat, max lat, min lon, max lon per polygon.
	 * shortcut: planar lat/lon, no handling of polygons crossing the 180th meridian; fine for the countries in [IDS].
	 */
	private class Zones(
		val lats: DoubleArray,
		val lons: DoubleArray,
		val rings: IntArray,
		val polys: IntArray,
		val box: DoubleArray,
		val time: Long
	)

	private class Parser(private val r: JsonReader) {
		/** OSM ids of the features with polygons. */
		val ids = ArrayList<Long>()
		private var lats = DoubleArray(1024)
		private var lons = DoubleArray(1024)
		private var n = 0
		private val rings = arrayListOf(0)
		private val polys = arrayListOf(0)

		/** Collects the polygons of the object, recursively; returns its type. */
		fun obj(depth: Int): String {
			if (depth > 8) throw IOException("GeoJSON nested too deep")
			val n0 = n
			val r0 = rings.size
			val p0 = polys.size
			val i0 = ids.size
			var type: String? = null
			var level = -1
			var id = -1L
			r.beginObject()
			while (r.hasNext()) {
				when (r.nextName()) {
					"type" -> {
						type = r.nextString()
					}

					"coordinates" -> {
						level = coords(0)
					}

					"features", "geometries" -> {
						r.beginArray()
						while (r.hasNext()) obj(depth + 1)
						r.endArray()
					}

					"geometry" -> {
						if (r.peek() == JsonToken.NULL) r.nextNull() else obj(depth + 1)
					}

					"properties" -> {
						if (r.peek() == JsonToken.BEGIN_OBJECT) {
							r.beginObject()
							while (r.hasNext()) {
								if (r.nextName() == "osm_id" &&
									r.peek() == JsonToken.NUMBER
								) {
									id = r.nextLong()
								} else {
									r.skipValue()
								}
							}
							r.endObject()
						} else {
							r.skipValue()
						}
					}

					else -> {
						r.skipValue()
					}
				}
			}
			r.endObject()
			when (type) {
				null -> {
					throw IOException("GeoJSON object without type")
				}

				"Polygon", "MultiPolygon" -> {
					if (level != 0 && level != (if (type == "Polygon") 3 else 4)) throw IOException("Invalid $type")
				}

				"Feature", "FeatureCollection", "GeometryCollection" -> {
					if (level >= 0) throw IOException("Coordinates in $type")
					if (type == "Feature" && polys.size > p0) ids.add(id)
				}

				else -> {
					n = n0
					rings.subList(r0, rings.size).clear()
					polys.subList(p0, polys.size).clear()
					ids.subList(i0, ids.size).clear()
				}
			}
			return type
		}

		/** Reads a coordinates array; returns its nesting level: 1 position, 2 ring, 3 polygon, 4 multipolygon, 0 empty. */
		private fun coords(depth: Int): Int {
			if (depth > 3) throw IOException("Coordinates nested too deep")
			r.beginArray()
			if (r.peek() == JsonToken.NUMBER) {
				val lon = r.nextDouble()
				val lat = r.nextDouble()
				while (r.hasNext()) r.skipValue()
				r.endArray()
				if (lon !in -180.0..180.0 || lat !in -90.0..90.0) throw IOException("Coordinates out of range")
				if (n == lats.size) {
					if (n == MAX_VERTICES) throw IOException("Too many vertices")
					val c = minOf(n * 2, MAX_VERTICES)
					lats = lats.copyOf(c)
					lons = lons.copyOf(c)
				}
				lats[n] = lat
				lons[n++] = lon
				return 1
			}
			var level = 0
			while (r.hasNext()) {
				val l = coords(depth + 1)
				if (l == 0) continue
				if (level != 0 && l != level) throw IOException("Mixed coordinates nesting")
				level = l
			}
			r.endArray()
			when (level) {
				0 -> return 0
				1 -> rings.add(n)
				2 -> polys.add(rings.size - 1)
			}
			return level + 1
		}

		fun zones(time: Long): Zones {
			val rs = rings.toIntArray()
			val ps = polys.toIntArray()
			val box = DoubleArray((ps.size - 1) * 4)
			for (p in 0 until ps.size - 1) {
				val b = p * 4
				box[b] = 90.0
				box[b + 1] = -90.0
				box[b + 2] = 180.0
				box[b + 3] = -180.0
				for (i in rs[ps[p]] until rs[ps[p + 1]]) {
					box[b] = minOf(box[b], lats[i])
					box[b + 1] = maxOf(box[b + 1], lats[i])
					box[b + 2] = minOf(box[b + 2], lons[i])
					box[b + 3] = maxOf(box[b + 3], lons[i])
				}
			}
			return Zones(lats.copyOf(n), lons.copyOf(n), rs, ps, box, time)
		}
	}

	private companion object {
		const val MAX_AGE = 30L * 24 * 3600 * 1000
		const val MAX_SIZE = 32L shl 20
		const val MAX_VERTICES = 2_000_000
		val TYPES = setOf("FeatureCollection", "Feature", "GeometryCollection", "Polygon", "MultiPolygon")

		/** OSM relations of the countries prohibiting camera alerts. */
		val IDS =
			longArrayOf(
				51477, // DE
				51701, // CH
				2202162, // FR
				174737, // TR
				307787, // CY
				53293 // MK
			)

		val URL =
			"https://nominatim.openstreetmap.org/lookup?osm_ids=${IDS.joinToString(",") { "R$it" }}" +
				"&format=geojson&polygon_geojson=1&polygon_threshold=0.0002"
	}
}
