#pragma once

#include "EuroLangId.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace parakeet {
constexpr int blank = 8192;

enum class Script : uint8_t { None, Latin, Cyrillic, Greek };
enum class TokKind : uint8_t { Special, Neutral, AllowedLetter, BlockedLetter };

inline bool isSpecialPiece(int id, std::string_view piece) {
	return id < 3 || (piece.size() >= 3 && piece.front() == '<' && piece.back() == '>');
}

inline uint32_t nextCodepoint(std::string_view s, size_t &i) {
	uint32_t c = static_cast<unsigned char>(s[i++]);
	if (c >= 0xc0) {
		int left = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
		c &= 0x3f >> left;
		while (left-- && i < s.size() && (s[i] & 0xc0) == 0x80) c = (c << 6) | (s[i++] & 63);
	}
	return c;
}

inline void appendUtf8(std::string &out, uint32_t c) {
	if (c < 0x80) out.push_back(static_cast<char>(c));
	else if (c < 0x800) {
		out.push_back(static_cast<char>(0xc0 | (c >> 6)));
		out.push_back(static_cast<char>(0x80 | (c & 0x3f)));
	} else if (c < 0x10000) {
		out.push_back(static_cast<char>(0xe0 | (c >> 12)));
		out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3f)));
		out.push_back(static_cast<char>(0x80 | (c & 0x3f)));
	} else {
		out.push_back(static_cast<char>(0xf0 | (c >> 18)));
		out.push_back(static_cast<char>(0x80 | ((c >> 12) & 0x3f)));
		out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3f)));
		out.push_back(static_cast<char>(0x80 | (c & 0x3f)));
	}
}

inline uint32_t foldLower(uint32_t c) {
	if ((c >= 'A' && c <= 'Z') || (c >= 0xc0 && c <= 0xde && c != 0xd7) || (c >= 0x410 && c <= 0x42f)) return c + 32;
	if (c >= 0x400 && c <= 0x40f) return c + 80;
	if ((c >= 0x100 && c <= 0x137) || (c >= 0x14a && c <= 0x177) || (c >= 0x218 && c <= 0x21b)) return c | 1;
	if ((c >= 0x139 && c <= 0x148) || (c >= 0x179 && c <= 0x17e)) return c + (c & 1);
	if (c == 0x386) return 0x3ac;
	if (c >= 0x388 && c <= 0x38a) return c + 37;
	if (c == 0x38c) return 0x3cc;
	if (c >= 0x38e && c <= 0x38f) return c + 63;
	if (c >= 0x391 && c <= 0x3a9 && c != 0x3a2) return c + 32;
	if (c == 0x490) return 0x491;
	return c;
}

inline uint32_t foldUpper(uint32_t c) {
	if ((c >= 'a' && c <= 'z') || (c >= 0xe0 && c <= 0xfe && c != 0xf7) || (c >= 0x430 && c <= 0x44f)) return c - 32;
	if (c >= 0x450 && c <= 0x45f) return c - 80;
	if ((c >= 0x100 && c <= 0x137) || (c >= 0x14a && c <= 0x177) || (c >= 0x218 && c <= 0x21b)) return c & ~1u;
	if ((c >= 0x139 && c <= 0x148) || (c >= 0x179 && c <= 0x17e)) return c - ((c & 1) == 0);
	if (c == 0x3ac) return 0x386;
	if (c >= 0x3ad && c <= 0x3af) return c - 37;
	if (c == 0x3cc) return 0x38c;
	if (c >= 0x3cd && c <= 0x3ce) return c - 63;
	if (c >= 0x3b1 && c <= 0x3c9 && c != 0x3c2) return c - 32;
	if (c == 0x491) return 0x490;
	return c;
}

inline std::string toLowerUtf8(std::string_view s) {
	std::string out;
	out.reserve(s.size());
	for (size_t i = 0; i < s.size();) appendUtf8(out, foldLower(nextCodepoint(s, i)));
	return out;
}

