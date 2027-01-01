#pragma once

#include "EuroLangId.h"
#include "ParakeetModel.h"
#include "ai/stt/SubtitleVad.h"

class ParakeetTranscriber final : public Transcriber<> {
public:
	ParakeetTranscriber(const char *model, const char *lang, const char *vadPath, size_t chunk, size_t lookahead,
											bool offline);
	~ParakeetTranscriber() override { stop(); }
	void setLanguage(const std::string &lang) override;

private:
	ParakeetRun inference;
	SubtitleVad vad;
	SubtitleAssembler assembler;
	EuroLangId languages;
	std::shared_ptr<const parakeet::LangFilter> filter;
	std::string configuredLang;
	size_t langGen = 0, seenLangGen = 0;
	void onAbort() override {
		if (stale()) inference.abort();
	}
	void resetState() override;
	size_t process(RingBuffer<Sentence> &, RingBuffer<float> &, size_t offset, bool flush) override;
};
