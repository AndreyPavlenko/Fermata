#pragma once

#include "WhisperCommon.h"
#include "ai/stt/SpeechRecognizer.h"

struct WhisperRecognizer final : SpeechRecognizer {
	WhisperRecognizer(const char *modelPath, const char *vadModelPath, bool useGPU);
	~WhisperRecognizer() override;

private:
	whisper_context *ctx = nullptr;
	bool gpu = false;
	std::string lang;
	std::string prompt; // Backs params.initial_prompt.
	whisper_full_params params{};
	void prepareUtterance(std::string_view tag, std::vector<std::string> hints) override;
	std::optional<std::string> decode(const float *samples, int count, bool partial) override;
};
