#include "WhisperTranscriber.h"
#include <algorithm>
#include <chrono>
#include <deque>
#include <mutex>
#include <utility>
#include <vector>

#include "WhisperCommon.h"
#include "ai/stt/SubtitleVad.h"
#include "ai/stt/WhisperText.h"
#include "base/Log.h"

using namespace whisper_text;

namespace {
constexpr size_t promptResetGapMs = 4000;
constexpr size_t maxPromptWords = 40;
constexpr size_t maxPromptChars = 180;
constexpr const char *blanks = " \t\r\n";
} // namespace

struct WhisperTranscriberImpl {
	std::unique_ptr<whisper_context, decltype(&whisper_free)> context;
	bool gpu;
	std::mutex mux;
	std::string lang, vadPath;
	whisper_full_params params;
	SubtitleAssembler assembler;
	SubtitleVad vad;
	// Worker-thread state, cleared by reset().
	std::deque<std::pair<std::string, size_t>> promptWords; // Recent committed words with end ms.

	WhisperTranscriberImpl(std::pair<whisper_context *, bool> loaded, const char *language, const char *path,
												 size_t chunkMs, size_t lookaheadMs, bool offline)
			: context(loaded.first, whisper_free), gpu(loaded.second), vadPath(path ? path : ""), params(baseWhisperParams()),
				assembler{chunkMs, lookaheadMs,
									static_cast<size_t>(std::clamp<long>(28000 - static_cast<long>(chunkMs), 1000, 24000)),
									gpu ? 500u : 1500u, offline},
				vad(path) {
		params.token_timestamps = true;
		params.suppress_nst = true;
		if (gpu || offline) {
			params.strategy = WHISPER_SAMPLING_BEAM_SEARCH;
			params.beam_search.beam_size = 3;
		}
		setLanguage(language ? language : "");
		if (!vadPath.empty()) {
			params.vad = true;
			params.vad_model_path = vadPath.c_str();
			auto &v = params.vad_params;
			v.threshold = 0.30f;
			v.min_speech_duration_ms = 100;
			v.min_silence_duration_ms = 700;
			v.speech_pad_ms = 300;
			v.samples_overlap = 0.1f;
		}
	}

	void setLanguage(const std::string &l) {
		std::lock_guard<std::mutex> lock(mux);
		lang = l;
		params.language = lang.empty() || lang == "auto" ? nullptr : lang.c_str();
	}

	void reset() {
		assembler.reset();
		vad.reset();
		promptWords.clear();
	}

	// Words from tokens with VAD-mapped timestamps; drops silent hallucinated segments.
	std::vector<Sentence> extractWords(size_t timeOffset, float &meanP) const {
		auto *ctx = context.get();
		const whisper_token eot = whisper_token_eot(ctx);
		const auto ms = [timeOffset](int64_t cs) {
			return timeOffset + static_cast<size_t>(std::max<int64_t>(cs, 0)) * 10;
		};
		std::vector<Sentence> words;
		float pSum = 0;
		size_t pCount = 0;
		for (int s = 0, ns = whisper_full_n_segments(ctx); s < ns; ++s) {
			const size_t segBegin = words.size();
			float segP = 0;
			size_t segN = 0;
			bool newWord = true;
			for (int t = 0, nt = whisper_full_n_tokens(ctx, s); t < nt; ++t) {
				const auto td = whisper_full_get_token_data(ctx, s, t);
				if (td.id >= eot) continue;
				const char *text = whisper_full_get_token_text(ctx, s, t);
				const size_t t0 = ms(whisper_full_get_token_t0(ctx, s, t)),
										 t1 = std::max(t0, ms(whisper_full_get_token_t1(ctx, s, t)));
				segP += td.p;
				++segN;
				if (newWord || *text == ' ') {
					words.push_back({text, t0, t1});
				} else {
					words.back().text += text;
					words.back().end = std::max(words.back().end, t1);
				}
				newWord = endsWithAny(words.back().text, {"。", "？", "！"});
			}
			const float nsp = whisper_full_get_segment_no_speech_prob(ctx, s);
			if (nsp > 0.85f || (nsp > 0.65f && segP < 0.35f * static_cast<float>(segN))) {
				words.resize(segBegin);
			} else {
				pSum += segP;
				pCount += segN;
			}
		}
		std::erase_if(words, [](const Sentence &w) { return w.text.find_first_not_of(blanks) == std::string::npos; });
		meanP = pCount ? pSum / static_cast<float>(pCount) : 0;
		return words;
	}

