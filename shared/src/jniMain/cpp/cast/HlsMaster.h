#pragma once

// Pure fMP4 HLS master playlist of a cast session: video/playlist.m3u8 (or audio only), an audio rendition
// (audio/playlist.m3u8) and a WebVTT subtitle rendition (subs/playlist.m3u8).

#include <cstdint>
#include <string>

namespace fermata::cast {

struct HlsMaster {
	bool video = false;
	bool audio = false;
	std::string videoCodec; // RFC 6381, required with video
	int width = 0, height = 0;
	uint32_t videoBitrate = 0; // nominal
	uint32_t audioBitrate = 0;
	bool subtitles = false;
	std::string subtitlesLang; // BCP 47, empty = unknown
};

// Empty while not complete: no stream, or video without its codec.
inline std::string writeMasterPlaylist(const HlsMaster &m) {
	if (!(m.video || m.audio) || (m.video && m.videoCodec.empty())) return {};
	std::string codecs = m.video ? m.videoCodec : "";
	if (m.audio) codecs += std::string(m.video ? "," : "") + "mp4a.40.2";
	std::string s = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n";
	if (m.video && m.audio)
		s += "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio/"
				 "playlist.m3u8\"\n";
	if (m.subtitles) {
		s += R"(#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="Subtitles",DEFAULT=YES,AUTOSELECT=YES,FORCED=NO,)";
		if (!m.subtitlesLang.empty()) s += "LANGUAGE=\"" + m.subtitlesLang + "\",";
		s += "URI=\"subs/playlist.m3u8\"\n";
	}
	// Peak bandwidth: a nominal video bitrate plus a quarter.
	const uint64_t bandwidth =
			(m.video ? uint64_t{m.videoBitrate} + m.videoBitrate / 4 : 0) + (m.audio ? m.audioBitrate : 0);
	s += "#EXT-X-STREAM-INF:BANDWIDTH=" + std::to_string(bandwidth) + ",CODECS=\"" + codecs + "\"";
	if (m.video) s += ",RESOLUTION=" + std::to_string(m.width) + "x" + std::to_string(m.height);
	if (m.video && m.audio) s += ",AUDIO=\"a\"";
	if (m.subtitles) s += ",SUBTITLES=\"s\"";
	s += m.video ? "\nvideo/playlist.m3u8\n" : "\naudio/playlist.m3u8\n";
	return s;
}

} // namespace fermata::cast
