#pragma once

#include "SubtitleAssembler.h"
#include "ai/stt/whisper/WhisperCommon.h"
#include <memory>

struct SubtitleVad {
	std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)> ctx;
	SpeechWindow window;

	explicit SubtitleVad(const char *path) : ctx(loadVadContext(path), whisper_vad_free) {}
	void reset() {
		window = {};
		if (ctx) whisper_vad_reset_state(ctx.get());
	}

	template <class Decode>
	size_t process(const SubtitleAssembler &a, const float *samples, size_t count, bool flush, Decode decode) {
		if (!ctx) return decode(flush);
		if (window.analyzed > count) reset();
		const auto frames = (count - window.analyzed) / SpeechWindow::frame;
		if (frames) {
			std::shared_lock lock(backendMutex);
			if (whisper_vad_detect_speech_no_reset(ctx.get(), samples + window.analyzed,
																						 static_cast<int>(frames * SpeechWindow::frame))) {
				const auto *probs = whisper_vad_probs(ctx.get());
				for (size_t i = 0; i < frames; ++i) window.append(probs[i] >= 0.3f);
			} else {
				lock.unlock();
				reset();
				return decode(flush);
			}
		}
		const auto silence = flush ? 0 : std::min(count, SpeechWindow::preRoll);
		if (window.skip(a)) return window.retain(count, silence);
		const bool pause = window.hardPause();
		const auto keep = decode(flush || pause);
		return window.retain(count, pause ? silence : keep);
	}
};
