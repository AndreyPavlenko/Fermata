#include "ParakeetRecognizer.h"

std::optional<std::string> ParakeetRecognizer::decode(const float *samples, int count, bool partial) {
	// The 28 s pass took 1.26 s on arm64. Leave room for endpointing and the final pass.
	if (partial && count < nextPartial) return std::string{};
	try {
		const auto start = std::chrono::steady_clock::now();
		// Beam + hints on finals only; partials stay greedy for low latency.
		const auto *hintTrie = !partial && !hints.empty() ? &hints : nullptr;
		const auto words = inference.run(samples, count, 0, [this] { return stale(); }, filter.get(), hintTrie);
		if (std::chrono::steady_clock::now() - start > std::chrono::milliseconds(500))
			nextPartial = count + 2 * WHISPER_SAMPLE_RATE;
		std::string text;
		for (const auto &w : words) whisper_text::appendWord(text, w.text);
		return text;
	} catch (const std::exception &e) {
		LOG_W("Parakeet recognition failed: %s", e.what());
		return std::nullopt;
	}
}
