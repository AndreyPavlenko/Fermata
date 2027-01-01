package me.aap.fermata.player

import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals

class NativeUriTest {
	@Test
	fun preservesRemoteAndEmptyUris() {
		assertEquals("", "".toNativeUri())
		assertEquals(
			"https://11.hls.gd/ch2700/index.m3u8?token=abc",
			"https://11.hls.gd/ch2700/index.m3u8?token=abc".toNativeUri()
		)
		assertEquals("smb://host/share/a b.mkv", "smb://host/share/a b.mkv".toNativeUri())
		assertEquals("fd://42", "fd://42".toNativeUri())
	}

	@Test
	fun encodesRawPathsAndUnencodedFileUris() {
		val p = Paths.get(System.getProperty("java.io.tmpdir"), "2026-06-16 22-15-43 #1%.mkv")
		val expected = p.toUri().toString()
		assertEquals(expected, p.toString().toNativeUri())
		assertEquals(expected, "file://$p".toNativeUri())
		assertEquals(expected, expected.toNativeUri())
	}
}
