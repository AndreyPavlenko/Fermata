#pragma once

#include <condition_variable>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

#include "Transcriber.h"
#include "ai/stt/whisper/WhisperCommon.h"

/** Single-utterance speech recognizer: VAD endpointing, partial and final passes. */
struct SpeechRecognizer : Transcriber<float, WHISPER_SAMPLE_RATE> {
	/** kind: 'R' microphone ready, 'P' partial, 'F' final (empty if no speech), 'E' error. */
	struct Result {
		char kind;
		std::string text;
	};

	explicit SpeechRecognizer(const char *vadModelPath);
	~SpeechRecognizer() override;
	void reset() override;

	/**
	 * Starts a new utterance; tag is any tag accepted by toWhisperLang, unsupported means auto-detect.
	 * Whisper hints, in priority order, bias decoding toward their vocabulary; those over the prompt budget are dropped.
	 */
	void start(std::string_view tag, std::vector<std::string> hints);

	/** Posts a result; a later partial replaces an unread one, only the first final or error is kept. */
	void publish(Result r);

	/** Waits for the next result, none on timeout. */
	std::optional<Result> poll(int timeoutMs);

protected:
	virtual void prepareUtterance(std::string_view lang, std::vector<std::string> hints) = 0;
	virtual std::optional<std::string> decode(const float *samples, int count, bool partial) = 0;
	virtual void onSpeechStart() {}
	virtual void onSpeechEnd() {}
	size_t process(RingBuffer<Sentence> &, RingBuffer<float> &samples, size_t, bool) override;

private:
	whisper_vad_context *vad;
	// Worker-thread utterance state; positions are relative to the pass input.
	int analyzed = 0; // Leading samples already passed through VAD.
	int speechStart = -1;
	int speechRun = 0;
	int silence = 0;
	int idle = 0;
	bool done = false;

	std::mutex resultMux;
	std::condition_variable resultCv;
	std::optional<Result> pending, terminal;
	bool closed = false; // A final or error was published.

	size_t finish(Result r); // Publishes the last result of the utterance.
};

std::unique_ptr<SpeechRecognizer> createRecognizer(const char *modelPath, const char *vadPath, bool useGPU);
