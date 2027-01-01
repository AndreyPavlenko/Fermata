package me.aap.fermata.cast

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import me.aap.fermata.player.CastDevice

/**
 * Minimal mDNS for `_googlecast._tcp`. Queries are sent from an ephemeral port, so devices answer
 * by unicast (RFC 6762 legacy unicast): no multicast group join or Android MulticastLock needed.
 */
internal object Mdns {
	const val SERVICE = "_googlecast._tcp.local"
	val GROUP: InetAddress = InetAddress.getByName("224.0.0.251")
	const val PORT = 5353

	fun query(): ByteArray = ByteArrayOutputStream()
		.apply {
			write(ByteArray(4)) // id, flags
			write(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0)) // 1 question
			SERVICE.split('.').forEach {
				write(it.length)
				write(it.encodeToByteArray())
			}
			write(byteArrayOf(0, 0, 12, 0, 1)) // PTR, IN
		}.toByteArray()

	/** Device announced in a response from [host], or null if not a Cast record. */
	fun parse(b: ByteArray, len: Int, host: InetAddress): CastDevice? =
		runCatching { parseRecords(b, len, host) }.getOrNull()

	private fun parseRecords(b: ByteArray, len: Int, host: InetAddress): CastDevice? {
		var i = 12

		fun u16(at: Int) = (b[at].toInt() and 0xFF shl 8) or (b[at + 1].toInt() and 0xFF)

		fun skipName() {
			while (i < len) {
				val l = b[i].toInt() and 0xFF
				if (l == 0) {
					i++
					return
				}
				if (l and 0xC0 == 0xC0) {
					i += 2
					return
				}
				i += l + 1
			}
		}
		if (len < 12) return null
		repeat(u16(4)) {
			skipName()
			if (i + 4 > len) return null
			i += 4
		}
		var port = 0
		var txt = emptyMap<String, String>()
		repeat(u16(6) + u16(8) + u16(10)) {
			skipName()
			if (i + 10 > len) return@repeat
			val type = u16(i)
			val rdLen = u16(i + 8)
			val data = i + 10
			if (data + rdLen > len) return null
			when (type) {
				33 -> {
					port = u16(data + 4)
				}

				16 -> {
					txt =
						buildMap {
							var p = data
							while (p < data + rdLen) {
								val l = b[p].toInt() and 0xFF
								if (p + 1 + l > data + rdLen) return null
								val kv = b.decodeToString(p + 1, p + 1 + l)
								kv.indexOf('=').takeIf { it > 0 }?.let { put(kv.substring(0, it), kv.substring(it + 1)) }
								p += l + 1
							}
						}
				}
			}
			i = data + rdLen
		}
		val id = txt["id"] ?: return null
		// ca bit 0: video out; audio-only groups/speakers lack it.
		val video = (txt["ca"]?.toIntOrNull() ?: 1) and 1 != 0
		return CastDevice(id, txt["fn"] ?: id, host.hostAddress!!, if (port == 0) 8009 else port, video)
	}
}
