package me.aap.fermata.cast

/** Receiver (Default Media Receiver) format support, for playing media as is instead of transcoding. */
internal object CastFormat {
	private val H264 = setOf("constrained-baseline", "baseline", "main", "high")
	private val HEVC = setOf("main", "main-10")

	/**
	 * MIME type to LOAD [uri] with when the receiver plays it as is, else null.
	 * [probe] is [me.aap.fermata.media.GstMetadataRetriever.probe]: container tag, then stream caps.
	 */
	fun contentType(uri: String, probe: List<String>, maxHeight: Int, hevc: Boolean, uhd: Boolean): String? {
		val container = probe.firstOrNull() ?: return null
		val streams =
			probe
				.drop(
					1
				).map(::parse)
				.filter { it.first.startsWith("video/") || it.first.startsWith("audio/") }
		val video = streams.filter { it.first.startsWith("video/") }
		if (video.size > 1 || streams.isEmpty()) return null
		val webm = "WebM" in container
		val height = if (uhd) 2160 else maxHeight

		fun ok(s: Pair<String, Map<String, String>>): Boolean {
			val (name, f) = s
			return when (name) {
				"video/x-h264" -> f["profile"] in H264 && (f["height"]?.toIntOrNull() ?: 0) <= height
				"video/x-h265" -> hevc && f["profile"] in HEVC && (f["height"]?.toIntOrNull() ?: 0) <= height
				"video/x-vp8", "video/x-vp9" -> (f["height"]?.toIntOrNull() ?: 0) <= height
				"audio/mpeg" -> f["mpegversion"] == "4" || (f["mpegversion"] == "1" && f["layer"] == "3")
				"audio/x-opus", "audio/x-vorbis", "audio/x-flac", "audio/x-raw" -> true
				else -> false
			}
		}
		if (!streams.all(::ok)) return null
		val ext =
			uri
				.substringBefore('?')
				.substringAfterLast('/')
				.substringAfterLast('.', "")
				.lowercase()
		val kind = if (video.isEmpty()) "audio" else "video"
		return when {
			"MP4" in container || "M4A" in container -> {
				"$kind/mp4"
			}

			webm -> {
				"$kind/webm"
			}

			ext == "m3u8" -> {
				"application/x-mpegurl"
			}

			video.isNotEmpty() -> {
				null
			}

			// VP8/VP9 outside WebM, or unknown containers
			"Ogg" in container -> {
				"audio/ogg"
			}

			"WAV" in container -> {
				"audio/wav"
			}

			streams.size > 1 -> {
				null
			}

			else -> {
				when (ext) {
					"mp3" -> "audio/mpeg"
					"aac" -> "audio/aac"
					"flac" -> "audio/flac"
					else -> null
				}
			}
		}
	}

	/** `name, key=(type)value, ...` caps string to name and fields. */
	private fun parse(caps: String): Pair<String, Map<String, String>> {
		val parts = caps.substringBefore(';').split(", ")
		return parts[0].trim() to
			parts.drop(1).associate {
				it.substringBefore('=').trim() to it.substringAfter('=').substringAfter(')').trim('"', ' ')
			}
	}
}
