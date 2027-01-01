#pragma once

#include <string>

#include "ai/stt/TranscriberFactory.h"

struct WhisperTranscriberImpl;

class WhisperTranscriber : public Transcriber<> {
public:
	WhisperTranscriber(const char *modelPath, const char *lang, const char *vadModelPath, bool useGPU,
										 size_t chunkDurationSec = 4, size_t lookaheadMs = 10000, bool offline = false);
	WhisperTranscriber(const WhisperTranscriber &) = delete;
	WhisperTranscriber &operator=(const WhisperTranscriber &) = delete;
	~WhisperTranscriber() override;

	void setLanguage(const std::string &l) override;

protected:
	size_t process(RingBuffer<Sentence> &sentences, RingBuffer<float> &samples, size_t timeOffset, bool flush) override;
	void resetState() override;

private:
	WhisperTranscriberImpl *impl;
};
