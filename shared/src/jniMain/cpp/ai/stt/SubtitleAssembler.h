#pragma once

#include <algorithm>
#include <deque>
#include <ranges>
#include <string>
#include <vector>

#include "Transcriber.h"
#include "ai/stt/parakeet/ParakeetLang.h"

struct SubtitleAssembler {
	static constexpr size_t maxIncompleteGapMs = 2500, overlapMs = 1500, leadShowMs = 300;
	size_t chunkMs, lookaheadMs, maxKeepMs, inferMs;
	bool offline;
	size_t committedEnd = 0, lastCut = 0, lastEnd = 0, decodedEnd = 0;
	size_t sentenceStart = 0; // of the last committed sentence, finished or not
	bool sentenceOpen = false;
	std::deque<std::string> tail{};
	std::vector<Sentence> pendingWords{}, tentative{};

	[[nodiscard]] size_t holdMs() const {
		if (offline) return 18000;
		// Originals and translations are published together: waiting is free as long as the
		// next pass, its recognition, 1 s of translation and the lead still fit.
		const size_t reserve = std::max(chunkMs, inferMs) + inferMs + 1000 + leadShowMs;
		return std::clamp<size_t>(lookaheadMs - std::min(reserve, lookaheadMs), 1000, 18000);
	}

	void reset() {
		committedEnd = lastCut = lastEnd = decodedEnd = sentenceStart = 0;
		sentenceOpen = false;
		tail.clear();
		pendingWords.clear();
		tentative.clear();
	}

	[[nodiscard]] bool empty() const { return pendingWords.empty() && tentative.empty(); }

	// Start early, but never overlap an already published cue.
	[[nodiscard]] size_t nextStart(size_t start) const {
		return std::max(start > leadShowMs ? start - leadShowMs : 0, lastEnd);
	}

	// One overlay shows one cue: extend for reading, but never past a known next cue.
	void release(std::vector<Sentence> &out, size_t n, size_t nextMs, bool known = true) {
		Sentence cue{"", nextStart(pendingWords.front().start), 0};
		for (size_t i = 0; i < n; ++i) {
			whisper_text::appendWord(cue.text, pendingWords[i].text);
			cue.end = std::max(cue.end, pendingWords[i].end);
		}
		pendingWords.erase(pendingWords.begin(), pendingWords.begin() + static_cast<ptrdiff_t>(n));
		cue.text.erase(0, cue.text.find_first_not_of(" \t\r\n"));
		// Reading time: at least 1 s, about 20 chars/s.
		const auto chars =
				std::count_if(cue.text.begin(), cue.text.end(), [](unsigned char c) { return (c & 0xc0) != 0x80; });
		const size_t readingEnd = cue.start + std::max<size_t>(1000, chars * 50);
		const size_t limit = std::max(cue.start + 700, nextStart(nextMs));
		cue.end = std::min(std::max(cue.end + 1000, readingEnd), limit);
		if (!known) cue.end = std::max(cue.end, std::min(readingEnd, nextMs + 700));
		lastEnd = cue.end;
		out.push_back(std::move(cue));
	}

	// A pass can lose speech the previous one decoded, e.g. on a language change: restore the
	// words of every gap over 1 s, except the guesses at the previous pass's edge.
	void fillGaps(std::vector<Sentence> &words, size_t end) {
		if (tentative.empty()) return;
		std::vector<Sentence> merged;
		size_t covered = tentative.front().start;
		auto old = tentative.begin();
		const auto fill = [&](size_t next) {
			for (; old != tentative.end() && old->end <= next + 160 && old->end + 500 <= decodedEnd; ++old)
				if (next > covered + 1000 && old->start + 80 >= covered) merged.push_back(std::move(*old));
		};
		for (auto &w : words) {
			fill(w.start);
			covered = std::max(covered, w.end);
			merged.push_back(std::move(w));
		}
		fill(end);
		words = std::move(merged);
	}

	void add(Sentence &word, std::vector<Sentence> &out) {
		if (!pendingWords.empty()) {
			const auto &last = pendingWords.back();
			size_t chars = word.text.size();
			for (const auto &p : pendingWords) chars += p.text.size();
			if (last.isComplete() || word.start >= last.end + maxIncompleteGapMs) {
				release(out, pendingWords.size(), word.start);
			} else if (chars > 400 || word.end > pendingWords.front().start + 20000) {
				const auto n = whisper_text::chooseBreakIndex(pendingWords, pendingWords.size(), (pendingWords.size() + 1) / 2);
				release(out, n, n < pendingWords.size() ? pendingWords[n].start : word.start);
			}
		}
		pendingWords.push_back(std::move(word));
	}

