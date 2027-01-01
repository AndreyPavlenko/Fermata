#pragma once

#include <atomic>
#include <condition_variable>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "ai/stt/Transcriber.h"

/** A source line and its translation. */
using TranslatedLine = std::pair<std::string, std::string>;

/** The model exists but cannot be loaded. */
struct LoadFailed : std::runtime_error {
	using std::runtime_error::runtime_error;
};

/** Machine translation backend. Not thread safe: one TranslationQueue worker drives each. */
struct Translator {
	virtual ~Translator() = default;

	/**
	 * Translates consecutive texts from src to tgt (ISO 639-1); before are the
	 * lines preceding them, oldest first, used as context if supported. Returns
	 * an empty vector if the models for the pair are missing; throws on a
	 * failure, LoadFailed if retrying is useless.
	 */
	virtual std::vector<std::string> translate(const std::vector<std::string> &texts, const std::string &src,
																						 const std::string &tgt, const std::vector<TranslatedLine> &before) = 0;
};

/**
 * Translator implementation impl: "opusmt" with path the models directory, or
 * "llm-gpu" / "llm-cpu" with path the GGUF file; nullptr if unknown. Setting
 * stop, which must outlive the translator, aborts a running translate().
 */
std::unique_ptr<Translator> createTranslator(const std::string &impl, const std::string &path,
																						 const std::atomic_bool *stop = nullptr);

/**
 * Translates sentences on its own thread, in order, and passes them to the
 * output with the translation (empty if unavailable) and its language tgt.
 * Opus-MT translates the pending sentences as one batch, so a backlog costs
 * about as much as one sentence; an LLM gets them one by one with context.
 */
class TranslationQueue {
public:
	using Output = std::function<void(const Sentence &, const std::string &translation, const std::string &tgt)>;
	using Missing = std::function<void(const std::string &src)>;

	TranslationQueue(Output output, Missing missing);
	TranslationQueue(const TranslationQueue &) = delete;
	TranslationQueue &operator=(const TranslationQueue &) = delete;
	~TranslationQueue();

	/**
	 * Translates to lang with createTranslator(impl, path); empty lang passes
	 * sentences through untranslated. Forgets the reported missing models and
	 * retries a model that failed to load.
	 */
	void configure(const std::string &impl, const std::string &path, const std::string &lang);

	/** Ignored unless from is the current producer. */
	void push(Sentence sentence, unsigned from = 0);

	/** Makes id the current producer, initially 0; the sentences already pending are kept. */
	void setProducer(unsigned id);

	bool waitIdle(std::chrono::milliseconds timeout) {
		std::unique_lock lock(mux);
		return cv.wait_for(lock, timeout, [this] { return stopped || (!translating && queue.empty()); });
	}

	/** Drops the pending sentences, e.g. after a seek; missing models are reported again. */
	void clear();

private:
	Output output;
	Missing missing;
	std::mutex mux;
	std::mutex outMux; // held while outputting a batch, so clear() also drops the batch in flight
	std::condition_variable cv;
	std::deque<Sentence> queue;
	std::string impl, path, lang;
	std::chrono::steady_clock::time_point freeAt; // when to free the translator while lang is empty
	std::set<std::string> reported;								// sources whose missing model was reported
	unsigned epoch = 0;														// bumped by clear(): the batch in flight is stale
	unsigned config = 0;													// bumped by configure()
	unsigned producer = 0;
	std::atomic_bool stopped{false}; // written under mux; aborts the translator
	bool translating = false;
	std::thread thread;

	void worker();
};
