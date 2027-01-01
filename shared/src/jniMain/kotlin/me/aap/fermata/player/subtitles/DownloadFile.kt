package me.aap.fermata.player.subtitles

import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.aap.fermata.core.model.writeAtomically
import okio.Path

suspend fun downloadModel(url: String, dest: Path, onProgress: (Int) -> Unit) = withContext(Dispatchers.IO) {
	val conn = URI(url).toURL().openConnection() as HttpURLConnection
	conn.connectTimeout = 15_000
	conn.readTimeout = 30_000
	try {
		conn.connect()
		val total = conn.contentLengthLong
		check(conn.responseCode in 200..299) { "Model download failed: HTTP ${conn.responseCode}" }
		writeAtomically(dest) { output ->
			conn.inputStream.use { input ->
				val buf = ByteArray(64 * 1024)
				var read: Long = 0
				while (true) {
					ensureActive()
					val n = input.read(buf)
					if (n < 0) break
					output.write(buf, 0, n)
					read += n
					if (total > 0) onProgress((100 * read / total).toInt())
				}
				check(total <= 0 || read == total) { "Model download truncated: $read of $total bytes" }
			}
		}
		Unit
	} finally {
		conn.disconnect()
	}
}
