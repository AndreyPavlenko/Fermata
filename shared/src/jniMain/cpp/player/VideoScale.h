#pragma once

// Video scaling modes, ids shared with Kotlin me.aap.fermata.player.VideoScale.id.

#include <algorithm>
#include <cstdint>

namespace fermata {

enum class VideoScale : int32_t {
	BestFit,	 // preserve aspect ratio, fit inside the viewport
	Fill,			 // preserve aspect ratio, cover the viewport (center-crop)
	Stretch,	 // the whole viewport, aspect ratio ignored
	Original,	 // 1:1 display size, centered
	Ratio4x3,	 // forced 4:3, fit inside the viewport
	Ratio16x9, // forced 16:9, fit inside the viewport
};

struct VideoRect {
	int32_t x, y, w, h;
	bool operator==(const VideoRect &) const = default;
};

inline VideoScale videoScaleFromInt(int32_t v) {
	return v >= 0 && v <= static_cast<int32_t>(VideoScale::Ratio16x9) ? static_cast<VideoScale>(v) : VideoScale::BestFit;
}

// Video area in a winW x winH viewport for the vidW x vidH display size (<= 0: unknown), centered: the same for
// bottom-up and top-down origins. May exceed the viewport (Fill, Original); the caller clips.
inline VideoRect videoScaleRect(int32_t winW, int32_t winH, int32_t vidW, int32_t vidH, VideoScale scale) {
	if (winW <= 0 || winH <= 0) return {0, 0, 0, 0};
	int64_t arW = vidW, arH = vidH;
	switch (scale) {
	case VideoScale::Stretch:
		return {0, 0, winW, winH};
	case VideoScale::Ratio4x3:
		arW = 4, arH = 3;
		break;
	case VideoScale::Ratio16x9:
		arW = 16, arH = 9;
		break;
	default:
		if (vidW <= 0 || vidH <= 0) return {0, 0, winW, winH};
	}
	int64_t w = vidW, h = vidH;
	if (scale != VideoScale::Original) {
		// The viewport is wider than the video: BestFit fits the height, Fill the width.
		if ((int64_t{winW} * arH > int64_t{winH} * arW) != (scale == VideoScale::Fill)) {
			h = winH;
			w = h * arW / arH;
		} else {
			w = winW;
			h = w * arH / arW;
		}
	}
	w = std::clamp<int64_t>(w, 1, INT32_MAX);
	h = std::clamp<int64_t>(h, 1, INT32_MAX);
	return {static_cast<int32_t>((winW - w) / 2), static_cast<int32_t>((winH - h) / 2), static_cast<int32_t>(w),
					static_cast<int32_t>(h)};
}

} // namespace fermata
