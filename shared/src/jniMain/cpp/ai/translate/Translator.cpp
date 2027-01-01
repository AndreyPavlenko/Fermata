#include "Translator.h"

#include <algorithm>
#include <exception>
#include <iterator>
#include <map>
#include <tuple>

#include "base/Log.h"

namespace {
constexpr std::chrono::seconds KEEP_UNUSED{60}; // the translator, as translation is often restarted at once
constexpr std::ptrdiff_t MAX_BEFORE = 6;
} // namespace

TranslationQueue::TranslationQueue(Output output, Missing missing)
		: output(std::move(output)), missing(std::move(missing)) {}

TranslationQueue::~TranslationQueue() {
	{
		std::lock_guard lock(mux);
		stopped = true;
	}
	cv.notify_all();
	if (thread.joinable()) thread.join();
}

void TranslationQueue::configure(const std::string &i, const std::string &p, const std::string &l) {
	{
		std::lock_guard lock(mux);
		if (!lang.empty() && l.empty()) freeAt = std::chrono::steady_clock::now() + KEEP_UNUSED;
		impl = i;
		path = p;
		lang = l;
		reported.clear();
		++config;
	}
	cv.notify_all();
}

void TranslationQueue::push(Sentence sentence, unsigned from) {
	{
		std::lock_guard lock(mux);
		if (from != producer) return;
		if (!thread.joinable()) thread = std::thread([this] { worker(); });
		queue.push_back(std::move(sentence));
	}
	cv.notify_all();
}

void TranslationQueue::setProducer(unsigned id) {
	std::lock_guard lock(mux);
	producer = id;
}

void TranslationQueue::clear() {
	std::lock_guard out(outMux);
	std::lock_guard lock(mux);
	queue.clear();
	reported.clear();
	++epoch;
}

void TranslationQueue::worker() {
	fermata_lower_worker_priority();
	std::unique_ptr<Translator> translator;
	std::pair<std::string, std::string> loaded; // impl and path of translator
	std::vector<TranslatedLine> before;
	std::tuple<unsigned, unsigned, std::string> context; // epoch, config and source language of before
	unsigned failed = 0;																 // config whose model cannot be loaded
	for (;;) {
		std::vector<Sentence> batch;
		std::pair<std::string, std::string> wanted;
		std::string tgt;
		unsigned batchEpoch, batchConfig;
		bool expired;
		{
			std::unique_lock lock(mux);
			translating = false;
			cv.notify_all();
			while (!stopped && queue.empty()) {
				const auto until = freeAt; // configure() changes it meanwhile
				if (!translator || !lang.empty()) cv.wait(lock);
				else if (cv.wait_until(lock, until) == std::cv_status::timeout) break;
			}
			if (stopped) return;
			expired = lang.empty() && std::chrono::steady_clock::now() >= freeAt;
			// An LLM takes one sentence at a time, so each is shown as soon as it is ready.
			const bool all = lang.empty() || impl == "opusmt";
			const auto end = all || queue.empty() ? queue.end() : queue.begin() + 1;
			batch.assign(std::make_move_iterator(queue.begin()), std::make_move_iterator(end));
			queue.erase(queue.begin(), end);
			translating = !batch.empty();
			wanted = {impl, path};
			tgt = lang;
			batchEpoch = epoch;
			batchConfig = config;
		}
		if (expired) translator.reset();
		if (batch.empty()) continue;

		std::vector<std::string> translations(batch.size());
		std::vector<std::string> unavailable;
		if (!tgt.empty() && failed != batchConfig) {
			std::map<std::string, std::vector<size_t>> bySource;
			for (size_t i = 0; i < batch.size(); ++i)
				if (!batch[i].lang.empty() && batch[i].lang != tgt) bySource[batch[i].lang].push_back(i);
			for (const auto &[src, indexes] : bySource) {
				std::vector<std::string> texts;
				texts.reserve(indexes.size());
				for (size_t i : indexes) texts.push_back(batch[i].text);
				if (std::tuple next{batchEpoch, batchConfig, src}; next != context) {
					context = std::move(next);
					before.clear();
				}
				try {
					if (!translator || loaded != wanted) {
						translator.reset(); // models take GBs: never two at once
						translator = createTranslator(wanted.first, wanted.second, &stopped);
						loaded = wanted;
					}
					if (!translator) break;
					auto out = translator->translate(texts, src, tgt, before);
					if (out.empty()) unavailable.push_back(src);
					for (size_t k = 0; k < out.size() && k < indexes.size(); ++k) {
						if (out[k].empty()) continue;
						before.emplace_back(std::move(texts[k]), out[k]);
						translations[indexes[k]] = std::move(out[k]);
					}
					if (std::ssize(before) > MAX_BEFORE) before.erase(before.begin(), before.end() - MAX_BEFORE);
				} catch (const std::exception &e) {
					if (stopped) break;
					if (dynamic_cast<const LoadFailed *>(&e)) failed = batchConfig;
					LOG_W("Translation %s-%s failed: %s", src.c_str(), tgt.c_str(), e.what());
				}
			}
		}

		{
			std::lock_guard out(outMux);
			{
				std::lock_guard lock(mux);
				if (stopped || batchEpoch != epoch) continue;
				// Models may have been installed since: configure() asks for a new report.
				std::erase_if(unavailable,
											[&](const std::string &src) { return batchConfig != config || !reported.insert(src).second; });
			}
			for (size_t i = 0; i < batch.size(); ++i) output(batch[i], translations[i], tgt);
		}
		for (const auto &src : unavailable) missing(src);
	}
}