inline std::string capitalizeFirst(std::string_view s) {
	if (s.empty()) return {};
	size_t i = 0;
	const uint32_t first = foldUpper(nextCodepoint(s, i));
	std::string out;
	out.reserve(s.size() + 2);
	appendUtf8(out, first);
	out.append(s.substr(i));
	return out;
}

/** Supported 2-letter Parakeet code for a BCP-47 or ISO-639-2/3 tag, or empty for auto/unsupported. */
inline std::string normalizeLang(std::string_view tag) {
	while (!tag.empty() && static_cast<unsigned char>(tag.front()) <= ' ') tag.remove_prefix(1);
	while (!tag.empty() && static_cast<unsigned char>(tag.back()) <= ' ') tag.remove_suffix(1);
	const size_t sep = tag.find_first_of("-_");
	if (sep != std::string_view::npos) tag = tag.substr(0, sep);
	std::string code;
	code.reserve(tag.size());
	for (char ch : tag) code.push_back(ch >= 'A' && ch <= 'Z' ? static_cast<char>(ch + 32) : ch);
	if (code.empty() || code == "auto") return {};
	if (EuroLangId::valid(code)) return code;
	static constexpr std::pair<std::string_view, std::string_view> aliases[] = {
			{"bul", "bg"}, {"ces", "cs"}, {"cze", "cs"}, {"dan", "da"}, {"deu", "de"}, {"dut", "nl"}, {"ell", "el"},
			{"eng", "en"}, {"est", "et"}, {"fin", "fi"}, {"fra", "fr"}, {"fre", "fr"}, {"ger", "de"}, {"gre", "el"},
			{"hrv", "hr"}, {"hun", "hu"}, {"ita", "it"}, {"lav", "lv"}, {"lit", "lt"}, {"lvs", "lv"}, {"mlt", "mt"},
			{"nld", "nl"}, {"pol", "pl"}, {"por", "pt"}, {"ron", "ro"}, {"rum", "ro"}, {"rus", "ru"}, {"slk", "sk"},
			{"slo", "sk"}, {"slv", "sl"}, {"spa", "es"}, {"swe", "sv"}, {"ukr", "uk"},
	};
	for (auto [iso3, iso1] : aliases)
		if (code == iso3) return std::string(iso1);
	return {};
}

inline int langIndex(std::string_view lang) {
	for (size_t i = 0; i < std::size(euro_lang::codes); ++i)
		if (euro_lang::codes[i] == lang) return static_cast<int>(i);
	return -1;
}

inline Script langScript(std::string_view lang) {
	if (lang == "el") return Script::Greek;
	if (lang == "bg" || lang == "ru" || lang == "uk") return Script::Cyrillic;
	return Script::Latin;
}

inline Script charScript(uint32_t c) {
	if ((c >= 0x370 && c <= 0x3ff) || (c >= 0x1f00 && c <= 0x1fff)) return Script::Greek;
	if (c >= 0x400 && c <= 0x52f) return Script::Cyrillic;
	if ((c >= 'a' && c <= 'z') || (c >= 0xc0 && c <= 0x24f && c != 0xf7 && c != 0xd7)) return Script::Latin;
	return Script::None;
}

inline bool allowedCyrillicLetter(uint32_t c, std::string_view lang) {
	if (lang == "ru") return c != 0x454 && c != 0x456 && c != 0x457 && c != 0x491; // є і ї ґ
	if (lang == "uk") return c != 0x44b && c != 0x44d && c != 0x451 && c != 0x44a; // ы э ё ъ
	if (lang == "bg")
		return c != 0x44b && c != 0x44d && c != 0x451 && c != 0x454 && c != 0x456 && c != 0x457 && c != 0x491;
	return true;
}

