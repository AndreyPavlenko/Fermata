#pragma once

#include "EuroLangIdData.h"
#include <algorithm>
#include <array>
#include <deque>
#include <string_view>

struct EuroLangId {
	struct Detection {
		std::string_view lang;
		int margin;
		size_t characters;
		[[nodiscard]] bool confident() const { return characters >= 40 && margin >= 15; }
	};

	static bool valid(std::string_view lang) {
		return std::find(std::begin(euro_lang::codes), std::end(euro_lang::codes), lang) != std::end(euro_lang::codes);
	}

	static Detection detect(std::string_view text) {
		using namespace euro_lang;
		std::array<int, std::size(codes)> score{};
		std::array<uint32_t, 7> hashes{};
		size_t length = 0, characters = 0;
		int greek = 0, cyrillic = 0, latin = 0;
		// High 22 bits identify the gram, low 10 bits hold language and quantized log likelihood.
		const auto feed = [&](uint32_t c) {
			++length;
			for (size_t n = std::min(length, hashes.size()); n; --n) {
				auto &h = hashes[n - 1];
				h = ((n == 1 ? 2166136261u : hashes[n - 2]) ^ c) * 16777619u;
				if (n > 4 && (c != ' ' || n != length)) continue;
				const auto key = h & ~1023u;
				for (auto p = std::lower_bound(std::begin(grams), std::end(grams), key);
						 p != std::end(grams) && (*p & ~1023u) == key; ++p)
					score[(*p >> 5) & 31] += static_cast<int>(*p & 31);
			}
		};
		for (size_t i = 0; i < text.size();) {
			uint32_t c = static_cast<unsigned char>(text[i++]);
			++characters;
			if (c >= 0xc0) {
				int left = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
				c &= 0x3f >> left;
				while (left-- && i < text.size() && (text[i] & 0xc0) == 0x80) c = (c << 6) | (text[i++] & 63);
			}
			if ((c >= 'A' && c <= 'Z') || (c >= 0xc0 && c <= 0xde) || (c >= 0x410 && c <= 0x42f)) c += 32;
			if (c >= 0x400 && c <= 0x40f) c += 80;
			if ((c >= 0x100 && c <= 0x137) || (c >= 0x14a && c <= 0x177) || (c >= 0x218 && c <= 0x21b)) c |= 1;
			if ((c >= 0x139 && c <= 0x148) || (c >= 0x179 && c <= 0x17e)) c += c & 1;
			if (c >= 0x370 && c <= 0x3ff) ++greek;
			else if (c >= 0x400 && c <= 0x4ff) ++cyrillic;
			else if ((c >= 'a' && c <= 'z') || (c >= 0xc0 && c <= 0x24f && c != 0xf7)) ++latin; // Not ÷, nor × folded to it.
			else {
				if (length) feed(' ');
				length = 0;
				continue;
			}
			if (!length) feed(' ');
			feed(c);
		}
		if (length) feed(' ');
		if (greek > std::max(latin, cyrillic)) return {"el", 100, characters};
		int best = 0, second = 0;
		std::string_view language;
		for (size_t i = 0; i < score.size(); ++i) {
			const auto code = codes[i];
			if (code == "el" || (cyrillic > latin) != (code == "uk" || code == "ru" || code == "bg")) continue;
			if (score[i] > best) {
				second = best;
				best = score[i];
				language = code;
			} else second = std::max(second, score[i]);
		}
		return {language, best - second, characters};
	}

	std::string_view resolve(std::string_view text, std::string_view configured) {
		auto result = detect(text);
		if (result.confident()) {
			if (recent.size() == 5) recent.pop_front();
			recent.push_back(result.lang);
			return result.lang;
		}
		for (auto lang : recent)
			if (std::count(recent.begin(), recent.end(), lang) > static_cast<int>(recent.size() / 2)) return lang;
		return valid(configured) ? configured : result.lang;
	}

private:
	std::deque<std::string_view> recent;
};
