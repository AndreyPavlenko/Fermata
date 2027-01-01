#include "TestHarness.h"
#include "cast/HlsMaster.h"

using fermata::cast::HlsMaster;
using fermata::cast::writeMasterPlaylist;

TEST(masterIncompleteIsEmpty) {
	CHECK(writeMasterPlaylist({}).empty());
	HlsMaster m;
	m.video = true;
	CHECK(writeMasterPlaylist(m).empty()); // codec unknown yet
}

TEST(masterVideoAndAudio) {
	HlsMaster m{true, true, "avc1.640028", 1920, 1080, 4'000'000, 192'000, false, ""};
	CHECK(writeMasterPlaylist(m) ==
				"#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
				"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio/playlist.m3u8\"\n"
				"#EXT-X-STREAM-INF:BANDWIDTH=5192000,CODECS=\"avc1.640028,mp4a.40.2\",RESOLUTION=1920x1080,AUDIO=\"a\"\n"
				"video/playlist.m3u8\n");
}

TEST(masterAudioOnly) {
	HlsMaster m;
	m.audio = true;
	m.audioBitrate = 192'000;
	CHECK(writeMasterPlaylist(m) == "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
																	"#EXT-X-STREAM-INF:BANDWIDTH=192000,CODECS=\"mp4a.40.2\"\naudio/playlist.m3u8\n");
}

TEST(masterSubtitleRendition) {
	HlsMaster m{true, false, "hvc1.1.6.L150.90", 1280, 720, 1'000'000, 0, true, "en"};
	CHECK(writeMasterPlaylist(m) ==
				"#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
				"#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"Subtitles\",DEFAULT=YES,AUTOSELECT=YES,FORCED=NO,"
				"LANGUAGE=\"en\",URI=\"subs/playlist.m3u8\"\n"
				"#EXT-X-STREAM-INF:BANDWIDTH=1250000,CODECS=\"hvc1.1.6.L150.90\",RESOLUTION=1280x720,SUBTITLES=\"s\"\n"
				"video/playlist.m3u8\n");
	m.subtitlesLang.clear();
	CHECK(writeMasterPlaylist(m).find("LANGUAGE") == std::string::npos);
}
