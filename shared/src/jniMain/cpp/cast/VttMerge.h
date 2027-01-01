#pragma once

// Pure WebVTT for casting: one cue track out of a primary and a secondary subtitle track, as the local layout shows
// them (secondary above, marked), for the sidecar file and the HLS rendition.

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdio>
#include <string>
#include <string_view>
#include <vector>

#include "subtitles/CueStore.h"

namespace fermata::subs {

// Cue text as WebVTT payload: & < > escaped, <i> <b> <u> kept, any other tag dropped, no blank lines (they would end
// the cue). A '<' not starting a tag (e.g. "a < b") is text.
inline std::string vttMarkup(std::string_view text) {
	std::string out;
	out.reserve(text.size());
	for (size_t i = 0; i < text.size(); ++i) {
		const char c = text[i];
		if (c == '<') {
			const size_t end = text.find('>', i);
			std::string_view tag = end == std::string_view::npos ? std::string_view() : text.substr(i + 1, end - i - 1);
			const bool close = tag.starts_with('/');
			if (close) tag.remove_prefix(1);
			if (!tag.empty() && ((tag[0] | 0x20) >= 'a' && (tag[0] | 0x20) <= 'z')) {
				if (tag.size() == 1 && ((tag[0] | 0x20) == 'i' || (tag[0] | 0x20) == 'b' || (tag[0] | 0x20) == 'u'))
					out.append(close ? "</" : "<").append(1, static_cast<char>(tag[0] | 0x20)).append(1, '>');
				i = end;
				continue;
			}
			out += "&lt;";
		} else if (c == '>') {
			out += "&gt;";
		} else if (c == '&') {
			out += "&amp;";
		} else if (c == '\n') {
			if (!out.empty() && out.back() != '\n') out += '\n';
		} else if (c != '\r') {
			out += c;
		}
	}
	while (!out.empty() && out.back() == '\n') out.pop_back();
	return out;
}

// One cue per atomic interval between any two cue boundaries of both tracks: the secondary's lines, each marked
// <c.yellow> (or <i> if !yellow), then the primary's; cues of a track by start. Empty intervals are skipped and
// adjacent identical ones merged.
inline std::vector<Cue> mergeCues(const std::vector<Cue> &primary, const std::vector<Cue> &secondary,
																	bool yellow = true) {
	struct Event {
		uint64_t t;
		bool start;
		int track; // 0 secondary, 1 primary: the line order
		size_t idx;
		std::string text; // markup, starts only
	};
	const std::array<const std::vector<Cue> *, 2> tracks{&secondary, &primary};
	std::vector<Event> events;
	for (int t = 0; t < 2; ++t)
		for (size_t i = 0; i < tracks[t]->size(); ++i) {
			const Cue &c = (*tracks[t])[i];
			std::string m = vttMarkup(c.text);
			if (c.endMs <= c.startMs || m.find_first_not_of(" \t\n") == std::string::npos) continue;
			events.push_back({c.startMs, true, t, i, std::move(m)});
			events.push_back({c.endMs, false, t, i, {}});
		}
	// Ends first: cues touching at t do not overlap.
	std::sort(events.begin(), events.end(),
						[](const Event &a, const Event &b) { return a.t != b.t ? a.t < b.t : a.start < b.start; });
	struct Active {
		uint64_t start;
		size_t idx;
		const std::string *text;
	};
	std::array<std::vector<Active>, 2> active;
	std::vector<Cue> out;
	for (size_t e = 0; e < events.size();) {
		const uint64_t t = events[e].t;
		for (; e < events.size() && events[e].t == t; ++e) {
			const Event &ev = events[e];
			auto &a = active[ev.track];
			if (ev.start) {
				const Active next{(*tracks[ev.track])[ev.idx].startMs, ev.idx, &ev.text};
				a.insert(std::upper_bound(a.begin(), a.end(), next,
																	[](const Active &x, const Active &y) {
																		return x.start != y.start ? x.start < y.start : x.idx < y.idx;
																	}),
								 next);
			} else {
				std::erase_if(a, [&](const Active &x) { return x.idx == ev.idx; });
			}
		}
		if (e == events.size()) break;
		std::string text;
		for (int k = 0; k < 2; ++k)
			for (const Active &c : active[k]) {
				std::string_view s = *c.text;
				while (!s.empty()) {
					const size_t nl = s.find('\n');
					const std::string_view line = s.substr(0, nl);
					s = nl == std::string_view::npos ? std::string_view() : s.substr(nl + 1);
					if (line.find_first_not_of(" \t") == std::string_view::npos) continue;
					if (!text.empty()) text += '\n';
					if (k == 0) text.append(yellow ? "<c.yellow>" : "<i>").append(line).append(yellow ? "</c>" : "</i>");
					else text.append(line);
				}
			}
		if (text.empty()) continue;
		const uint64_t next = events[e].t;
		if (!out.empty() && out.back().endMs == t && out.back().text == text) out.back().endMs = next;
		else out.push_back({t, next, std::move(text)});
	}
	return out;
}

// HH:MM:SS.mmm
inline std::string vttTimestamp(uint64_t ms) {
	char buf[32];
	std::snprintf(buf, sizeof buf, "%02llu:%02llu:%02llu.%03llu", static_cast<unsigned long long>(ms / 3'600'000),
								static_cast<unsigned long long>(ms / 60'000 % 60), static_cast<unsigned long long>(ms / 1000 % 60),
								static_cast<unsigned long long>(ms % 1000));
	return buf;
}

// A cue block with its trailing blank line; c.text is WebVTT payload already.
inline void appendVttCue(std::string &out, const Cue &c) {
	out.append(vttTimestamp(c.startMs)).append(" --> ").append(vttTimestamp(c.endMs)).append(1, '\n');
	out.append(c.text).append("\n\n");
}

// A WebVTT file of mergeCues(primary, secondary, yellow).
inline std::string mergeVtt(const std::vector<Cue> &primary, const std::vector<Cue> &secondary, bool yellow = true) {
	std::string out = "WEBVTT\n\n";
	for (const Cue &c : mergeCues(primary, secondary, yellow)) appendVttCue(out, c);
	return out;
}

} // namespace fermata::subs
