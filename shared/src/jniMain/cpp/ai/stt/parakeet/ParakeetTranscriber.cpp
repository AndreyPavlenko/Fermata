#include "ParakeetTranscriber.h"

namespace {
// Device gate: 15 s windows at 2 s cadence, ORT 1.31.1 CPU arena disabled.
constexpr size_t liveSeconds = 15, offlineSeconds = 24;
size_t cadence(size_t chunk, bool offline) { return offline ? chunk : std::min<size_t>(chunk, 2); }
} // namespace

ParakeetTranscriber::ParakeetTranscriber(const char *model, const char *lang, const char *vadPath, size_t chunk,
																				 size_t lookahead, bool offline)
		: Transcriber(cadence(chunk, offline), 1000, offline ? offlineSeconds : liveSeconds), inference(model),
			vad(vadPath), assembler{cadence(chunk, offline) * 1000, lookahead, 0, 500, offline} {
	const auto window = static_cast<long>((offline ? offlineSeconds : liveSeconds) * 1000);
	assembler.maxKeepMs = std::clamp<long>(window - static_cast<long>(assembler.chunkMs), offline ? 4000 : 1000,
																				 offline ? 14000 : window - 3000);
	setLanguage(lang ? lang : "auto");
}

void ParakeetTranscriber::setLanguage(const std::string &lang) {
	std::lock_guard lock(mux);
	auto code = parakeet::normalizeLang(lang);
	configuredLang = code.empty() ? "auto" : std::move(code);
	++langGen;
}

void ParakeetTranscriber::resetState() {
	assembler.reset();
	vad.reset();
	languages = {};
}

size_t ParakeetTranscriber::process(RingBuffer<Sentence> &sentences, RingBuffer<float> &samples, size_t offset,
																		bool flush) {
	static thread_local bool lowered = false;
	if (!lowered) {
		fermata_lower_worker_priority();
		lowered = true;
	}
	std::string lang;
	bool langChanged = false;
	{
		std::lock_guard lock(mux);
		lang = configuredLang;
		if (seenLangGen != langGen) {
			languages = {};
			seenLangGen = langGen;
			langChanged = true;
		}
	}
	if (langChanged) filter = inference.model->langFilter(lang);
	auto [begin, end] = samples.flatten(true);
	if (!begin || !end || begin >= end) return 0;
	const size_t count = end - begin;
	const auto abort = [this] { return stale(); };
	try {
		return vad.process(assembler, begin, count, flush, [&](bool finish) -> size_t {
			inference.model->defer(abort);
			if (stale()) return 0;
			const auto start = std::chrono::steady_clock::now();
			auto words = inference.run(begin, count, offset, abort, filter.get());
			if (stale()) return 0;
			const auto elapsed =
					std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start);
			assembler.inferMs = std::clamp<size_t>((assembler.inferMs * 3 + elapsed.count()) / 4, 200, 15000);
			std::vector<Sentence> out;
			const auto keep = assembler.assemble(std::move(words), out, offset, count, finish, [](const Sentence &) {}, true);
			for (auto &s : out) {
				s.lang = languages.resolve(s.text, lang);
				sentences.write(&s);
			}
			return keep;
		});
	} catch (const std::exception &e) {
		LOG_W("Parakeet inference failed: %s", e.what());
		resetState();
		return 0;
	}
}
