package me.aap.fermata.fs

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.aap.fermata.player.PlaybackSource

class SafPlaybackTest {
	@Test
	fun descriptorSelection() {
		assertTrue(directFd(true, 0, -1, 20))
		assertTrue(directFd(true, 0, 20, 20))
		assertFalse(directFd(false, 0, 20, 20))
		assertFalse(directFd(true, 2, 18, 20))
		assertFalse(directFd(true, 0, 18, 20))
	}

	@Test
	fun boundedCopy() {
		val out = ByteArrayOutputStream()
		copyRange(ByteArrayInputStream("xxmediayyyy".toByteArray()), out, 2, 5)
		assertContentEquals("media".toByteArray(), out.toByteArray())
		assertFailsWith<IOException> {
			copyRange(ByteArrayInputStream(byteArrayOf(1)), ByteArrayOutputStream(), 2, 1)
		}
	}

	@Test
	fun cleanupOnlyOnce() {
		var closes = 0
		val source = PlaybackSource("fd://4") { closes++ }
		source.close()
		source.close()
		assertTrue(closes == 1)
	}
}