inline bool allowedExtendedLatin(uint32_t c, std::string_view lang) {
	static constexpr std::pair<std::string_view, std::string_view> table[] = {
			{"cs", "áčďéěíňóřšťúůýž"},
			{"da", "æøåé"},
			{"de", "äöüß"},
			{"en", ""},
			{"es", "áéíñóúü"},
			{"et", "äöõüšž"},
			{"fi", "äöå"},
			{"fr", "àâæçéèêëîïôœùûüÿ"},
			{"hr", "čćđšž"},
			{"hu", "áéíóöőúüű"},
			{"it", "àèéìîòóùú"},
			{"lt", "ąčęėįšųūž"},
			{"lv", "āčēģīķļņšūž"},
			{"mt", "ċġħżàèìòù"},
			{"nl", "äëïöüéèê"},
			{"pl", "ąćęłńóśźż"},
			{"pt", "àáâãçéêíóôõú"},
			{"ro", "ăâîșț"},
			{"sk", "áäčďéíĺľňóôŕšťúýž"},
			{"sl", "čšž"},
			{"sv", "åäöé"},
	};
	for (auto [code, chars] : table) {
		if (code != lang) continue;
		for (size_t i = 0; i < chars.size();)
			if (foldLower(nextCodepoint(chars, i)) == c) return true;
		return false;
	}
	return true;
}

struct LangFilter {
	std::vector<TokKind> kind;
	std::vector<float> bias;
	std::string lang;
	[[nodiscard]] bool active() const { return !lang.empty(); }
};

inline LangFilter buildLangFilter(const std::vector<std::string> &pieces, std::string_view tag) {
	LangFilter f;
	f.lang = normalizeLang(tag);
	const int targetIdx = langIndex(f.lang);
	if (targetIdx < 0) {
		f.lang.clear();
		return f;
	}
	const size_t vocabSize = pieces.empty() ? 0 : pieces.size() - 1;
	f.kind.assign(vocabSize, TokKind::Neutral);
	f.bias.assign(vocabSize, 0.0f);
	const Script targetScript = langScript(f.lang);
	constexpr float gramBoost = 1.2f, gramPenalty = 1.2f, diacriticPenalty = -2.5f;

	for (size_t id = 0; id < vocabSize; ++id) {
		const std::string_view tok = pieces[id];
		if (isSpecialPiece(static_cast<int>(id), tok)) {
			f.kind[id] = TokKind::Special;
			continue;
		}
		const bool wordStart = tok.starts_with("▁");
		const std::string_view s = wordStart ? tok.substr(3) : tok;
		bool hasLetter = false, blocked = false, foreignDiacritic = false, nativeDiacritic = false;
		std::vector<uint32_t> cps;
		cps.reserve(s.size() + 2);
		if (wordStart) cps.push_back(' ');
		for (size_t i = 0; i < s.size();) {
			const uint32_t c = foldLower(nextCodepoint(s, i));
			const Script cs = charScript(c);
			if (cs == Script::None) continue;
			hasLetter = true;
			if (cs != targetScript || (cs == Script::Cyrillic && !allowedCyrillicLetter(c, f.lang))) blocked = true;
			else if (cs == Script::Latin && c >= 0xc0) {
				if (allowedExtendedLatin(c, f.lang)) nativeDiacritic = true;
				else foreignDiacritic = true;
			}
			cps.push_back(c);
		}
		if (!hasLetter) {
			f.kind[id] = TokKind::Neutral;
			continue;
		}
		if (blocked) {
			f.kind[id] = TokKind::BlockedLetter;
			continue;
		}
		f.kind[id] = TokKind::AllowedLetter;
		if (foreignDiacritic) {
			f.bias[id] = diacriticPenalty;
			continue;
		}
		if (cps.size() >= 2) {
			std::array<int, std::size(euro_lang::codes)> score{};
			const auto feed = [&](const std::vector<uint32_t> &seq) {
				std::array<uint32_t, 7> hashes{};
				for (size_t pos = 0; pos < seq.size(); ++pos) {
					const uint32_t c = seq[pos];
					const size_t len = pos + 1;
					for (size_t n = std::min(len, hashes.size()); n; --n) {
						auto &h = hashes[n - 1];
						h = ((n == 1 ? 2166136261u : hashes[n - 2]) ^ c) * 16777619u;
						if (n == 1 || (n > 4 && (c != ' ' || n != len))) continue;
						const auto key = h & ~1023u;
						for (auto p = std::lower_bound(std::begin(euro_lang::grams), std::end(euro_lang::grams), key);
								 p != std::end(euro_lang::grams) && (*p & ~1023u) == key; ++p)
							score[(*p >> 5) & 31] += static_cast<int>(*p & 31);
					}
				}
			};
			feed(cps);
			if (wordStart && cps.size() >= 3) {
				cps.push_back(' ');
				feed(cps);
			}
			const int targetScore = score[targetIdx];
			int bestOther = 0;
			for (size_t l = 0; l < score.size(); ++l) {
				if (static_cast<int>(l) != targetIdx && langScript(euro_lang::codes[l]) == targetScript)
					bestOther = std::max(bestOther, score[l]);
			}
			if (targetScore > bestOther)
				f.bias[id] += gramBoost * std::min(1.0f, static_cast<float>(targetScore - bestOther) / 25.0f);
			else if (bestOther > targetScore)
				f.bias[id] -= gramPenalty * std::min(1.0f, static_cast<float>(bestOther - targetScore) / 25.0f);
		}
		if (nativeDiacritic) f.bias[id] += 0.5f * gramBoost;
	}
	return f;
}

