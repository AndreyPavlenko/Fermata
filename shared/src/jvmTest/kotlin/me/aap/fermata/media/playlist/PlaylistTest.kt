package me.aap.fermata.media.playlist

import kotlin.test.Test
import kotlin.test.assertEquals
import me.aap.fermata.media.decodeId

class PlaylistTest {
	@Test
	fun formatParse() {
		val p = Playlist("p")
		val items =
			listOf(
				PlaylistItem("file://lib/a%2Fb.mp3", "a,b.mp3", "file:///m/a,b.mp3", false, p),
				PlaylistItem("tv://src/ch", "News", "http://x/1.ts", true, p)
			)
		val parsed = parse(p, format(items))
		assertEquals(
			items.map {
				listOf(it.name, it.title, it.location, it.live)
			},
			parsed.map { listOf(it.name, it.title, it.location, it.live) }
		)
		val foreign = parse(p, "#EXTM3U\n#EXTINF:-1 tvg-id=\"x\",Radio\nhttp://r/s\n\nfile:///m/x.mp3\nfile:///m/x.mp3\n")
		assertEquals(listOf("http://r/s" to "Radio", "file:///m/x.mp3" to "x.mp3"), foreign.map { it.name to it.title })
		assertEquals(listOf(true, false), foreign.map { it.live })
		listOf("a/b", "c:\\d*?\"<>|", "100%", "x\ny").forEach {
			assertEquals(it, decodeId(fileName(it)))
			assert(fileName(it).none { c -> c in "/\\:*?\"<>|\n" })
		}
	}
}
