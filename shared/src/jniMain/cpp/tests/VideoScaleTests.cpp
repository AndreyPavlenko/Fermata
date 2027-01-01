#include "TestHarness.h"
#include "player/VideoScale.h"

using fermata::VideoRect;
using fermata::VideoScale;
using fermata::videoScaleFromInt;
using fermata::videoScaleRect;

TEST(scaleFromIntClampsToBestFit) {
	CHECK(videoScaleFromInt(-1) == VideoScale::BestFit);
	CHECK(videoScaleFromInt(0) == VideoScale::BestFit);
	CHECK(videoScaleFromInt(1) == VideoScale::Fill);
	CHECK(videoScaleFromInt(2) == VideoScale::Stretch);
	CHECK(videoScaleFromInt(3) == VideoScale::Original);
	CHECK(videoScaleFromInt(4) == VideoScale::Ratio4x3);
	CHECK(videoScaleFromInt(5) == VideoScale::Ratio16x9);
	CHECK(videoScaleFromInt(6) == VideoScale::BestFit);
	CHECK(videoScaleFromInt(INT32_MIN) == VideoScale::BestFit);
}

TEST(scaleEmptyViewport) {
	for (int s = 0; s <= 5; ++s) {
		CHECK((videoScaleRect(0, 1080, 1920, 1080, videoScaleFromInt(s)) == VideoRect{0, 0, 0, 0}));
		CHECK((videoScaleRect(1920, -1, 1920, 1080, videoScaleFromInt(s)) == VideoRect{0, 0, 0, 0}));
	}
}

TEST(scaleUnknownVideoSize) {
	CHECK((videoScaleRect(1920, 1080, 0, 0, VideoScale::BestFit) == VideoRect{0, 0, 1920, 1080}));
	CHECK((videoScaleRect(1920, 1080, 640, -1, VideoScale::Fill) == VideoRect{0, 0, 1920, 1080}));
	CHECK((videoScaleRect(1920, 1080, 0, 480, VideoScale::Original) == VideoRect{0, 0, 1920, 1080}));
	CHECK((videoScaleRect(1920, 1080, 0, 0, VideoScale::Stretch) == VideoRect{0, 0, 1920, 1080}));
	// Forced ratios do not need the video size.
	CHECK((videoScaleRect(1920, 1080, 0, 0, VideoScale::Ratio4x3) == VideoRect{240, 0, 1440, 1080}));
}

TEST(scaleBestFit) {
	CHECK((videoScaleRect(1920, 1080, 1280, 720, VideoScale::BestFit) == VideoRect{0, 0, 1920, 1080}));
	CHECK((videoScaleRect(1920, 1080, 640, 480, VideoScale::BestFit) == VideoRect{240, 0, 1440, 1080}));
	// Portrait viewport: letterboxed.
	CHECK((videoScaleRect(1080, 1920, 1920, 1080, VideoScale::BestFit) == VideoRect{0, 656, 1080, 607}));
}

TEST(scaleFillCrops) {
	CHECK((videoScaleRect(1920, 1080, 640, 480, VideoScale::Fill) == VideoRect{0, -180, 1920, 1440}));
	CHECK((videoScaleRect(1080, 1920, 1920, 1080, VideoScale::Fill) == VideoRect{-1166, 0, 3413, 1920}));
	CHECK((videoScaleRect(1920, 1080, 1280, 720, VideoScale::Fill) == VideoRect{0, 0, 1920, 1080}));
}

TEST(scaleStretch) {
	CHECK((videoScaleRect(1920, 1080, 640, 480, VideoScale::Stretch) == VideoRect{0, 0, 1920, 1080}));
}

TEST(scaleOriginalCentered) {
	CHECK((videoScaleRect(1920, 1080, 640, 480, VideoScale::Original) == VideoRect{640, 300, 640, 480}));
	CHECK((videoScaleRect(1920, 1080, 3840, 2160, VideoScale::Original) == VideoRect{-960, -540, 3840, 2160}));
}

TEST(scaleForcedRatios) {
	CHECK((videoScaleRect(1920, 1080, 1920, 1080, VideoScale::Ratio4x3) == VideoRect{240, 0, 1440, 1080}));
	CHECK((videoScaleRect(1440, 1080, 640, 480, VideoScale::Ratio16x9) == VideoRect{0, 135, 1440, 810}));
	CHECK((videoScaleRect(1080, 1920, 640, 480, VideoScale::Ratio16x9) == VideoRect{0, 656, 1080, 607}));
}

TEST(scaleExtremesStayPositiveAndInRange) {
	// Degenerate ratios keep at least one pixel.
	CHECK((videoScaleRect(1, 1, 1, 1'000'000, VideoScale::BestFit) == VideoRect{0, 0, 1, 1}));
	CHECK((videoScaleRect(1, 1, 1'000'000, 1, VideoScale::BestFit) == VideoRect{0, 0, 1, 1}));
	// No int32 overflow: the cross products and the cropped size exceed it.
	const VideoRect r = videoScaleRect(INT32_MAX, INT32_MAX / 2, 1, INT32_MAX, VideoScale::Fill);
	CHECK(r.w == INT32_MAX);
	CHECK(r.h == INT32_MAX);
	CHECK(r.x == 0);
	CHECK(r.y == (INT32_MAX / 2 - INT32_MAX) / 2);
	CHECK((videoScaleRect(INT32_MAX, INT32_MAX, INT32_MAX, INT32_MAX, VideoScale::BestFit) ==
				 VideoRect{0, 0, INT32_MAX, INT32_MAX}));
}
