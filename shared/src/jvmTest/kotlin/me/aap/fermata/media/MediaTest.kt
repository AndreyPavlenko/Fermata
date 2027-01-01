package me.aap.fermata.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MediaTest {
	@Test
	fun kind() {
		assertEquals(MediaKind.Audio, mediaKind("a.MP3"))
		assertEquals(MediaKind.Video, mediaKind("dir.x/b.mkv"))
		assertNull(mediaKind("notes.txt"))
		assertNull(mediaKind("mp3"))
	}

	@Test
	fun duration() {
		assertEquals("00:00", formatDuration(999))
		assertEquals("03:25", formatDuration(205_000))
		assertEquals("1:02:03", formatDuration(3_723_000))
	}

	@Test
	fun subtitle() {
		assertEquals("A, B · Album · 03:25", mediaSubtitle("A;B", "Album", 205_000))
		assertEquals("A, B", mediaSubtitle("A; B;", " ", 0))
		assertEquals("03:25", mediaSubtitle(null, null, 205_000))
		assertEquals("", mediaSubtitle(null, null, 0))
	}
}
