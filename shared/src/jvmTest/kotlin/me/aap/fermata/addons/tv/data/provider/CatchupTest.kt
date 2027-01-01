package me.aap.fermata.addons.tv.data.provider

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CatchupTest {
	private val utc = {
			t: Long,
			p: String
		->
		DateTimeFormatter.ofPattern(p).format(Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC))
	}

	@Test
	fun templates() {
		fun t(mode: CatchupMode, url: String, src: String? = null, q: String = "") = catchupTemplate(mode, url, src, q)
		assertEquals("http://h/c?utc={utc}&lutc={lutc}", t(CatchupMode.Shift, "http://h/c"))
		assertEquals("http://h/c?a=1&utc={utc}&lutc={lutc}", t(CatchupMode.Shift, "http://h/c?a=1"))
		assertEquals("http://h/ch/timeshift_abs-\${start}.ts?t=1", t(CatchupMode.Flussonic, "http://h/ch/mpegts?t=1"))
		assertEquals(
			"http://h/ch/timeshift_rel-{offset:1}.m3u8?t=1",
			t(CatchupMode.Flussonic, "http://h/ch/index.m3u8?t=1")
		)
		assertEquals("http://h/ch/video-timeshift_rel-{offset:1}.m3u8", t(CatchupMode.Flussonic, "http://h/ch/video.m3u8"))
		assertEquals("http://h/ch/timeshift_abs-\${start}.ts", t(CatchupMode.FlussonicTs, "http://h/ch/stream"))
		assertEquals("http://h/ch/index-\${start}-\${duration}.m3u8", t(CatchupMode.Flussonic, "http://h/ch/stream"))
		assertEquals(
			"http://h:8080/timeshift/u/p/{duration:60}/{Y}-{m}-{d}:{H}-{M}/42.ts",
			t(CatchupMode.Xtream, "http://h:8080/live/u/p/42.ts")
		)
		assertEquals(
			"http://h/timeshift/u/p/{duration:60}/{Y}-{m}-{d}:{H}-{M}/42.m3u8",
			t(CatchupMode.Xtream, "http://h/u/p/42.m3u8")
		)
		assertEquals(
			"http://h/timeshift/u/p/{duration:60}/{Y}-{m}-{d}:{H}-{M}/42.ts",
			t(CatchupMode.Xtream, "http://h/u/p/42")
		)
		assertEquals("http://h/c?s={utc}", t(CatchupMode.Append, "http://h/c", null, "?s={utc}"))
		assertEquals("http://h/c&x", t(CatchupMode.Append, "http://h/c", "&x", "?s={utc}"))
		assertEquals("http://a/{utc}", t(CatchupMode.Default, "http://h/c", "http://a/{utc}", "?q"))
		assertEquals("http://h/c?q", t(CatchupMode.Default, "http://h/c", null, "?q"))
		assertNull(t(CatchupMode.Default, "http://h/c"))
		assertNull(t(CatchupMode.Disabled, "http://h/c"))
		assertEquals(CatchupMode.Shift, catchupMode("timeshift"))
		assertEquals(CatchupMode.FlussonicTs, catchupMode("fs"))
		assertNull(catchupMode("vod"))
	}

	@Test
	fun expand() {
		val start = 1_700_000_005_000L // 2023-11-14T22:13:25Z
		val end = start + 3_600_000
		val now = start + 7_200_000
		val s =
			Catchup(
				"u?a={utc}&b=\${end}&n={lutc}&d={duration:60}&o={offset:1}&f=\${start:Y-m-d H:M:S}",
				1,
				0
			).url(start, end, now, utc)
		assertEquals("u?a=1700000005&b=1700003605&n=1700007205&d=60&o=7200&f=2023-11-14 22:13:25", s.url)
		assertEquals(start, s.start)
		val c = Catchup("u/{utc}/{Y}{m}{d}{H}{M}{S}", 1, 1_800_000).url(start, end, now, utc)
		assertEquals("u/1700001805/20231114224325", c.url)
		val x =
			Catchup(
				catchupTemplate(CatchupMode.Xtream, "http://h/live/u/p/1.ts", null, "")!!,
				1,
				0
			).url(start, end, now, utc)
		assertEquals("http://h/timeshift/u/p/60/2023-11-14:22-13/1.ts", x.url)
		assertEquals(start - 25_000, x.start)
	}
}