/**
 * Bayesian letter-mass-preserving factorization:
 * P(blank) and P(neutral) stay exact, while total letter probability P(letter) is redistributed
 * exclusively across AllowedLetter tokens weighted by exp(score + bias). Blocked wrong-script tokens
 * therefore neither collapse into blank nor into stray punctuation.
 */
struct FactoredLogProbs {
	float logZAll;
	float blankLp;
	float letterOffset;
};

inline FactoredLogProbs factorLogits(const float *scores, size_t vocabSize, const LangFilter *filter) {
	constexpr float negInf = -std::numeric_limits<float>::infinity();
	constexpr float cutoff = -16.0f; // exp(-16) < 1.2e-7, below float32 precision
	const bool active = filter && filter->active() && filter->kind.size() == vocabSize;
	float maxAll = scores[vocabSize];
	float maxLetter = negInf, maxAllowed = negInf;
	for (size_t i = 0; i < vocabSize; ++i) {
		if (scores[i] > maxAll) maxAll = scores[i];
		if (active) {
			const TokKind k = filter->kind[i];
			if (k == TokKind::AllowedLetter || k == TokKind::BlockedLetter) {
				if (scores[i] > maxLetter) maxLetter = scores[i];
				if (k == TokKind::AllowedLetter) {
					const float v = scores[i] + filter->bias[i];
					if (v > maxAllowed) maxAllowed = v;
				}
			}
		}
	}
	double sumAll = (scores[vocabSize] - maxAll > cutoff) ? std::exp(scores[vocabSize] - maxAll) : 0.0;
	double sumLetter = 0.0, sumAllowed = 0.0;
	for (size_t i = 0; i < vocabSize; ++i) {
		if (const float d = scores[i] - maxAll; d > cutoff) sumAll += std::exp(d);
		if (active) {
			const TokKind k = filter->kind[i];
			if (k == TokKind::AllowedLetter || k == TokKind::BlockedLetter) {
				if (const float d = scores[i] - maxLetter; d > cutoff) sumLetter += std::exp(d);
				if (k == TokKind::AllowedLetter) {
					if (const float d = (scores[i] + filter->bias[i]) - maxAllowed; d > cutoff) sumAllowed += std::exp(d);
				}
			}
		}
	}
	const auto logZAll = static_cast<float>(maxAll + std::log(sumAll));
	const float blankLp = scores[vocabSize] - logZAll;
	if (!active || sumLetter <= 0.0 || sumAllowed <= 0.0) return {logZAll, blankLp, -logZAll};
	const double logZLetter = maxLetter + std::log(sumLetter);
	const double logZAllowed = maxAllowed + std::log(sumAllowed);
	return {logZAll, blankLp, static_cast<float>((logZLetter - logZAll) - logZAllowed)};
}

