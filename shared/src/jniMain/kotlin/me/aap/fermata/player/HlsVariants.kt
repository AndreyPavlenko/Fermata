package me.aap.fermata.player

import java.net.HttpURLConnection
import java.net.URI

internal data class HlsVariant(val label: String, val bitrate: Long, val height: Int)

/**
 * The highest-bitrate variant at most [maxHeight] high, else the lowest-bitrate one of a known height (those of an
 * unknown height may be audio only), else the highest-bitrate one.
 */
internal fun pickHlsVariant(variants: List<HlsVariant>, maxHeight: Int) =
	variants.filter { it.height in 1..maxHeight }.maxByOrNull { it.bitrate }
		?: variants.filter { it.height > 0 }.minByOrNull { it.bitrate }
		?: variants.maxByOrNull { it.bitrate }

internal fun parseHlsVariants(playlist: String): List<HlsVariant> {
	if (playlist.lineSequence().firstOrNull()?.trim() != "#EXTM3U") return emptyList()
	val attribute = Regex("([A-Z-]+)=(\"[^\"]*\"|[^,]*)")
	val variants = mutableListOf<HlsVariant>()
	var attributes: String? = null
	for (line in playlist.lineSequence()) {
		val text = line.trim()
		if (text.startsWith("#EXT-X-STREAM-INF:")) {
			attributes = text.substringAfter(':')
		} else if (text.isNotEmpty() && !text.startsWith('#')) {
			attributes?.let { entry ->
				val values = attribute.findAll(entry).associate { it.groupValues[1] to it.groupValues[2].trim('"') }
				val bitrate = (values["AVERAGE-BANDWIDTH"] ?: values["BANDWIDTH"])?.toLongOrNull()
				if (bitrate != null && bitrate in 1..UInt.MAX_VALUE.toLong()) {
					val resolution = values["RESOLUTION"]?.takeIf { it.matches(Regex("[0-9]+x[0-9]+")) }
					variants +=
						HlsVariant(
							resolution ?: "Stream ${variants.size + 1}",
							bitrate,
							resolution?.substringAfter('x')?.toIntOrNull() ?: 0
						)
				}
			}
			attributes = null
		}
	}
	return variants
}

internal fun fetchHlsVariants(uri: String, headers: Map<String, String>): List<HlsVariant> {
	var url = URI(uri).toURL()
	val host = url.host
	var sameHost = true
	repeat(4) {
		if (url.protocol != "http" && url.protocol != "https") return emptyList()
		// Custom headers (cookies, tokens) must not leak to another host after a redirect.
		sameHost = sameHost && url.host.equals(host, ignoreCase = true)
		val connection = url.openConnection() as HttpURLConnection
		if (sameHost) headers.forEach(connection::setRequestProperty)
		connection.connectTimeout = 3_000
		connection.readTimeout = 5_000
		connection.instanceFollowRedirects = false
		try {
			if (connection.responseCode in 300..399) {
				val location = connection.getHeaderField("Location") ?: return emptyList()
				url = url.toURI().resolve(location).toURL()
				return@repeat
			}
			if (connection.responseCode != 200) return emptyList()
			val bytes =
				connection.inputStream.use { input ->
					val output = java.io.ByteArrayOutputStream()
					val buffer = ByteArray(8192)
					while (true) {
						val count = input.read(buffer)
						if (count < 0) break
						if (output.size() + count > 256 * 1024) return emptyList()
						output.write(buffer, 0, count)
					}
					output.toByteArray()
				}
			return parseHlsVariants(bytes.toString(Charsets.UTF_8))
		} finally {
			connection.disconnect()
		}
	}
	return emptyList()
}
