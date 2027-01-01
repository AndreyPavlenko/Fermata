#include "TestHarness.h"
#include "ai/stt/parakeet/ParakeetLang.h"

namespace {
std::vector<std::string> sampleVocab() {
	return {
			"<unk>",	 // 0
			"<|de|>",	 // 1
			"<pad>",	 // 2
			"<|ru|>",	 // 3
			"0",			 // 4
			".",			 // 5
			"▁nicht",	 // 6
			"▁Straße", // 7
			"▁Haus",	 // 8
			"▁the",		 // 9
			"▁with",	 // 10
			"▁łódź",	 // 11
			"▁дом",		 // 12
			"▁Дом",		 // 13
			"▁привет", // 14
			"▁їжак",	 // 15
			"▁сыр",		 // 16
			"▁αυτό",	 // 17
			"▁vier",	 // 18
			"▁Vier",	 // 19
			"▁der",		 // 20
			"▁Der",		 // 21
			"▁Hund",	 // 22
			"▁hund",	 // 23
			"▁straße", // 24
			"<blk>",	 // 25 (vocabSize = 25)
	};
}
} // namespace

TEST(parakeetNormalizeLang) {
	CHECK(parakeet::normalizeLang("de") == "de");
	CHECK(parakeet::normalizeLang("de-DE") == "de");
	CHECK(parakeet::normalizeLang(" RU_ru ") == "ru");
	CHECK(parakeet::normalizeLang("deu") == "de");
	CHECK(parakeet::normalizeLang("ger") == "de");
	CHECK(parakeet::normalizeLang("rus") == "ru");
	CHECK(parakeet::normalizeLang("eng-US") == "en");
	CHECK(parakeet::normalizeLang("ell") == "el");
	CHECK(parakeet::normalizeLang("gre") == "el");
	CHECK(parakeet::normalizeLang("cze") == "cs");
	CHECK(parakeet::normalizeLang("dut") == "nl");
	CHECK(parakeet::normalizeLang("").empty());
	CHECK(parakeet::normalizeLang("auto").empty());
	CHECK(parakeet::normalizeLang("AUTO").empty());
	CHECK(parakeet::normalizeLang("ja").empty());
	CHECK(parakeet::normalizeLang("zh-CN").empty());
}

TEST(parakeetLangFilterClassificationAndBias) {
	const auto pieces = sampleVocab();
	CHECK(!parakeet::buildLangFilter(pieces, "auto").active());
	CHECK(!parakeet::buildLangFilter(pieces, "ja").active());

	const auto de = parakeet::buildLangFilter(pieces, "de-DE");
	CHECK(de.active());
	CHECK(de.lang == "de");
	CHECK(de.kind[0] == parakeet::TokKind::Special);
	CHECK(de.kind[3] == parakeet::TokKind::Special);
	CHECK(de.kind[4] == parakeet::TokKind::Neutral); // digit preserved
	CHECK(de.kind[5] == parakeet::TokKind::Neutral); // punctuation preserved
	CHECK(de.kind[6] == parakeet::TokKind::AllowedLetter);
	CHECK(de.kind[7] == parakeet::TokKind::AllowedLetter);
	CHECK(de.kind[9] == parakeet::TokKind::AllowedLetter);
	CHECK(de.kind[11] == parakeet::TokKind::AllowedLetter);
	CHECK(de.kind[12] == parakeet::TokKind::BlockedLetter); // Cyrillic
	CHECK(de.kind[17] == parakeet::TokKind::BlockedLetter); // Greek
	CHECK(de.bias[6] > 0.0f);																// ▁nicht favors de
	CHECK(de.bias[7] > 0.0f);																// ▁Straße has native ß
	CHECK(de.bias[9] < 0.0f);																// ▁the favors en
	CHECK(de.bias[11] < -1.0f);															// ▁łódź foreign diacritics penalized

	const auto ru = parakeet::buildLangFilter(pieces, "ru");
	CHECK(ru.kind[12] == parakeet::TokKind::AllowedLetter);
	CHECK(ru.kind[16] == parakeet::TokKind::AllowedLetter); // ы allowed in ru
	CHECK(ru.kind[15] == parakeet::TokKind::BlockedLetter); // ї blocked in ru
	CHECK(ru.kind[6] == parakeet::TokKind::BlockedLetter);	// Latin blocked in ru
	CHECK(ru.kind[17] == parakeet::TokKind::BlockedLetter); // Greek blocked in ru

	const auto uk = parakeet::buildLangFilter(pieces, "uk");
	CHECK(uk.kind[15] == parakeet::TokKind::AllowedLetter); // ї allowed in uk
	CHECK(uk.kind[16] == parakeet::TokKind::BlockedLetter); // ы blocked in uk

	const auto el = parakeet::buildLangFilter(pieces, "el");
	CHECK(el.kind[17] == parakeet::TokKind::AllowedLetter);
	CHECK(el.kind[6] == parakeet::TokKind::BlockedLetter);
	CHECK(el.kind[12] == parakeet::TokKind::BlockedLetter);
}

