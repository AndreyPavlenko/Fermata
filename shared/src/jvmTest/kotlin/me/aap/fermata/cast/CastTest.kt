package me.aap.fermata.cast

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CastTest {
	@Test
	fun castMessageRoundTrip() {
		val msg =
			CastMessage(
				"sender-0",
				"receiver-0",
				CastClient.NS_RECEIVER,
				"""{"type":"GET_STATUS","x":"${"é".repeat(100)}"}"""
			)
		assertEquals(msg, CastMessage.decode(msg.encode()))
	}

	@Test
	fun mdnsParsesSrvAndTxt() {
		fun name(s: String) = ByteArrayOutputStream()
			.apply {
				s.split('.').forEach {
					write(it.length)
					write(it.encodeToByteArray())
				}
				write(0)
			}.toByteArray()

		fun rr(type: Int, data: ByteArray) = name("x.local") +
			byteArrayOf(0, type.toByte(), 0, 1, 0, 0, 0, 120, (data.size shr 8).toByte(), data.size.toByte()) + data

		val txt =
			listOf("id=abc", "fn=Living Room", "ca=4101").fold(ByteArray(0)) { a, s ->
				a + s.length.toByte() +
					s.encodeToByteArray()
			}
		val srv = byteArrayOf(0, 0, 0, 0, 0x1F, 0x49) + name("host.local")
		val packet = byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 2, 0, 0, 0, 0) + rr(16, txt) + rr(33, srv)
		val device = Mdns.parse(packet, packet.size, InetAddress.getByName("192.168.1.5"))!!
		assertEquals("abc", device.id)
		assertEquals("Living Room", device.name)
		assertEquals("192.168.1.5", device.host)
		assertEquals(8009, device.port)
		assertEquals(true, device.video)
		assertNull(Mdns.parse(Mdns.query(), Mdns.query().size, InetAddress.getLoopbackAddress()))
	}

	@Test
	fun mdnsRejectsMalformed() {
		val host = InetAddress.getLoopbackAddress()
		// One question, name cut short.
		val truncated =
			byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 1, 0, 0, 0, 0, 0, 0, 3, 'a'.code.toByte(), 'b'.code.toByte())
		assertNull(Mdns.parse(truncated, truncated.size, host))
		// One TXT answer whose entry length exceeds its rdata.
		val txt = byteArrayOf(50) + "id=".encodeToByteArray()
		val oversized =
			byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0, 0) +
				byteArrayOf(0, 16, 0, 1, 0, 0, 0, 120, 0, txt.size.toByte()) + txt
		assertNull(Mdns.parse(oversized, oversized.size, host))
		assertNull(Mdns.parse(ByteArray(5), 5, host))
	}

	@Test
	fun httpServerConfinesPaths() {
		val root = createTempDirectory().toFile()
		File(root, "1").mkdirs()
		File(root, "1/master.m3u8").writeText("#EXTM3U")
		CastHttpServer(InetAddress.getLoopbackAddress(), root).use { server ->
			val token = server.baseUrl.substringAfter("//").substringAfter('/')
			assertEquals(File(root, "1/master.m3u8").canonicalFile, server.resolve("/${token}1/master.m3u8"))
			assertNull(server.resolve("/$token../etc/passwd"))
			assertNull(server.resolve("/wrong/1/master.m3u8"))
			assertEquals(
				"#EXTM3U",
				java.net
					.URI(server.baseUrl + "1/master.m3u8")
					.toURL()
					.readText()
			)
		}
		root.deleteRecursively()
	}

	@Test
	fun httpServerSharesOnlyRegisteredFiles() {
		val root = createTempDirectory().toFile()
		val media = File(root.parentFile, "media-${System.nanoTime()}.mp4").apply { writeText("0123456789") }
		CastHttpServer(InetAddress.getLoopbackAddress(), root).use { server ->
			var closed = false
			val url = server.share(media, "video/mp4") { closed = true }
			val c =
				java.net
					.URI(url)
					.toURL()
					.openConnection() as java.net.HttpURLConnection
			c.setRequestProperty("Range", "bytes=2-4")
			assertEquals(206, c.responseCode)
			assertEquals("bytes 2-4/10", c.getHeaderField("Content-Range"))
			assertEquals("234", c.inputStream.reader().readText())
			assertEquals(
				"0123456789",
				java.net
					.URI(url)
					.toURL()
					.readText()
			)

			fun status(u: String) = (
				java.net
					.URI(u)
					.toURL()
					.openConnection() as java.net.HttpURLConnection
				).responseCode
			assertEquals(404, status(server.baseUrl + media.name))
			assertEquals(404, status(server.baseUrl + "../" + media.name))
			server.unshareAll()
			assertEquals(true, closed)
			assertEquals(404, status(url))
		}
		CastHttpServer(InetAddress.getLoopbackAddress(), root, InetAddress.getByName("192.0.2.1")).use { server ->
			val url = server.share(media, "video/mp4")
			assertEquals(
				true,
				runCatching {
					java.net
						.URI(url)
						.toURL()
						.openConnection()
						.apply {
							connectTimeout = 1000
							readTimeout = 1000
						}.getInputStream()
						.use { it.readBytes() }
				}.isFailure
			)
		}
		media.delete()
		root.deleteRecursively()
	}

	@Test
	fun byteRanges() {
		assertEquals(CastHttpServer.byteRange("bytes=0-", 10), 0L..9L)
		assertEquals(CastHttpServer.byteRange("bytes=5-100", 10), 5L..9L)
		assertEquals(CastHttpServer.byteRange("bytes=-3", 10), 7L..9L)
		assertNull(CastHttpServer.byteRange("bytes=10-", 10))
		assertNull(CastHttpServer.byteRange("bytes=5-2", 10))
		assertNull(CastHttpServer.byteRange("bytes=-", 10))
	}

	@Test
	fun castFormats() {
		val h264 = "video/x-h264, stream-format=(string)avc, profile=(string)high, width=(int)1920, height=(int)1080"
		val hevc = "video/x-h265, profile=(string)main, height=(int)1080"
		val aac = "audio/mpeg, mpegversion=(int)4, stream-format=(string)raw"
		val mp3 = "audio/mpeg, mpegversion=(int)1, layer=(int)3"

		fun type(uri: String, vararg p: String, hevcOk: Boolean = false) =
			CastFormat.contentType(uri, p.toList(), 1080, hevcOk, false)
		assertEquals("video/mp4", type("/a.mp4", "ISO MP4/M4A", h264, aac))
		assertNull(type("/a.mp4", "ISO MP4/M4A", h264.replace("1080", "2160"), aac))
		assertNull(type("/a.mkv", "Matroska", h264, aac))
		assertNull(type("/a.mp4", "ISO MP4/M4A", hevc, aac))
		assertEquals("video/mp4", type("/a.mp4", "ISO MP4/M4A", hevc, aac, hevcOk = true))
		assertNull(type("/a.mp4", "ISO MP4/M4A", h264, "audio/x-ac3"))
		assertEquals("audio/mpeg", type("http://x/a.mp3?q", "", mp3))
		assertEquals("video/webm", type("/a.webm", "WebM", "video/x-vp9, height=(int)720", "audio/x-opus"))
		assertEquals("video/mp4", type("/a.mp4", "ISO MP4/M4A", h264, aac, "text/x-raw, format=(string)utf8"))
		assertNull(type("/a.mp4"))
	}

	@Test
	fun httpServerKeepAliveReusesSocket() {
		val root = createTempDirectory().toFile()
		File(root, "1").mkdirs()
		File(root, "1/master.m3u8").writeText("#EXTM3U\n")
		File(root, "1/seg.m4s").writeText("segment-data")
		CastHttpServer(InetAddress.getLoopbackAddress(), root).use { server ->
			val uri = java.net.URI(server.baseUrl)
			java.net.Socket(uri.host, uri.port).use { socket ->
				socket.soTimeout = 2_000
				val out = socket.getOutputStream()
				val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)

				fun readResponse(): Pair<String, String> {
					val status = input.readLine()
					var len = 0
					while (true) {
						val line = input.readLine()
						if (line.isNullOrEmpty()) break
						if (line.startsWith("Content-Length:", ignoreCase = true)) len = line.substring(15).trim().toInt()
					}
					val body = CharArray(len)
					var off = 0
					while (off < len) off += input.read(body, off, len - off)
					return status to String(body)
				}

				out.write("GET ${uri.path}1/master.m3u8 HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
				out.flush()
				assertEquals("HTTP/1.1 200 OK" to "#EXTM3U\n", readResponse())
				out.write("GET ${uri.path}1/seg.m4s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
				out.flush()
				assertEquals("HTTP/1.1 200 OK" to "segment-data", readResponse())
			}
		}
		root.deleteRecursively()
	}

	@Test
	fun httpServerServesWebVttToAnyOrigin() {
		val root = createTempDirectory().toFile()
		File(root, "1/subs").mkdirs()
		File(root, "1/subs.vtt").writeText("WEBVTT\n")
		File(root, "1/subs/seg1.vtt").writeText("WEBVTT\n")
		CastHttpServer(InetAddress.getLoopbackAddress(), root).use { server ->
			listOf("1/subs.vtt", "1/subs/seg1.vtt").forEach { path ->
				val c =
					java.net
						.URI(server.baseUrl + path)
						.toURL()
						.openConnection() as java.net.HttpURLConnection
				assertEquals(200, c.responseCode)
				assertEquals("text/vtt; charset=utf-8", c.contentType)
				assertEquals("*", c.getHeaderField("Access-Control-Allow-Origin"))
				assertEquals("WEBVTT\n", c.inputStream.reader().readText())
			}
		}
		root.deleteRecursively()
	}
}
