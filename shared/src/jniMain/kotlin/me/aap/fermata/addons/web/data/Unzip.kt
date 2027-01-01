package me.aap.fermata.addons.web.data

import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

internal actual fun unzip(zip: ByteArray, limit: Long, onEntry: (name: String, data: ByteArray) -> Unit) =
	ZipInputStream(zip.inputStream()).use { z ->
		var found = false
		var total = 0L
		val buf = ByteArray(8192)
		while (true) {
			val e = z.nextEntry ?: break
			found = true
			if (e.isDirectory) continue
			val out = ByteArrayOutputStream()
			while (true) {
				val n = z.read(buf)
				if (n < 0) break
				total += n
				require(total <= limit) { "The addon is larger than $limit bytes" }
				out.write(buf, 0, n)
			}
			onEntry(e.name, out.toByteArray())
		}
		require(found) { "Not a zip file" }
	}