inline int selectToken(const float *scores, size_t vocabSize, const LangFilter *filter) {
	if (!filter || !filter->active() || filter->kind.size() != vocabSize)
		return static_cast<int>(std::max_element(scores, scores + vocabSize + 1) - scores);
	const auto flp = factorLogits(scores, vocabSize, filter);
	int bestId = static_cast<int>(vocabSize);
	float bestLp = flp.blankLp;
	for (size_t i = 0; i < vocabSize; ++i) {
		const TokKind k = filter->kind[i];
		if (k == TokKind::Special || k == TokKind::BlockedLetter) continue;
		const float lp =
				k == TokKind::AllowedLetter ? flp.letterOffset + scores[i] + filter->bias[i] : scores[i] - flp.logZAll;
		if (lp > bestLp) {
			bestLp = lp;
			bestId = static_cast<int>(i);
		}
	}
	return bestId;
}

using FirstByteIndex = std::array<std::vector<int>, 256>;

inline FirstByteIndex indexPieces(const std::vector<std::string> &pieces) {
	FirstByteIndex index;
	const size_t vocabSize = pieces.empty() ? 0 : pieces.size() - 1;
	for (size_t i = 0; i < vocabSize; ++i) {
		if (!pieces[i].empty() && !isSpecialPiece(static_cast<int>(i), pieces[i]))
			index[static_cast<unsigned char>(pieces[i][0])].push_back(static_cast<int>(i));
	}
	return index;
}

inline std::vector<int> tokenizeHint(const std::vector<std::string> &pieces, const FirstByteIndex &index,
																		 std::string_view text) {
	std::string norm;
	norm.reserve(text.size() + 16);
	bool wordStart = true;
	for (char ch : text) {
		if (static_cast<unsigned char>(ch) <= ' ') wordStart = true;
		else {
			if (wordStart) {
				norm += "▁";
				wordStart = false;
			}
			norm.push_back(ch);
		}
	}
	std::vector<int> out;
	for (size_t pos = 0; pos < norm.size();) {
		int bestId = -1;
		size_t bestLen = 0;
		for (int id : index[static_cast<unsigned char>(norm[pos])]) {
			const auto &p = pieces[id];
			if (p.size() > bestLen && pos + p.size() <= norm.size() && norm.compare(pos, p.size(), p) == 0) {
				bestLen = p.size();
				bestId = id;
			}
		}
		if (bestId < 0) return {};
		out.push_back(bestId);
		pos += bestLen;
	}
	return out;
}

struct HintTrie {
	struct Node {
		std::vector<std::pair<int, int>> next;
		bool terminal = false;
		[[nodiscard]] int find(int id) const {
			for (auto [k, v] : next)
				if (k == id) return v;
			return -1;
		}
	};

	std::vector<Node> nodes;
	[[nodiscard]] bool empty() const { return nodes.size() <= 1; }

	void insert(const std::vector<int> &toks) {
		if (toks.empty()) return;
		if (nodes.empty()) nodes.emplace_back();
		int cur = 0;
		for (int id : toks) {
			int nxt = nodes[cur].find(id);
			if (nxt < 0) {
				nxt = static_cast<int>(nodes.size());
				nodes[cur].next.emplace_back(id, nxt);
				nodes.emplace_back();
			}
			cur = nxt;
		}
		nodes[cur].terminal = true;
	}

	static HintTrie build(const std::vector<std::string> &pieces, const FirstByteIndex &index,
												const std::vector<std::string> &hints) {
		HintTrie trie;
		trie.nodes.emplace_back();
		for (const auto &raw : hints) {
			std::string_view s = raw;
			while (!s.empty() && static_cast<unsigned char>(s.front()) <= ' ') s.remove_prefix(1);
			while (!s.empty() && static_cast<unsigned char>(s.back()) <= ' ') s.remove_suffix(1);
			if (s.empty()) continue;
			trie.insert(tokenizeHint(pieces, index, s));
			const std::string cap = capitalizeFirst(s);
			if (cap != s) trie.insert(tokenizeHint(pieces, index, cap));
			const std::string lower = toLowerUtf8(s);
			if (lower != s) {
				trie.insert(tokenizeHint(pieces, index, lower));
				const std::string capLower = capitalizeFirst(lower);
				if (capLower != cap && capLower != lower) trie.insert(tokenizeHint(pieces, index, capLower));
			}
		}
		return trie;
	}
};
} // namespace parakeet
