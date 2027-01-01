package me.aap.fermata.player

import kotlin.test.Test
import kotlin.test.assertEquals

class HlsVariantsTest {
	@Test
	fun parsesMasterWithoutSplittingQuotedCodecs() {
		val playlist =
			"""
			#EXTM3U
			#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio720",NAME="English"
			#EXT-X-STREAM-INF:BANDWIDTH=1956651,RESOLUTION=1280x534,CODECS="avc1.640028,mp4a.40.2",AUDIO="audio720"
			video720.m3u8
			#EXT-X-STREAM-INF:BANDWIDTH=4676512,AVERAGE-BANDWIDTH=4000000,RESOLUTION=1920x800
			video1080.m3u8
			#EXT-X-STREAM-INF:BANDWIDTH=802195,RESOLUTION=720x300,AUDIO="audio480",SUBTITLES="sub"
			video480.m3u8
			""".trimIndent()

		assertEquals(
			listOf(
				HlsVariant("1280x534", 1956651, 534),
				HlsVariant("1920x800", 4000000, 800),
				HlsVariant("720x300", 802195, 300)
			),
			parseHlsVariants(playlist)
		)
	}

	@Test
	fun parsesMissingOrMalformedResolutionAsUnknownHeight() {
		assertEquals(
			listOf(HlsVariant("Stream 1", 500000, 0), HlsVariant("Stream 2", 900000, 0)),
			parseHlsVariants(
				"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500000\na.m3u8\n" +
					"#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=1920\nb.m3u8"
			)
		)
	}

	@Test
	fun picksHighestBitrateFittingHeight() {
		val sd = HlsVariant("640x360", 800_000, 360)
		val hd = HlsVariant("1920x1080", 5_000_000, 1080)
		val uhd = HlsVariant("3840x2160", 15_000_000, 2160)
		val unknown = HlsVariant("Stream 4", 3_000_000, 0)
		assertEquals(hd, pickHlsVariant(listOf(sd, uhd, hd, unknown), 1080))
		assertEquals(uhd, pickHlsVariant(listOf(sd, uhd, hd), 2160))
		val audio = HlsVariant("Stream 5", 128_000, 0)
		assertEquals(hd, pickHlsVariant(listOf(audio, uhd, hd, unknown), 1080))
		assertEquals(uhd, pickHlsVariant(listOf(uhd, unknown), 720))
		assertEquals(hd, pickHlsVariant(listOf(audio, uhd, hd), 720))
		assertEquals(unknown, pickHlsVariant(listOf(audio, unknown), 720))
		assertEquals(sd, pickHlsVariant(listOf(uhd, hd, sd), 240))
		assertEquals(null, pickHlsVariant(emptyList(), 1080))
	}

	@Test
	fun ignoresMediaPlaylistAndInvalidBitrates() {
		assertEquals(emptyList(), parseHlsVariants("#EXTM3U\n#EXTINF:3,\nsegment.ts"))
		assertEquals(emptyList(), parseHlsVariants("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=99999999999999\nvideo.m3u8"))
	}
}
