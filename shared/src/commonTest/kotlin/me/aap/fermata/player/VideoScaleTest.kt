package me.aap.fermata.player

import kotlin.test.Test
import kotlin.test.assertEquals

class VideoScaleTest {
	@Test
	fun emptyViewportIsEmpty() = VideoScale.entries.forEach {
		assertEquals(0f to 0f, it.visibleSize(0f, 100f, 640, 480))
		assertEquals(0f to 0f, it.visibleSize(100f, -1f, 640, 480))
	}

	@Test
	fun fillAndStretchCoverViewport() {
		assertEquals(800f to 600f, VideoScale.Fill.visibleSize(800f, 600f, 1920, 1080))
		assertEquals(800f to 600f, VideoScale.Stretch.visibleSize(800f, 600f, 1920, 1080))
	}

	@Test
	fun bestFitKeepsVideoAspect() {
		assertEquals(800f to 450f, VideoScale.BestFit.visibleSize(800f, 600f, 1920, 1080))
		assertEquals(400f to 600f, VideoScale.BestFit.visibleSize(800f, 600f, 1080, 1620))
		// Unknown size: the whole viewport.
		assertEquals(800f to 600f, VideoScale.BestFit.visibleSize(800f, 600f, 0, 1080))
	}

	@Test
	fun originalClampedToViewport() {
		assertEquals(640f to 480f, VideoScale.Original.visibleSize(800f, 600f, 640, 480))
		assertEquals(800f to 600f, VideoScale.Original.visibleSize(800f, 600f, 1920, 1080))
		assertEquals(800f to 600f, VideoScale.Original.visibleSize(800f, 600f, 0, 0))
	}

	@Test
	fun fixedRatiosIgnoreVideoSize() {
		assertEquals(800f to 600f, VideoScale.Ratio4x3.visibleSize(1000f, 600f, 1920, 1080))
		assertEquals(800f to 600f, VideoScale.Ratio4x3.visibleSize(800f, 900f, 0, 0))
		assertEquals(800f to 450f, VideoScale.Ratio16x9.visibleSize(800f, 600f, 640, 480))
		assertEquals(1600f to 900f, VideoScale.Ratio16x9.visibleSize(2000f, 900f, 0, 0))
	}
}
