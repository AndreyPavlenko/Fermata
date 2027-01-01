#pragma once

#include <algorithm>
#include <cctype>
#include <cstddef>
#include <deque>
#include <initializer_list>
#include <string>
#include <string_view>
#include <vector>

// Whisper-independent text helpers; W is any word type with text, start and end (ms).
namespace whisper_text {

inline std::string normWord(std::string_view w) {
	std::string r;
	for (unsigned char c : w)
		if (std::isalnum(c) || c >= 0x80) r += static_cast<char>(std::tolower(c));
	return r;
}

inline std::string_view trimEnd(std::string_view t) {
	while (!t.empty() && std::isspace(static_cast<unsigned char>(t.back()))) t.remove_suffix(1);
	return t;
}

inline bool endsWithAny(std::string_view t, std::initializer_list<std::string_view> ends) {
	return std::any_of(ends.begin(), ends.end(), [t](auto e) { return t.ends_with(e); });
}

inline bool isSentenceEnd(std::string_view t) {
	for (bool more = true; more;) {
		t = trimEnd(t);
		more = false;
		for (std::string_view c : {"\"", "'", ")", "]", "”", "’", "»"})
			if (t.ends_with(c)) {
				t.remove_suffix(c.size());
				more = true;
				break;
			}
	}
	if (endsWithAny(t, {"。", "？", "！"})) return true;
	if (t.empty()) return false;
	if (t.back() == '?' || t.back() == '!') return true;
	if (t.back() != '.') return false;
	t.remove_suffix(1);
	auto w = t.substr(t.find_last_of(" \t\r\n\"'([") + 1);
	if (w.empty()) return true;
	if (w.find('.') != std::string_view::npos || (w.size() == 1 && std::isalpha(static_cast<unsigned char>(w[0]))))
		return false; // Ellipsis or abbreviation: "...", "z.B.", "B."
	if (w.size() <= 2 && w != "0" && std::all_of(w.begin(), w.end(), [](unsigned char c) { return std::isdigit(c); }))
		return false; // Ordinal: "am 3. Mai"
	constexpr std::string_view abbreviations[] = {"Dr", "Mr", "Mrs", "Ms", "Prof", "Nr", "ca", "bzw", "usw", "etc", "St"};
	return std::ranges::find(abbreviations, w) == std::ranges::end(abbreviations);
}

inline bool isClauseEnd(std::string_view t) {
	return endsWithAny(trimEnd(t), {",", ";", ":", "—", "–", "，", "；", "："});
}

// Collapses n-grams (1..6 words) repeated 3+ times in a row to one occurrence, with
// the trailing partial cycle: "in Europa, in Europa, in Europa, in" -> "in Europa,".
template <class W> bool collapseRepetitions(std::vector<W> &words) {
	std::vector<std::string> n;
	n.reserve(words.size());
	for (auto &w : words) n.push_back(normWord(w.text));
	const auto at = [](auto &v, size_t i) { return v.begin() + static_cast<ptrdiff_t>(i); };
	bool hit = false;
	for (size_t i = 0; i < n.size(); ++i) {
		if (n[i].empty()) continue;
		for (size_t p = 1; p <= 6 && i + 3 * p <= n.size(); ++p) {
			size_t end = i + p;
			while (end + p <= n.size() && std::equal(at(n, i), at(n, i + p), at(n, end))) end += p;
			if (end - i < 3 * p) continue;
			for (size_t k = 0; k < p && end < n.size() && n[end] == n[i + k]; ++k) ++end;
			words.erase(at(words, i + p), at(words, end));
			n.erase(at(n, i + p), at(n, end));
			hit = true;
			break;
		}
	}
	return hit;
}

// Normalized words equal or differing by a boundary mishearing/respelling:
// "schlechend" ~ "schlecht", "transskandal" ~ "transkandal".
inline bool similarWord(std::string_view a, std::string_view b) {
	if (a == b) return true;
	const size_t n = std::min(a.size(), b.size()), m = std::max(a.size(), b.size());
	if (n < 4 || m - n > 3) return false;
	size_t pre = 0;
	while (pre < n && a[pre] == b[pre]) ++pre;
	if (pre >= std::max<size_t>(4, n * 2 / 3)) return true;
	std::vector<size_t> row(b.size() + 1);
	for (size_t j = 0; j <= b.size(); ++j) row[j] = j;
	for (size_t i = 1; i <= a.size(); ++i) {
		size_t diag = row[0];
		row[0] = i;
		for (size_t j = 1; j <= b.size(); ++j) {
			const size_t up = row[j];
			row[j] = std::min({up + 1, row[j - 1] + 1, diag + (a[i - 1] != b[j - 1])});
			diag = up;
		}
	}
	return row.back() <= 2;
}

// Drops leading words that re-decode the end of the committed text. The words are aligned
// (Smith-Waterman) with the committed tail followed by pending, the previous pass's
// uncommitted words, so a skipped or misheard overlap still finds the boundary. Without an
// alignment drops words inside the re-decoded audio (ending by overlapEndMs) well before
// the possibly overshot committedEnd.
template <class W>
void dropRepeated(std::vector<W> &words, const std::deque<std::string> &tail, const std::vector<W> &pending,
									size_t committedEnd, size_t overlapEndMs) {
	if (tail.empty()) return;
	std::vector<std::string> ref(tail.begin(), tail.end()), lead;
	for (size_t i = 0; i < std::min<size_t>(pending.size(), 12); ++i) ref.push_back(normWord(pending[i].text));
	for (size_t i = 0; i < std::min<size_t>(words.size(), 48); ++i) lead.push_back(normWord(words[i].text));
	const size_t done = tail.size(), cols = ref.size() + 1;
	std::vector<int> score((lead.size() + 1) * cols);
	int best = 0;
	size_t bi = 0, bj = 0;
	for (size_t i = 1; i <= lead.size(); ++i) {
		// The same phrase said again later is new speech.
		const bool later = words[i - 1].start > committedEnd + 3000;
		for (size_t j = 1; j < cols; ++j) {
			const auto &a = lead[i - 1], &b = ref[j - 1];
			const int match = a.empty() || b.empty() || (later && j <= done) ? -1 : a == b ? 3 : similarWord(a, b) ? 2 : -1;
			auto &s = score[i * cols + j];
			s = std::max(
					{0, score[(i - 1) * cols + j - 1] + match, score[(i - 1) * cols + j] - 1, score[i * cols + j - 1] - 1});
			if (s > best) best = s, bi = i, bj = j;
		}
	}
	const auto drop = [&](size_t n) { words.erase(words.begin(), words.begin() + n); };
	if (best >= 6) {
		// The new words covering committed ones end at the last cell in the committed columns.
		size_t next = bi, col = bj;
		while (bj > done && score[bi * cols + bj]) {
			const int s = score[bi * cols + bj];
			next = bi, col = bj;
			if (s == score[bi * cols + bj - 1] - 1) --bj;
			else if (s == score[(bi - 1) * cols + bj] - 1) --bi;
			else --bi, --bj;
		}
		if (bj > done) { // Starts in pending: what precedes it covers its skipped words first.
			const size_t skipped = col - 1 - done, before = next - 1;
			return drop(before > skipped ? before - skipped : 0);
		}
		if (bj == done) {
			// Words inserted after the last committed one are new.
			while (bi && score[bi * cols + bj] && score[bi * cols + bj] == score[(bi - 1) * cols + bj] - 1) --bi;
			return drop(bi);
		}
		// Ends before the last committed words: the next ones re-decode them if inside the overlap.
		size_t n = bi;
		for (size_t left = done - bj; left && n < words.size() && words[n].start + 100 < committedEnd; --left) ++n;
		return drop(n);
	}
	if (!lead.empty() && words[0].start <= committedEnd + 300 && similarWord(lead[0], tail.back())) return drop(1);
	size_t n = 0;
	while (n < words.size() && words[n].end <= overlapEndMs && (words[n].start + words[n].end) / 2 + 200 < committedEnd)
		++n;
	drop(n);
}

// Word count in [min, limit] to break after: the latest sentence end, else
// clause end, else pause > 500 ms, else limit.
template <class W> size_t chooseBreakIndex(const std::vector<W> &w, size_t limit, size_t min) {
	if (!limit) return 0;
	min = std::clamp<size_t>(min, 1, limit);
	auto find = [&](auto &&pred) {
		for (size_t n = limit; n >= min; --n)
			if (pred(n - 1)) return n;
		return size_t{0};
	};
	if (auto n = find([&](size_t i) { return isSentenceEnd(w[i].text); })) return n;
	if (auto n = find([&](size_t i) { return isClauseEnd(w[i].text); })) return n;
	if (auto n = find([&](size_t i) { return i + 1 < w.size() && w[i + 1].start > w[i].end + 500; })) return n;
	return limit;
}

// Number of leading words to commit. A sentence end is settled by 3 s of decoded right
// context, or 2 s of trailing audio when it is the last word: models end a truncated edge
// with a period or a guess. A sentence older than holdMs (counting the pending words from
// oldestPending) cannot wait for another pass: it also ends at 1.2 s of context or at
// prevEnd, the previous pass's uncommitted sentence end, else it breaks at the furthest
// decoded sentence end, pause or clause end, never leaving a stub. Words starting
// keepLimitMs before windowEnd must go.
template <class W>
size_t commitCount(const std::vector<W> &w, const W &prevEnd, size_t windowEnd, size_t holdMs, size_t keepLimitMs,
									 size_t oldestPending, bool flush) {
	if (flush || w.empty()) return w.size();
	const auto confirmed = [&](size_t i) {
		return !prevEnd.text.empty() && w[i].end + 600 > prevEnd.end && prevEnd.end + 600 > w[i].end &&
					 normWord(w[i].text) == normWord(prevEnd.text);
	};
	const auto due = [&](size_t i) {
		return (i ? w[i].start : std::min(oldestPending, w[0].start)) + holdMs <= windowEnd;
	};
	size_t sent = 0, need = 0;
	for (size_t i = 0; i < w.size(); ++i) {
		const bool last = i + 1 == w.size();
		if (isSentenceEnd(w[i].text) && (w[i].end + (last ? 2000 : 3000) <= windowEnd ||
																		 (due(sent) && ((!last && w[i].end + 1200 <= windowEnd) || confirmed(i)))))
			sent = i + 1;
		if (w[i].start + keepLimitMs < windowEnd) need = i + 1;
	}
	const size_t base = std::max(sent, need);
	if (base == w.size() || !due(sent) ||
			(sent && need <= sent && w.size() - sent < 4 && w.back().end + 1500 > windowEnd))
		return base;
	for (size_t i = w.size(); i-- > base;)
		if (isSentenceEnd(w[i].text) && (i + 1 < w.size() || w[i].end + 600 <= windowEnd || confirmed(i))) return i + 1;
	size_t safe = 0;
	for (size_t i = base; i < w.size(); ++i)
		if (w[i].end + 1000 <= windowEnd) safe = i + 1;
	if (!safe) safe = w.size();
	return chooseBreakIndex(w, safe, std::min(safe, std::max(base + 4, (safe + base + 1) / 2)));
}

// True if the first or last char is CJK/Hangul/fullwidth (U+3000..U+FFFF), written without spaces.
inline bool unspaced(std::string_view t, bool last) {
	size_t i = last ? t.size() - 1 : 0;
	if (last)
		while (i && (static_cast<unsigned char>(t[i]) & 0xC0) == 0x80) --i;
	const auto c = static_cast<unsigned char>(t[i]);
	return c >= 0xE3 && c <= 0xEF;
}

inline void appendWord(std::string &out, std::string_view word) {
	if (!out.empty() && !word.empty() && !std::isspace(static_cast<unsigned char>(out.back())) &&
			!std::isspace(static_cast<unsigned char>(word[0])) &&
			std::string_view(".,;:!?)]}").find(word[0]) == std::string_view::npos && !word.starts_with("…") &&
			!unspaced(out, true) && !unspaced(word, false))
		out += ' ';
	out += word;
}

} // namespace whisper_text