TEST(parakeetSelectTokenBayesianPreservation) {
	const auto pieces = sampleVocab();
	const size_t vocabSize = pieces.size() - 1;
	const auto de = parakeet::buildLangFilter(pieces, "de");
	const auto en = parakeet::buildLangFilter(pieces, "en");

	// Blocked Cyrillic beats blank and punctuation: letter mass redistributes to AllowedLetter (▁Haus),
	// not to blank or stray punctuation.
	std::vector<float> scores(vocabSize + 1, -12.0f);
	scores[12] = -1.0f;				 // ▁дом (blocked in de)
	scores[vocabSize] = -3.0f; // <blk>
	scores[5] = -4.5f;				 // . (neutral punctuation)
	scores[8] = -5.0f;				 // ▁Haus (allowed in de)
	CHECK(parakeet::selectToken(scores.data(), vocabSize, nullptr) == 12);
	CHECK(parakeet::selectToken(scores.data(), vocabSize, &de) == 8);

	// Pure silence stays blank.
	std::fill(scores.begin(), scores.end(), -10.0f);
	scores[vocabSize] = 0.0f;
	CHECK(parakeet::selectToken(scores.data(), vocabSize, &de) == static_cast<int>(vocabSize));

	// Equal raw logits on ▁nicht vs ▁the resolve to the configured language.
	std::fill(scores.begin(), scores.end(), -10.0f);
	scores[vocabSize] = -4.0f;
	scores[6] = -1.0f; // ▁nicht
	scores[9] = -1.0f; // ▁the
	CHECK(parakeet::selectToken(scores.data(), vocabSize, &de) == 6);
	CHECK(parakeet::selectToken(scores.data(), vocabSize, &en) == 9);
}

TEST(parakeetHintTrieCaseVariants) {
	const auto pieces = sampleVocab();
	const auto index = parakeet::indexPieces(pieces);
	const auto trie = parakeet::HintTrie::build(pieces, index, {"vier", "der Hund", "straße", "  дом  ", "", "???"});
	CHECK(!trie.empty());

	const auto hasPath = [&](const std::vector<int> &path) {
		int cur = 0;
		for (int id : path) {
			cur = trie.nodes[cur].find(id);
			if (cur < 0) return false;
		}
		return trie.nodes[cur].terminal;
	};
	CHECK(hasPath({18}));			// vier
	CHECK(hasPath({19}));			// Vier
	CHECK(hasPath({20, 22})); // der Hund
	CHECK(hasPath({21, 22})); // Der Hund (internal German noun capital preserved)
	CHECK(hasPath({20, 23})); // der hund
	CHECK(hasPath({24}));			// straße
	CHECK(hasPath({7}));			// Straße
	CHECK(hasPath({12}));			// дом
	CHECK(hasPath({13}));			// Дом (Cyrillic capitalization)
}
