#include "TestHarness.h"
#include "cast/VttMerge.h"

using fermata::subs::Cue;
using fermata::subs::mergeCues;
using fermata::subs::mergeVtt;
using fermata::subs::vttMarkup;
using fermata::subs::vttTimestamp;

TEST(vttMarkupEscapesAndFiltersTags) {
	CHECK(vttMarkup("a & b > c") == "a &amp; b &gt; c");
	CHECK(vttMarkup("a < b") == "a &lt; b");
	CHECK(vttMarkup("<i>it</i> <B>bold</B> <u>u</u>") == "<i>it</i> <b>bold</b> <u>u</u>");
	CHECK(vttMarkup("<font color=\"red\">red</font> <c.yellow>y</c> <v Bob>hi</v>") == "red y hi");
	CHECK(vttMarkup("one\r\n\r\ntwo\n") == "one\ntwo");
	CHECK(vttMarkup("a --> b") == "a --&gt; b");
}

TEST(vttTimestampFormat) {
	CHECK(vttTimestamp(0) == "00:00:00.000");
	CHECK(vttTimestamp(3'723'004) == "01:02:03.004");
}

TEST(mergeSweepsAtomicIntervalsSecondaryAbove) {
	const std::vector<Cue> primary{{0, 2000, "p1"}, {3000, 5000, "p2"}};
	const std::vector<Cue> secondary{{1000, 4000, "s1"}};
	const auto m = mergeCues(primary, secondary);
	CHECK(m == (std::vector<Cue>{{0, 1000, "p1"},
															 {1000, 2000, "<c.yellow>s1</c>\np1"},
															 {2000, 3000, "<c.yellow>s1</c>"},
															 {3000, 4000, "<c.yellow>s1</c>\np2"},
															 {4000, 5000, "p2"}}));
}

TEST(mergeFallsBackToItalicSecondary) {
	const auto m = mergeCues({{0, 1000, "p"}}, {{0, 1000, "two\nlines"}}, false);
	CHECK(m == (std::vector<Cue>{{0, 1000, "<i>two</i>\n<i>lines</i>\np"}}));
}

TEST(mergeSkipsEmptyAndMergesIdentical) {
	// A gap stays out; touching cues of the same text become one.
	const auto m = mergeCues({{0, 1000, "a"}, {1000, 2000, "a"}, {5000, 6000, " "}, {7000, 8000, "b"}}, {});
	CHECK(m == (std::vector<Cue>{{0, 2000, "a"}, {7000, 8000, "b"}}));
	CHECK(mergeCues({{10, 10, "zero"}, {20, 10, "negative"}}, {}).empty());
}

TEST(mergeOrdersOverlappingCuesOfATrackByStart) {
	const auto m = mergeCues({{500, 2000, "late"}, {0, 2000, "early"}}, {});
	CHECK(m == (std::vector<Cue>{{0, 500, "early"}, {500, 2000, "early\nlate"}}));
}

TEST(mergeVttDocument) {
	const std::string vtt = mergeVtt({{1000, 2500, "a & <b>b</b>"}}, {});
	CHECK(vtt == "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\na &amp; <b>b</b>\n\n");
	CHECK(mergeVtt({}, {}) == "WEBVTT\n\n");
}