	template <class OnWord>
	size_t assemble(std::vector<Sentence> words, std::vector<Sentence> &out, size_t offset, size_t count, bool flush,
									OnWord onWord, bool frameAligned = false) {
		using namespace whisper_text;
		// TDT frame times are reliable, Whisper's overshoot: it needs the text alignment.
		if (!frameAligned) dropRepeated(words, tail, tentative, committedEnd, lastCut);
		else if (offset < committedEnd) {
			auto first = std::find_if(words.begin(), words.end(), [&](const Sentence &w) {
				return w.start + 80 >= committedEnd || w.end > committedEnd + 160;
			});
			// A respelled last word may straddle the cut.
			if (first != words.end() && !tail.empty() && first->start < committedEnd + 80 &&
					similarWord(normWord(first->text), tail.back()))
				++first;
			words.erase(words.begin(), first);
		}
		// A lowercase word continues the sentence: the period came from a pause or a truncated edge.
		const auto startsLower = [](std::string_view word) {
			size_t i = std::min(word.find_first_not_of(' '), word.size());
			if (i == word.size()) return false;
			const auto c = parakeet::nextCodepoint(word, i);
			return parakeet::foldUpper(c) != c;
		};
		for (size_t i = 1; i < words.size(); ++i)
			if (auto &t = words[i - 1].text; t.ends_with('.') && isSentenceEnd(t) && startsLower(words[i].text)) t.pop_back();
		const size_t end = offset + count / 16;
		const size_t oldest = pendingWords.empty() ? SIZE_MAX : pendingWords.front().start;
		Sentence previous{};
		for (const auto &s : tentative | std::views::reverse)
			if (s.isComplete()) {
				previous = s;
				break;
			}
		// A silence-only final pass may contain no tokens despite a pending right-context guard.
		if (words.empty()) words.swap(tentative);
		else if (frameAligned) fillGaps(words, end);
		decodedEnd = end;
		const auto n =
				commitCount(words, previous, end, holdMs(), maxKeepMs > overlapMs ? maxKeepMs - overlapMs : 0, oldest, flush);
		for (size_t i = 0; i < n; ++i) {
			onWord(words[i]);
			if (auto w = normWord(words[i].text); !w.empty()) {
				tail.push_back(std::move(w));
				if (tail.size() > 8) tail.pop_front();
			}
			committedEnd = words[i].end;
			if (!sentenceOpen) sentenceStart = words[i].start;
			sentenceOpen = !flush && !words[i].isComplete();
			add(words[i], out);
		}
		const bool known = n < words.size();
		// Without DTW the last word's end often overshoots into the next one.
		if (n && known) committedEnd = std::min(committedEnd, words[n].start);
		if (!pendingWords.empty()) {
			const auto &last = pendingWords.back();
			const auto next = known ? words[n].start : end;
			if (flush || last.isComplete() || next >= last.end + maxIncompleteGapMs ||
					(end >= pendingWords.front().start + holdMs() && (!offline || pendingWords.size() >= 4)))
				release(out, pendingWords.size(), next, known);
		}
		tentative.assign(std::make_move_iterator(words.begin() + static_cast<ptrdiff_t>(n)),
										 std::make_move_iterator(words.end()));
		if (flush) return 0;
		// A pass may return nothing for speech: keep what is not committed for the next one.
		size_t keep = end - (words.empty() ? std::clamp(committedEnd, offset, end) : offset);
		if (n) {
			// Re-decode committed overlap and guard the final 2 s where a sentence start may be undecoded.
			lastCut = known || end - offset >= maxKeepMs || end <= 2000 ? committedEnd : std::min(committedEnd, end - 2000);
			auto rewind = std::max(lastCut > overlapMs ? lastCut - overlapMs : 0, std::min(lastCut, offset + 500));
			// Whisper skips or misplaces a sentence fragment at the window start: keep the whole sentence.
			if (!frameAligned) rewind = std::min(rewind, sentenceStart > leadShowMs ? sentenceStart - leadShowMs : 0);
			keep = end > rewind ? end - rewind : 0;
		}
		return std::min(count, std::min(maxKeepMs, keep) * 16);
	}
};

// Positions are relative to the retained window. Keep partial frames for the next Silero call.
struct SpeechWindow {
	static constexpr size_t frame = 512, preRoll = 300 * 16;
	size_t analyzed = 0;
	std::deque<size_t> speechEnds;
	void append(bool speech) {
		analyzed += frame;
		if (speech) speechEnds.push_back(analyzed);
	}
	[[nodiscard]] bool skip(const SubtitleAssembler &a) const { return speechEnds.empty() && a.empty(); }
	[[nodiscard]] bool hardPause() const {
		return analyzed >= (speechEnds.empty() ? 0 : speechEnds.back()) + SubtitleAssembler::maxIncompleteGapMs * 16;
	}
	size_t retain(size_t count, size_t keep) {
		const auto drop = count - keep;
		while (!speechEnds.empty() && speechEnds.front() <= drop) speechEnds.pop_front();
		for (auto &end : speechEnds) end -= drop;
		analyzed = analyzed > drop ? analyzed - drop : 0;
		return keep;
	}
};