	size_t decode(RingBuffer<Sentence> &sentences, const float *begin, int count, size_t timeOffset, bool flush) {
		auto *ctx = context.get();
		std::vector<Sentence> out;
		whisper_full_params processParams{};
		std::string processLang;
		{
			std::lock_guard<std::mutex> lock(mux);
			processParams = params;
			processLang = lang;
			processParams.language = processLang.empty() || processLang == "auto" ? nullptr : processLang.c_str();
		}
		if (!gpu) processParams.audio_ctx = scaledAudioCtx(count);
		if (timeOffset > assembler.committedEnd + promptResetGapMs) promptWords.clear();
		// Only text before the window: a prompt ending in the re-decoded overlap makes whisper skip past it.
		std::string prompt;
		for (auto &[text, wordEnd] : promptWords)
			if (wordEnd <= timeOffset) appendWord(prompt, text);
		if (prompt.size() > maxPromptChars) {
			size_t cut = prompt.find(' ', prompt.size() - maxPromptChars);
			if (cut == std::string::npos)
				for (cut = prompt.size() - maxPromptChars; (prompt[cut] & 0xC0) == 0x80; ++cut) {}
			prompt.erase(0, cut);
		}
		processParams.initial_prompt = prompt.empty() ? nullptr : prompt.c_str();
		{
			const auto t0 = std::chrono::steady_clock::now();
			std::shared_lock lock(backendMutex);
			if (whisper_full(ctx, processParams, begin, count) != 0) return 0;
			const auto elapsed = static_cast<size_t>(
					std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count());
			assembler.inferMs = std::clamp<size_t>((assembler.inferMs * 3 + elapsed) / 4, 200, 15000);
		}
		float meanP = 0;
		auto words = extractWords(timeOffset, meanP);
		LOG_D("whisper: %zu words from %d samples at %zu ms", words.size(), count, timeOffset);
		const size_t decoded = words.size();
		const bool looped = collapseRepetitions(words);
		if (looped && words.size() * 4 <= decoded && meanP < 0.5f) words.clear();
		size_t textLength = 0;
		const auto keep = assembler.assemble(std::move(words), out, timeOffset, count, flush, [&](const Sentence &w) {
			textLength += w.text.size();
			promptWords.emplace_back(w.text, w.end);
			if (promptWords.size() > maxPromptWords) promptWords.pop_front();
		});
		if (looped) promptWords.clear();
		const char *detected = processParams.language ? nullptr : whisper_lang_str(whisper_full_lang_id(ctx));
		for (auto &s : out) {
			s.lang = detected ? detected : processParams.language ? processLang : "";
			sentences.write(&s);
		}
		// Enough text proves detection saw speech: a VAD-empty pass leaves lang_id 0.
		if (detected && textLength >= 24) {
			std::lock_guard<std::mutex> lock(mux);
			if (!params.language) {
				lang = detected;
				params.language = lang.c_str();
			}
		}
		return keep;
	}
};

WhisperTranscriber::WhisperTranscriber(const char *modelPath, const char *lang, const char *vadModelPath, bool useGPU,
																			 size_t chunkDurationSec, size_t lookaheadMs, bool offline)
		: Transcriber(chunkDurationSec),
			impl(new WhisperTranscriberImpl(loadWhisperContext(modelPath, useGPU), lang, vadModelPath,
																			chunkDurationSec * 1000, lookaheadMs, offline)) {
	impl->params.abort_callback_user_data = this;
	impl->params.abort_callback = [](void *self) { return static_cast<WhisperTranscriber *>(self)->stale(); };
	if (useGPU && vadModelPath && *vadModelPath) logVadCpuLimitation();
}

WhisperTranscriber::~WhisperTranscriber() {
	stop();
	delete impl;
}

void WhisperTranscriber::setLanguage(const std::string &l) { impl->setLanguage(l); }

size_t WhisperTranscriber::process(RingBuffer<Sentence> &sentences, RingBuffer<float> &samples, size_t timeOffset,
																	 bool flush) {
	static thread_local bool priorityLowered = false;
	if (!priorityLowered) {
		fermata_lower_worker_priority();
		priorityLowered = true;
	}
	auto [begin, end] = samples.flatten(true);
	if (!begin || !end || begin >= end) return 0;
	return impl->vad.process(impl->assembler, begin, end - begin, flush, [&](bool finish) {
		return impl->decode(sentences, begin, static_cast<int>(end - begin), timeOffset, finish);
	});
}

void WhisperTranscriber::resetState() { impl->reset(); }
