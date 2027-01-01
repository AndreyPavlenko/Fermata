package me.aap.fermata.cast

import java.io.ByteArrayOutputStream

/** Cast V2 `CastMessage` protobuf, string payloads only. */
internal data class CastMessage(val source: String, val dest: String, val namespace: String, val payload: String) {
	fun encode(): ByteArray = ByteArrayOutputStream()
		.apply {
			fun varint(value: Int) {
				var v = value
				while (v and 0x7F.inv() != 0) {
					write(v and 0x7F or 0x80)
					v = v ushr 7
				}
				write(v)
			}

			fun string(field: Int, s: String) = s.encodeToByteArray().let {
				varint(field shl 3 or 2)
				varint(it.size)
				write(it)
			}
			varint(1 shl 3)
			varint(0) // protocol_version CASTV2_1_0
			string(2, source)
			string(3, dest)
			string(4, namespace)
			varint(5 shl 3)
			varint(0) // payload_type STRING
			string(6, payload)
		}.toByteArray()

	companion object {
		fun decode(b: ByteArray): CastMessage {
			var i = 0

			fun varint(): Long {
				var r = 0L
				var shift = 0
				while (true) {
					val c = b[i++].toInt()
					r = r or ((c and 0x7F).toLong() shl shift)
					if (c and 0x80 == 0) return r
					shift += 7
				}
			}

			val fields = arrayOfNulls<String>(8)
			while (i < b.size) {
				val key = varint().toInt()
				when (key and 7) {
					0 -> {
						varint()
					}

					2 -> {
						val len = varint().toInt()
						if (key ushr 3 < fields.size) fields[key ushr 3] = b.decodeToString(i, i + len)
						i += len
					}

					else -> {
						error("Unsupported wire type ${key and 7}")
					}
				}
			}
			return CastMessage(fields[2].orEmpty(), fields[3].orEmpty(), fields[4].orEmpty(), fields[6].orEmpty())
		}
	}
}
