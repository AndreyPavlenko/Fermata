package me.aap.fermata.auto.addons.speedcam

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.aap.fermata.R
import me.aap.fermata.addon.AddonContext

/** OpenStreetMap via Overpass: `highway=speed_camera` nodes and `type=enforcement` relations, around the location. */
class OsmProvider(ctx: AddonContext) : AreaCamProvider(CamSource.Osm, ctx) {
	override val title get() = R.string.speedcam_source_osm

	override suspend fun load(lat: Double, lon: Double, radius: Int): CamDb {
		val body = "data=" + URLEncoder.encode(String.format(Locale.ROOT, QUERY, radius, lat, lon), "UTF-8")
		var err: IOException? = null
		for (url in URLS) {
			currentCoroutineContext().ensureActive()
			try {
				return http(url, body) {
					try {
						JsonReader(it.bufferedReader()).use(::parse)
					} catch (e: RuntimeException) {
						// JsonReader throws IllegalStateException on a non-JSON or malformed body.
						if (e is CancellationException) throw e
						throw IOException("Malformed Overpass response", e)
					}
				}
			} catch (e: IOException) {
				err = e
			}
		}
		throw err!!
	}

	private class Node(val lat: Double, val lon: Double, val cam: Boolean, val limit: Int)

	private class Rel(val type: CamType, val limit: Int, val devices: List<Long>)

	private fun parse(r: JsonReader): CamDb {
		val nodes = HashMap<Long, Node>()
		val rels = ArrayList<Rel>()
		var held = 0
		// Fails rather than storing a truncated result.
		val hold = { if (++held > MAX) throw IOException("Overpass response is too large") }
		var found = false
		var remark: String? = null
		r.beginObject()
		while (r.hasNext()) {
			when (r.nextName()) {
				"elements" -> {
					if (r.peek() != JsonToken.BEGIN_ARRAY) throw IOException("Unexpected Overpass response")
					found = true
					r.beginArray()
					while (r.hasNext()) {
						if (r.peek() != JsonToken.BEGIN_OBJECT) {
							r.skipValue()
							continue
						}
						var type: String? = null
						var id: Long? = null
						var lat = Double.NaN
						var lon = Double.NaN
						var highway: String? = null
						var enforcement: String? = null
						var maxspeed: String? = null
						val devices = ArrayList<Long>()
						r.beginObject()
						while (r.hasNext()) {
							when (r.nextName()) {
								"type" -> {
									type = value(r)
								}

								"id" -> {
									id = value(r)?.toLongOrNull()
								}

								"lat" -> {
									lat = value(r)?.toDoubleOrNull() ?: Double.NaN
								}

								"lon" -> {
									lon = value(r)?.toDoubleOrNull() ?: Double.NaN
								}

								"tags" -> {
									if (r.peek() != JsonToken.BEGIN_OBJECT) {
										r.skipValue()
										continue
									}
									r.beginObject()
									while (r.hasNext()) {
										when (r.nextName()) {
											"highway" -> highway = value(r)
											"enforcement" -> enforcement = value(r)
											"maxspeed" -> maxspeed = value(r)
											else -> r.skipValue()
										}
									}
									r.endObject()
								}

								"members" -> {
									if (r.peek() != JsonToken.BEGIN_ARRAY) {
										r.skipValue()
										continue
									}
									r.beginArray()
									while (r.hasNext()) {
										if (r.peek() != JsonToken.BEGIN_OBJECT) {
											r.skipValue()
											continue
										}
										var node = false
										var ref: Long? = null
										var device = false
										r.beginObject()
										while (r.hasNext()) {
											when (r.nextName()) {
												"type" -> node = value(r) == "node"
												"ref" -> ref = value(r)?.toLongOrNull()
												"role" -> device = value(r) == "device"
												else -> r.skipValue()
											}
										}
										r.endObject()
										if (node && device && ref != null) {
											hold()
											devices.add(ref)
										}
									}
									r.endArray()
								}

								else -> {
									r.skipValue()
								}
							}
						}
						r.endObject()
						if (id == null) continue
						val limit = speed(maxspeed)
						when (type) {
							"node" -> {
								if (!lat.isNaN() && !lon.isNaN()) {
									hold()
									nodes[id] = Node(lat, lon, highway == "speed_camera", limit)
								}
							}

							"relation" -> {
								if (devices.isNotEmpty()) {
									hold()
									val t =
										when (enforcement) {
											"maxspeed" -> CamType.Fixed
											"traffic_signals", "red_light_camera" -> CamType.RedLight
											"average_speed" -> CamType.Section
											else -> CamType.Other
										}
									rels.add(Rel(t, limit, devices))
								}
							}
						}
					}
					r.endArray()
				}

				"remark" -> {
					remark = value(r)
				}

				else -> {
					r.skipValue()
				}
			}
		}
		r.endObject()
		// Errors and timeouts come as HTTP 200 with partial data.
		if (!found || remark?.let { it.contains("error", true) || it.contains("timed out", true) } == true) {
			throw IOException(remark ?: "Unexpected Overpass response")
		}
		val b = CamDb.Builder()
		// OSM `direction` is where the camera points, not whether it shoots the front or the rear: bearing left unknown.
		// Device id -> limit per CamType ordinal: -1 no relation of that type, else its first non-zero limit or 0.
		val devices = HashMap<Long, IntArray>()
		rels.forEach { rel ->
			rel.devices.forEach { id ->
				val l = devices.getOrPut(id) { IntArray(TYPES.size) { -1 } }
				if (l[rel.type.ordinal] <= 0) l[rel.type.ordinal] = rel.limit
			}
		}
		devices.forEach { (id, l) ->
			val n = nodes[id] ?: return@forEach
			// Other enforcement on a camera that also has a real type adds nothing.
			val otherOnly = TYPES.indices.none { it != CamType.Other.ordinal && l[it] >= 0 }
			TYPES.forEach { t ->
				val v = l[t.ordinal]
				if (v >= 0 && (otherOnly || t != CamType.Other)) b.add(n.lat, n.lon, t, limit = if (v != 0) v else n.limit)
			}
		}
		nodes.forEach { (id, n) -> if (n.cam && id !in devices) b.add(n.lat, n.lon, CamType.Fixed, limit = n.limit) }
		return b.build(System.currentTimeMillis())
	}

	/** A string or number, else skipped: null. */
	private fun value(r: JsonReader) = when (r.peek()) {
		JsonToken.STRING, JsonToken.NUMBER -> {
			r.nextString()
		}

		else -> {
			r.skipValue()
			null
		}
	}

	/** `50`, `50 km/h`, `50 kph` km/h or `30 mph`; 0 for anything else, e.g. `DE:urban`. */
	private fun speed(s: String?): Int {
		val m = s?.let { SPEED.matchEntire(it.trim()) } ?: return 0
		val v = m.groupValues[1].toIntOrNull() ?: return 0
		return if (m.groupValues[2].equals("mph", true)) (v * 1.609344).roundToInt() else v
	}

	private companion object {
		/** Nodes, relations and device refs held for the join; far above any 100 km circle. */
		const val MAX = 200_000
		val URLS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.openstreetmap.fr/api/interpreter")
		val TYPES = CamType.entries
		val SPEED = Regex("(\\d+)\\s*(km/h|kmh|kph|mph)?", RegexOption.IGNORE_CASE)
		const val QUERY =
			"[out:json][timeout:50];(node[highway=speed_camera](around:%1\$d,%2\$f,%3\$f);" +
				"rel[type=enforcement](around:%1\$d,%2\$f,%3\$f);)->.a;" +
				"(.a;node(r.a:\"device\"););out;"
	}
}
