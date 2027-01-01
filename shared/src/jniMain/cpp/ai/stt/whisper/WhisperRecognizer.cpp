#include "WhisperRecognizer.h"
#include <algorithm>
#include <random>
#include <tuple>

namespace {
constexpr const char *blanks = " \t\r\n";
} // namespace

WhisperRecognizer::WhisperRecognizer(const char *modelPath, const char *vadModelPath, bool useGPU)
		: SpeechRecognizer(vadModelPath) {
	std::tie(ctx, gpu) = loadWhisperContext(modelPath, useGPU);
	if (gpu) logVadCpuLimitation();
	params = baseWhisperParams();
	params.no_context = true;
	params.no_timestamps = true;
	params.suppress_nst = true;
	params.abort_callback_user_data = this;
	params.abort_callback = [](void *self) { return static_cast<WhisperRecognizer *>(self)->stale(); };
}

WhisperRecognizer::~WhisperRecognizer() {
	stop();
	whisper_free(ctx);
}

void WhisperRecognizer::prepareUtterance(std::string_view tag, std::vector<std::string> hints) {
	lang = toWhisperLang(tag);
	params.language = lang.empty() || lang == "auto" ? nullptr : lang.c_str();
	// Whisper keeps only the prompt tail: drop the lowest-priority hints instead. Pre-tokenization splits at ", ",
	// so a separated hint costs the same tokens as in the joined prompt; the budget excludes the previous-text marker.
	const int max = whisper_n_text_ctx(ctx) / 2 - 1;
	std::vector<whisper_token> tokens(max); // Sized to the whole budget: whisper_tokenize logs an error on overflow.
	size_t kept = 0;
	for (int budget = max; kept < hints.size(); ++kept) {
		const int n = whisper_tokenize(ctx, (", " + hints[kept]).c_str(), tokens.data(), max);
		if (n < 0 || (budget -= n) < 0) break;
	}
	hints.resize(kept);
	// The decoder favors the prompt tail, so the answers must not be in a fixed position.
	std::shuffle(hints.begin(), hints.end(), std::minstd_rand(std::random_device{}()));
	prompt.clear();
	for (const auto &h : hints) {
		if (!prompt.empty()) prompt += ", ";
		prompt += h;
	}
	params.initial_prompt = prompt.empty() ? nullptr : prompt.c_str();
}

std::optional<std::string> WhisperRecognizer::decode(const float *samples, int count, bool partial) {
	whisper_full_params p = params;
	p.single_segment = partial;
	// Partials are superseded anyway: skip the temperature fallback retries and the full 30 s encoder window.
	if (partial) {
		p.temperature_inc = 0;
		if (!gpu) p.audio_ctx = scaledAudioCtx(count);
	} else if (!prompt.empty()) {
		// Beam lets the prompt vocabulary win over a greedy near miss; finals only, as partials are superseded.
		p.strategy = WHISPER_SAMPLING_BEAM_SEARCH;
		p.beam_search.beam_size = 5;
	}
	{
		std::shared_lock lock(backendMutex);
		if (whisper_full(ctx, p, samples, count) != 0) return std::nullopt;
	}
	std::string text;
	for (int i = 0, n = whisper_full_n_segments(ctx); i < n; ++i) text += whisper_full_get_segment_text(ctx, i);
	text.erase(text.find_last_not_of(blanks) + 1);
	text.erase(0, text.find_first_not_of(blanks));
	return text;
}
