#include "TestHarness.h"
#include "ai/stt/AsrModelPath.h"
#include "ai/stt/SubtitleAssembler.h"
#include <fstream>

namespace {
constexpr auto ignoreWord = [](const Sentence &) {};
}

TEST(subtitleBreaks) {
	SubtitleAssembler a{2000, 10000, 12000, 500, false};
	CHECK(a.holdMs() == 6200);
	a.inferMs = 3000;
	CHECK(a.holdMs() == 2700);
	a.inferMs = 500;
	std::vector<Sentence> words{{"Yes,", 0, 300}, {"we", 400, 600}, {"can", 1300, 1400}};
	CHECK(whisper_text::chooseBreakIndex(words, 3, 1) == 1);
	std::vector<Sentence> out;
	a.assemble(words, out, 0, 3400 * 16, false, ignoreWord);
	CHECK(out.empty());
	CHECK(a.tentative.size() == 3);
	words.push_back({"finish.", 3600, 3900});
	a.assemble(words, out, 0, 4000 * 16, true, ignoreWord);
	REQUIRE(out.size() == 1);
	CHECK(out.front().text == "Yes, we can finish.");
	std::string text(399, 'a');
	a.assemble({{text, 4000, 9000}, {".", 9100, 9200}}, out, 4000, 6000 * 16, true, ignoreWord);
	REQUIRE(out.size() == 2);
	CHECK(out.back().text == text + ".");
}

TEST(subtitleKeepsSpeechUntilHardPause) {
	SubtitleAssembler a{2000, 10000, 12000, 500, false};
	SpeechWindow vad;
	std::vector<Sentence> out;
	for (int i = 0; i < 32; ++i) vad.append(true);
	const auto keep = a.assemble({{"Hello.", 200, 980}}, out, 0, vad.analyzed, false, ignoreWord);
	CHECK(out.empty());
	vad.retain(vad.analyzed, keep);
	CHECK(!vad.speechEnds.empty());
	for (int i = 0; i < 78; ++i) {
		vad.append(false);
		CHECK(!vad.skip(a));
		CHECK(!vad.hardPause());
	}
	vad.append(false);
	CHECK(vad.hardPause());
	vad.retain(vad.analyzed, SpeechWindow::preRoll);
	CHECK(!vad.skip(a));
	a.assemble({}, out, 0, 3600 * 16, true, ignoreWord);
	REQUIRE(out.size() == 1);
	CHECK(out.front().text == "Hello.");
	CHECK(vad.skip(a));
}

TEST(liveShortPhraseDoesNotWaitPastPlayback) {
	// An unfinished phrase must not disappear behind playback while waiting for a fourth word.
	for (size_t step : {2000, 3000}) {
		SubtitleAssembler a{step, 10000, 12000, 500, false};
		std::vector<Sentence> out;
		const std::vector<Sentence> words{{"Die", 1000, 2000}, {"erste", 3800, 4500}, {"Frage", 6000, 6900}};
		for (size_t end = 8000; end < 11000 && out.empty(); end += step) {
			a.assemble(words, out, 0, end * 16, false, ignoreWord);
			if (!out.empty()) CHECK(end + a.inferMs + 500 < out.front().start + a.lookaheadMs);
		}
		REQUIRE(out.size() == 1);
		CHECK(out.front().text == "Die erste Frage");
	}
}

TEST(subtitleTdtOverlapAndLanguageChange) {
	SubtitleAssembler a{2000, 10000, 12000, 500, false};
	std::vector<Sentence> out;
	a.assemble({{"Ein", 0, 200}, {"Verbotsverfahren.", 240, 1600}, {"Weiter", 1900, 2400}}, out, 0, 4600 * 16, false,
						 ignoreWord, true);
	REQUIRE(out.size() == 1);
	a.assemble({{"Verfahren.", 600, 1660}, {"Now", 4100, 4400}, {"what?", 4400, 4700}}, out, 500, 4500 * 16, true,
						 ignoreWord, true);
	REQUIRE(out.size() == 2);
	CHECK(out.back().text == "Weiter Now what?");
	CHECK(out.front().end <= out.back().start);
}

