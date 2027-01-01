#include "ParakeetModel.h"
#include "ParakeetTdt.h"
#include "ai/GgmlBackends.h"
#include "ai/stt/AsrModelPath.h"
#include <future>
#include <map>

ParakeetModel::ParakeetModel(const std::filesystem::path &dir)
		: pieces(parakeet::vocabulary(dir / "vocab.txt")), pieceIndex(parakeet::indexPieces(pieces)),
			mel(parakeet::session(dir / "nemo128.onnx")),
			encoder(parakeet::session(dir / "encoder-model.int8.onnx", workerThreads())),
			decoder(parakeet::session(dir / "decoder_joint-model.int8.onnx")) {}

std::shared_ptr<ParakeetModel> ParakeetModel::acquire(const std::string &dir) {
	using Model = std::shared_ptr<ParakeetModel>;
	struct Entry {
		std::weak_ptr<ParakeetModel> resident;
		std::shared_future<Model> loading;
	};
	static std::mutex cacheMutex;
	static std::map<std::filesystem::path, Entry> cache;
	const auto path = std::filesystem::canonical(utf8Path(dir));
	std::unique_lock lock(cacheMutex);
	auto &entry = cache[path];
	if (auto model = entry.resident.lock()) return model;
	if (entry.loading.valid()) {
		auto pending = entry.loading;
		lock.unlock();
		return pending.get();
	}
	// ORT pool threads inherit the helper's priority, not the calling JNI thread's.
	auto pending = std::async(std::launch::async, [path] {
									 fermata_lower_worker_priority();
									 return Model(new ParakeetModel(path));
								 }).share();
	entry.loading = pending;
	lock.unlock();
	pending.wait();
	lock.lock();
	entry.loading = {};
	auto model = pending.get(); // Failed loads are retried by the next caller.
	entry.resident = model;
	return model;
}

void ParakeetModel::interactive(bool active) {
	std::lock_guard lock(mux);
	if (active) ++interactivePending;
	else if (--interactivePending == 0) cv.notify_all();
}

void ParakeetModel::wake() {
	std::lock_guard lock(mux);
	cv.notify_all();
}

void ParakeetModel::defer(const std::function<bool()> &abort) {
	std::unique_lock lock(mux);
	cv.wait_for(lock, std::chrono::seconds(5), [&] { return !interactivePending || abort(); });
}

std::shared_ptr<const parakeet::LangFilter> ParakeetModel::langFilter(std::string_view lang) {
	const std::string code = parakeet::normalizeLang(lang);
	if (code.empty()) return {};
	{
		std::lock_guard lock(mux);
		if (auto it = filters.find(code); it != filters.end()) return it->second;
	}
	auto built = std::make_shared<parakeet::LangFilter>(parakeet::buildLangFilter(pieces, code));
	std::lock_guard lock(mux);
	return filters.emplace(code, std::move(built)).first->second;
}

parakeet::HintTrie ParakeetModel::buildHints(const std::vector<std::string> &hints) const {
	return parakeet::HintTrie::build(pieces, pieceIndex, hints);
}

std::vector<Sentence> ParakeetModel::transcribe(const float *samples, size_t count, size_t offset,
																								Ort::RunOptions &options, const std::function<bool()> &abort,
																								const parakeet::LangFilter *filter, const parakeet::HintTrie *hints) {
	// A sub-frame EOS fragment has no features; still let the assembler flush its retained words.
	if (count < 512) return {};
	const char *wave[] = {"waveforms", "waveforms_lens"}, *features[] = {"features", "features_lens"};
	const char *signal[] = {"audio_signal", "length"}, *encoded[] = {"outputs", "encoded_lengths"};
	auto cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
	int64_t shape[] = {1, static_cast<int64_t>(count)};
	Ort::Value data[] = {Ort::Value::CreateTensor(cpu, const_cast<float *>(samples), count, shape, 2),
											 Ort::Value::CreateTensor(cpu, shape + 1, 1, shape, 1)};
	auto m = mel.Run(options, wave, data, 2, features, 2);
	auto e = encoder.Run(options, signal, m.data(), 2, encoded, 2);
	std::vector<Sentence> words;
	bool boundary = true;
	const auto emit = [&](int token, size_t frame, size_t duration) {
		if (parakeet::isSpecialPiece(token, pieces[token])) return;
		std::string_view text = pieces[token];
		if (text.starts_with("▁")) {
			text.remove_prefix(3);
			boundary = true;
		}
		if (text.empty()) return;
		const auto start = offset + frame * 80;
		const auto end = std::min(offset + count / 16, start + std::max<size_t>(1, duration) * 80);
		if (boundary) words.push_back({"", start, start});
		words.back().text.append(text);
		words.back().end = std::max(words.back().end, end);
		boundary = false;
	};
	if (hints && !hints->empty()) parakeet::decodeBeam(decoder, e, options, abort, pieces, filter, hints, emit);
	else parakeet::decode(decoder, e, options, abort, emit, filter);
	return words;
}

void ParakeetRun::abort() {
	model->wake();
	std::lock_guard lock(mux);
	if (running) running->SetTerminate();
}

std::vector<Sentence> ParakeetRun::run(const float *samples, size_t count, size_t offset,
																			 const std::function<bool()> &stale, const parakeet::LangFilter *filter,
																			 const parakeet::HintTrie *hints) {
	Ort::RunOptions options;
	struct Guard {
		ParakeetRun &owner;
		~Guard() {
			std::lock_guard lock(owner.mux);
			owner.running = nullptr;
		}
	} guard{*this};
	{
		std::lock_guard lock(mux);
		running = &options;
		if (stale()) options.SetTerminate();
	}
	try {
		return model->transcribe(samples, count, offset, options, stale, filter, hints);
	} catch (const Ort::Exception &) {
		if (!stale()) throw;
		return {};
	}
}
