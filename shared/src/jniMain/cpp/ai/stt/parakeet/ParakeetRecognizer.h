#pragma once

#include "ParakeetModel.h"
#include "ai/stt/SpeechRecognizer.h"

struct ParakeetRecognizer final : SpeechRecognizer {
	ParakeetRecognizer(const char *model, const char *vad) : SpeechRecognizer(vad), inference(model) {}
	~ParakeetRecognizer() override {
		stop();
		onSpeechEnd();
	}

private:
	ParakeetRun inference;
	std::shared_ptr<const parakeet::LangFilter> filter;
	parakeet::HintTrie hints;
	std::atomic<bool> holding{false};
	int nextPartial = 0;
	void onSpeechStart() override {
		if (!holding.exchange(true)) inference.model->interactive(true);
	}
	void onSpeechEnd() override {
		if (holding.exchange(false)) inference.model->interactive(false);
	}
	void onAbort() override {
		if (stale()) inference.abort();
	}
	void prepareUtterance(std::string_view lang, std::vector<std::string> rawHints) override {
		nextPartial = 0;
		filter = inference.model->langFilter(lang);
		hints = rawHints.empty() ? parakeet::HintTrie{} : inference.model->buildHints(rawHints);
	}
	std::optional<std::string> decode(const float *samples, int count, bool partial) override;
};
