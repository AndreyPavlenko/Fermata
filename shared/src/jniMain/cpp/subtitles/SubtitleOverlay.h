#pragma once

// Text subtitles of a CueStore over video: the cues of a primary (white, bottom) and a secondary (yellow, above it)
// track active at the video stream time. Called on the video streaming thread under a leaf lock (taken before the
// store's); never calls into the player.

#include <gst/video/video.h>

#include <array>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "CueStore.h"

namespace fermata::subs {

class SubtitleOverlay {
public:
	SubtitleOverlay() = default;
	~SubtitleOverlay();
	SubtitleOverlay(const SubtitleOverlay &) = delete;
	SubtitleOverlay &operator=(const SubtitleOverlay &) = delete;

	// The tracks shown (store keys, empty = none) of store (null = none). Any thread.
	void setTracks(std::shared_ptr<CueStore> store, std::string primary, std::string secondary);
	// Font size in percent of the default. Any thread.
	void setScale(int percent);
	// Renders through overlaycomposition's "caps-changed" and "draw" signals at the downstream window size: a cached
	// composition while nothing changed, none without text (passthrough). This must outlive the element's streaming.
	void connect(GstElement *overlaycomposition);

private:
	struct Track {
		std::string key;
		std::vector<Cue> cues; // by start
		uint64_t generation = 0;
		size_t next = 0; // store index read up to
	};

	// Caller holds m. Reads new cues, then the texts active at tMs; sets redraw if they changed.
	void update(uint64_t tMs);
	// Caller holds m.
	void render();

	std::mutex m;
	std::shared_ptr<CueStore> store;
	uint64_t version = UINT64_MAX; // store version read
	std::array<Track, 2> tracks;
	std::array<std::string, 2> texts; // active plain text: primary, secondary
	uint64_t from = 0, until = 0;			// [from, until) ms where texts stay valid
	int scale = 100;
	bool redraw = true;
	GstVideoInfo video{};
	unsigned windowWidth = 0, windowHeight = 0;				 // 0 = the video size
	GstVideoOverlayComposition *composition = nullptr; // of texts, null if none
};

} // namespace fermata::subs
