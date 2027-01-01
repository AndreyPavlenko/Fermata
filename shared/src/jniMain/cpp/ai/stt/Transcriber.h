
#pragma once

#include <algorithm>
#include <atomic>
#include <cassert>
#include <cctype>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <functional>
#include <limits>
#include <mutex>
#include <string>
#include <thread>
#include <utility>

#include "WhisperText.h"
#include "base/Log.h"
#include "base/Utils.h"

// Defined by each platform library; applies to the calling thread.
extern "C" void fermata_lower_worker_priority();

struct Sentence {
	std::string text;
	size_t start = 0;
	size_t end = 0;
	std::string lang{}; // ISO 639-1, empty if unknown

	[[nodiscard]] size_t length() const { return end - start; }

	[[nodiscard]] bool isComplete() const { return whisper_text::isSentenceEnd(text); }
};

template <typename SampleType = float, unsigned SAMPLE_RATE = 16000> struct Transcriber {
	explicit Transcriber(size_t minSampleSecondsToProcess = 5, size_t maxSentences = 1000, size_t maxSampleSeconds = 30)
			: sentences(maxSentences), samples(maxSampleSeconds * SAMPLE_RATE),
				// One timestamp per input buffer, not per sample.
				timeStamps(maxSampleSeconds * 100), minSamplesToProcess(minSampleSecondsToProcess * SAMPLE_RATE) {}

	virtual ~Transcriber() {
		assert(!thread.joinable() && "Worker is not stopped!");
		if (thread.joinable()) stop();
	}

	size_t addSamples(size_t timeStampMs, const SampleType *begin, size_t count) {
		return count == 0 ? 0 : addSamples(timeStampMs, begin, begin + count);
	}

	size_t addSamples(size_t timeStampMs, const SampleType *begin, const SampleType *end) {
		if (begin >= end) return 0;
		std::unique_lock<std::mutex> lock(mux);
		if (state == 3) return 0;
		start();
		const auto count = static_cast<size_t>(end - begin);
		const size_t writeCount = std::min(count, samples.getMaxSize());
		const size_t inputOffset = count - writeCount;
		begin = end - writeCount;
		timeStampMs += inputOffset * 1000 / SAMPLE_RATE;
		const size_t free = samples.getMaxSize() - samples.size();
		const size_t dropped = writeCount > free ? writeCount - free : 0;
		samples.advance(dropped);
		droppedSamples += dropped;
		if (const auto now = std::chrono::steady_clock::now(); droppedSamples && now >= nextDropLog) {
			LOG_W("transcriber behind: dropped %zu ms of audio", droppedSamples * 1000 / SAMPLE_RATE);
			droppedSamples = 0;
			nextDropLog = now + std::chrono::seconds(10);
		}
		// Worker observes this only under mux; absolute positions remain monotonic.
		while (timeStamps.size() && timeStamps.at(timeStamps.getReaderPos()).second < samples.getReaderPos())
			timeStamps.advance(1);
		std::pair<size_t, size_t> ts{timeStampMs, samples.getWriterPos()};
		size_t n = samples.write(begin, end);

		assert(n);
		// Full only with buffers under 10 ms: the buffer is then timed as contiguous with the previous ones.
		timeStamps.write(&ts);
		cv.notify_all();
		return n;
	}

	template <typename Consumer> size_t collectSentences(Consumer &consumer) {
		std::unique_lock<std::mutex> lock(mux);
		size_t count = 0;
		for (auto &seg : sentences) {
			consumer(seg);
			++count;
		}
		return count;
	}

	[[nodiscard]] size_t processedCount() {
		std::unique_lock<std::mutex> lock(mux);
		return processed;
	}

	void requestProcess(bool flush) {
		{
			std::unique_lock<std::mutex> lock(mux);
			forceProcess = true;
			flushProcess = flushProcess || flush;
			start();
		}
		cv.notify_all();
	}

	bool waitProcessed(size_t count, std::chrono::milliseconds timeout) {
		std::unique_lock<std::mutex> lock(mux);
		return cv.wait_for(lock, timeout, [this, count] { return processed != count || state == 0 || state == 3; });
	}
	// A pass already in flight can finish before the samples queued during it have been processed.
	bool waitIdle(std::chrono::milliseconds timeout) {
		std::unique_lock lock(mux);
		return cv.wait_for(lock, timeout, [this] {
			return state == 0 || state == 3 || (!processing && !forceProcess && samples.size() < minSamplesToProcess);
		});
	}

	virtual void setLanguage(const std::string &) {}

	// Called on the worker thread for every newly produced sentence, before it
	// is made visible to getSentence/collectSentences. Set before the first
	// addSamples() call; the worker thread does not exist before that.
	std::function<void(const Sentence &)> onSentence{};

	virtual void reset() {
		{
			std::lock_guard<std::mutex> lock(mux);
			state = 3;
		}
		onAbort();
		cv.notify_all();
		if (thread.joinable()) thread.join();
		{
			std::lock_guard<std::mutex> lock(mux);
			samples.clear();
			sentences.clear();
			timeStamps.clear();
			processing = forceProcess = flushProcess = false;
			resetState();
			state = 0;
		}
	}

	void requestReset() {
		{
			std::lock_guard<std::mutex> lock(mux);
			if (state == 0 || state == 3) return;
			state = 4;
			samples.clear();
			sentences.clear();
			timeStamps.clear();
			forceProcess = false;
			flushProcess = false;
		}
		onAbort();
		cv.notify_all();
	}

protected:
	std::mutex mux{};
	std::condition_variable cv{};

	// The implementation must consume all samples, e.g. samples.flatten(true).
	// Returns the number of trailing samples to prepend to the next pass.
	virtual size_t process(RingBuffer<Sentence> &sentences, RingBuffer<SampleType> &samples, size_t timeOffset,
												 bool flush) = 0;

	// Called on the worker thread after a reset to drop pending state.
	virtual void resetState() {}
	virtual void onAbort() {}

	// True while the worker's current pass is stale: a stop or reset is pending.
	[[nodiscard]] bool stale() const { return state.load(std::memory_order_relaxed) > 2; }

	// The derived destructor must call stop()
	void stop() {
		{
			std::lock_guard<std::mutex> lock(mux);
			if (!thread.joinable()) {
				state = 0;
				return;
			}
			state = 3;
		}
		onAbort();
		cv.notify_all();
		thread.join();
		{
			std::lock_guard<std::mutex> lock(mux);
			state = 0;
		}
	}

private:
	RingBuffer<Sentence> sentences;
	RingBuffer<SampleType> samples;
	RingBuffer<std::pair<size_t, size_t>> timeStamps;
	size_t minSamplesToProcess;
	size_t droppedSamples{0};
	std::chrono::steady_clock::time_point nextDropLog{};
	std::thread thread{};
	size_t processed{0};
	bool forceProcess{false};
	bool processing = false;
	bool flushProcess{false};
	std::atomic<char> state{0}; // Written under mux; stale() reads it without.

	void start() { // Lock must be held
		if (thread.joinable()) return;
		state = 1;
		thread = std::thread([this] { worker(); });
	}

	void worker() {
		{
			std::unique_lock<std::mutex> lock(mux);
			if (state != 1 && state != 4) return;
			state = 2;
		}

		RingBuffer<SampleType> localSamples(samples.getMaxSize());
		RingBuffer<Sentence> localSentences(sentences.getMaxSize());
		size_t localTimeOffset = 0;
		bool haveLocalTimeOffset = false;
		// Retained samples must not count, or a long tail would retrigger at once.
		auto cond = [this] { return state != 2 || forceProcess || samples.size() >= minSamplesToProcess; };

		for (;;) {
			size_t timeOffset = std::numeric_limits<size_t>::max();
			bool flush = false;
			{
				std::unique_lock<std::mutex> lock(mux);
				cv.wait(lock, cond);
				if (state == 3) break;
				if (state == 4) {
					state = 2;
					localSamples.clear();
					localSentences.clear();
					resetState();
					continue;
				}
				flush = flushProcess;
				forceProcess = false;
				flushProcess = false;

				for (auto &[ts, pos] : timeStamps) {
					if (pos < samples.getReaderPos()) continue;
					timeOffset = ts;
					samples.seek(pos);
					break;
				}

				timeStamps.compact();
				if (timeOffset == std::numeric_limits<size_t>::max()) {
					if (!flush || !haveLocalTimeOffset || localSamples.size() == 0) {
						++processed;
						cv.notify_all();
						continue;
					}
					timeOffset = localTimeOffset;
				} else {
					auto overlapMs = localSamples.size() * 1000 / SAMPLE_RATE;
					timeOffset = timeOffset > overlapMs ? timeOffset - overlapMs : 0;
					localTimeOffset = timeOffset;
					haveLocalTimeOffset = true;
					samples.transfer(localSamples);
				}
				processing = true;
			}

			size_t sentencesSize = localSentences.size();
			const size_t total = localSamples.size();
			size_t keep = process(localSentences, localSamples, timeOffset, flush);
			assert(localSamples.size() == 0);
			localSamples.rewind(keep);
			localTimeOffset = timeOffset + (total > keep ? total - keep : 0) * 1000 / SAMPLE_RATE;

			{
				std::unique_lock<std::mutex> lock(mux);
				if (state == 3) break;
				if (state == 4) {
					processing = false;
					state = 2;
					localSamples.clear();
					localSentences.clear();
					resetState();
					continue;
				}
			}

			if (localSentences.size() > sentencesSize) {
				if (onSentence)
					for (size_t i = localSentences.getWriterPos() - (localSentences.size() - sentencesSize),
											e = localSentences.getWriterPos();
							 i < e; ++i)
						onSentence(localSentences.at(i));
			}
			{
				std::unique_lock<std::mutex> lock(mux);
				processing = false;
				localSentences.transfer(sentences);
				++processed;
				cv.notify_all();
			}
			localSentences.compact();
		}
	}
};
