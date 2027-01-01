#pragma once

// Subtitle cue reading and H.264 encoding shared by casting and the downloader's subtitle burning.

#include <optional>
#include <vector>

#include <gst/gst.h>

#include "SubtitleCues.h"

// The text buffer arriving on pad as a cue in stream time; none without time, caps or data.
std::optional<subcues::Cue> padCue(GstPad *pad, GstBuffer *buffer);

struct H264Chain {
	std::vector<GstElement *> elements; // converter, 4:2:0 filter, encoder, h264parse; null if missing
	int width;
	int height;
	guint bitrate;
};

// Encodes raw video with the caps s: square pixels within maxHeight, bitrate by height, ~2 s GOP.
H264Chain makeH264Chain(const GstStructure *s, int maxHeight);
