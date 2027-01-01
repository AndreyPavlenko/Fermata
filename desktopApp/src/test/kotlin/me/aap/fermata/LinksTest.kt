package me.aap.fermata

import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinksTest {
	@Test
	fun handOver() {
		val dir = Files.createTempDirectory("links")
		val socket = dir.resolve("links.sock")
		val first = LinkedBlockingQueue<String>()
		val second = LinkedBlockingQueue<String>()
		try {
			assertFalse(sendLink(socket, "https://example.com"))
			// Left by a killed app.
			Files.createFile(socket)
			assertFalse(sendLink(socket, "https://example.com"))
			receiveLinks(socket, first::add)
			receiveLinks(socket, second::add)
			listOf("https://example.com/ü?a=b", "/media/a b.mkv").forEach {
				assertTrue(sendLink(socket, it))
				assertEquals(it, first.poll(5, SECONDS))
			}
			assertTrue(second.isEmpty())
		} finally {
			dir.toFile().deleteRecursively()
		}
	}
}
