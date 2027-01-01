#pragma once

// Pure cue handling: normalization of demuxed subtitle payloads into pango
// markup and its conversion to plain text.

#include <algorithm>
#include <cassert>
#include <cstdint>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace subcues {

struct Cue {
	uint64_t start;
	uint64_t end;
	std::string text; // pango markup
};

enum class Format { Markup, Plain, Ass };

inline std::string escape(std::string_view s) {
	std::string out;
	out.reserve(s.size());
	for (char c : s) {
		switch (c) {
		case '<':
			out += "&lt;";
			break;
		case '>':
			out += "&gt;";
			break;
		case '&':
			out += "&amp;";
			break;
		case '"':
			out += "&quot;";
			break;
		case '\'':
			out += "&apos;";
			break;
		default:
			out += c;
		}
	}
	return out;
}

// Matroska ASS block: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,
// Effect,Text. Override tags {..} are dropped, \N \n become newlines.
inline std::string assText(std::string_view s) {
	for (int commas = 0; commas < 8; commas++) {
		size_t i = s.find(',');
		if (i == std::string_view::npos) break;
		s.remove_prefix(i + 1);
	}
	std::string out;
	for (size_t i = 0; i < s.size(); i++) {
		if (s[i] == '{') {
			size_t end = s.find('}', i);
			if (end == std::string_view::npos) break;
			i = end;
		} else if (s[i] == '\\' && i + 1 < s.size() && (s[i + 1] == 'N' || s[i + 1] == 'n' || s[i + 1] == 'h')) {
			out += s[++i] == 'h' ? ' ' : '\n';
		} else {
			out += s[i];
		}
	}
	return out;
}

inline std::string normalize(std::string_view raw, Format format) {
	std::string text = format == Format::Ass		 ? escape(assText(raw))
										 : format == Format::Plain ? escape(raw)
																							 : std::string(raw);
	std::erase(text, '\r');
	const auto blank = [](char c) { return c == '\n' || c == ' ' || !c; };
	while (!text.empty() && blank(text.back())) text.pop_back();
	text.erase(text.begin(), std::find_if_not(text.begin(), text.end(), blank));
	return text;
}

// Pango markup to plain text: tags dropped, escape() entities decoded.
inline std::string plain(std::string_view markup) {
	static constexpr std::pair<std::string_view, char> entities[] = {
			{"&lt;", '<'}, {"&gt;", '>'}, {"&amp;", '&'}, {"&quot;", '"'}, {"&apos;", '\''}};
	std::string out;
	out.reserve(markup.size());
	for (size_t i = 0; i < markup.size(); i++) {
		const std::string_view rest = markup.substr(i);
		if (markup[i] == '<') {
			const size_t end = markup.find('>', i);
			if (end == std::string_view::npos) break;
			i = end;
		} else if (const auto e = std::find_if(std::begin(entities), std::end(entities),
																					 [&](const auto &e) { return rest.starts_with(e.first); });
							 e != std::end(entities)) {
			out += e->second;
			i += e->first.size() - 1;
		} else {
			out += markup[i];
		}
	}
	return out;
}

// hlsdemux2 (1.24) turns a CRLF inside a WebVTT cue into a blank line, ending
// the cue early. Blocks without a timing line are invalid WebVTT, so such an
// orphan block following a cue is joined back to it. Returns an empty string
// if there is nothing to join, allocating only then.
// shortcut: only LF line ends are handled; add "\r\n\r\n" if CRLF ever reaches here.
inline std::string joinOrphanCueLines(std::string_view vtt) {
	std::string out;
	bool inCue = false, joined = false;
	for (size_t pos = 0; pos <= vtt.size();) {
		size_t end = std::min(vtt.find("\n\n", pos), vtt.size());
		std::string_view block = vtt.substr(pos, end - pos);
		const bool cue = block.find("-->") != std::string_view::npos;
		const bool orphan = inCue && !cue && !block.empty() && !block.starts_with("NOTE") && !block.starts_with("STYLE") &&
												!block.starts_with("REGION");
		if (orphan && !joined) {
			joined = true;
			out.reserve(vtt.size());
			out = vtt.substr(0, pos - 2); // the input up to here is unchanged
		}
		if (joined) {
			out += orphan ? "\n" : "\n\n";
			out += block;
		}
		if (!orphan) inCue = cue;
		pos = end + 2;
	}
	return out;
}

#ifndef NDEBUG
[[maybe_unused]] inline const bool joinSelfCheck = [] {
	assert(joinOrphanCueLines("WEBVTT\n\n00:01.000 --> 00:02.000\nA\n\nB\n\n00:03.000 --> 00:04.000\nC") ==
				 "WEBVTT\n\n00:01.000 --> 00:02.000\nA\nB\n\n00:03.000 --> 00:04.000\nC");
	assert(joinOrphanCueLines("WEBVTT\n\n00:01.000 --> 00:02.000\nA\n\nNOTE x").empty());
	assert(joinOrphanCueLines("WEBVTT\n\n00:01.000 --> 00:02.000\nA\n\n00:03.000 --> 00:04.000\nB\n").empty());
	return true;
}();
#endif

} // namespace subcues