TEST(subtitleSentenceEnds) {
	using whisper_text::isSentenceEnd;
	CHECK(isSentenceEnd("0."));
	CHECK(!isSentenceEnd("3."));
	SubtitleAssembler a{2000, 20000, 12000, 500, false};
	std::vector<Sentence> out;
	// A period needs 3 s of right context: the next pass may continue the sentence.
	a.assemble({{"Zwei", 0, 400}, {"Siege.", 400, 1000}}, out, 0, 2000 * 16, false, ignoreWord, true);
	CHECK(out.empty());
	a.assemble(
			{{"Zwei", 0, 400}, {"Siege.", 400, 1000}, {"nach", 1900, 2100}, {"Spielen.", 2100, 2600}, {"Dann", 2700, 2900}},
			out, 0, 4000 * 16, false, ignoreWord, true);
	CHECK(out.empty());
	a.assemble(
			{{"Zwei", 0, 400}, {"Siege.", 400, 1000}, {"über", 1900, 2100}, {"Spiele.", 2100, 2600}, {"Dann", 2700, 2900}},
			out, 0, 6000 * 16, false, ignoreWord, true);
	REQUIRE(out.size() == 1);
	CHECK(out.front().text == "Zwei Siege über Spiele.");
}

TEST(subtitleRestoresLostSpeech) {
	SubtitleAssembler a{2000, 20000, 12000, 500, false};
	std::vector<Sentence> out;
	a.assemble({{"Eins", 0, 400}, {"zwei", 400, 1000}, {"drei", 1100, 2000}, {"vier", 2100, 3000}, {"Welt.", 3800, 4000}},
						 out, 0, 4000 * 16, false, ignoreWord, true);
	a.assemble({{"Eins", 0, 400}, {"fünf.", 3900, 4400}}, out, 0, 8000 * 16, false, ignoreWord, true);
	REQUIRE(out.size() == 1);
	CHECK(out.front().text == "Eins zwei drei vier fünf.");
}

TEST(subtitleKeepsUnrecognizedSpeech) {
	SubtitleAssembler a{2000, 20000, 12000, 500, false};
	std::vector<Sentence> out;
	CHECK(a.assemble({}, out, 0, 6000 * 16, false, ignoreWord) == 6000 * 16);
	CHECK(a.assemble({}, out, 0, 14000 * 16, false, ignoreWord) == 12000 * 16);
}

TEST(subtitleOverlapAlignment) {
	const auto rest = [](std::vector<Sentence> words, const std::vector<Sentence> &pending) {
		const std::deque<std::string> tail{"das", "hat", "viel", "spaß", "gemacht"};
		whisper_text::dropRepeated(words, tail, pending, 5000, 5000);
		std::string text;
		for (const auto &w : words) whisper_text::appendWord(text, w.text);
		return text;
	};
	const std::vector<Sentence> pending{{"Als", 5100, 5300}, {"die", 5300, 5400}, {"Kinder", 5400, 5900}};
	// The overlap was skipped and its time given to the new words.
	CHECK(rest({{"Als", 3500, 4000}, {"die", 4000, 4200}, {"Kinder", 4200, 4800}, {"gehen", 4800, 5600}}, pending) ==
				"Als die Kinder gehen");
	CHECK(rest({{"hat", 3500, 3700},
							{"viel", 3700, 4000},
							{"Spass", 4000, 4400},
							{"gemacht.", 4400, 5400},
							{"Als", 5400, 5500}},
						 pending) == "Als");
	CHECK(
			rest({{"Ja.", 5100, 5300}, {"Das", 9000, 9200}, {"hat", 9200, 9400}, {"viel", 9400, 9600}, {"Spaß", 9600, 9900}},
					 {}) == "Ja. Das hat viel Spaß");
}

TEST(asrPathDispatch) {
	namespace fs = std::filesystem;
	auto dir = fs::temp_directory_path() /
						 ("fermata-asr-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
	REQUIRE(fs::create_directory(dir));
	CHECK(!isParakeetModelPath({}));
	CHECK(!isParakeetModelPath(dir));
	std::ofstream(dir / "ggml.bin").put(' ');
	CHECK(!isParakeetModelPath(dir / "ggml.bin"));
	std::ofstream(dir / "encoder-model.int8.onnx").put(' ');
	CHECK(isParakeetModelPath(dir));
	fs::remove_all(dir);
}
