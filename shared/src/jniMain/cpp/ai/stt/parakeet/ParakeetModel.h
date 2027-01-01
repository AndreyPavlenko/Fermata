#pragma once

#include "ParakeetLang.h"
#include "ai/stt/Transcriber.h"
#include <atomic>
#include <condition_variable>
#include <filesystem>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <onnxruntime_cxx_api.h>
#include <string>
#include <string_view>
#include <vector>

class ParakeetModel {
public:
	static std::shared_ptr<ParakeetModel> acquire(const std::string &dir);
	void interactive(bool active);
	void wake();
	void defer(const std::function<bool()> &abort);
	std::shared_ptr<const parakeet::LangFilter> langFilter(std::string_view lang);
	[[nodiscard]] parakeet::HintTrie buildHints(const std::vector<std::string> &hints) const;
	std::vector<Sentence> transcribe(const float *samples, size_t count, size_t offset, Ort::RunOptions &options,
																	 const std::function<bool()> &abort, const parakeet::LangFilter *filter = nullptr,
																	 const parakeet::HintTrie *hints = nullptr);

private:
	explicit ParakeetModel(const std::filesystem::path &dir);
	std::vector<std::string> pieces;
	parakeet::FirstByteIndex pieceIndex;
	Ort::Session mel, encoder, decoder;
	std::mutex mux;
	std::condition_variable cv;
	std::atomic<int> interactivePending{0};
	std::map<std::string, std::shared_ptr<const parakeet::LangFilter>> filters;
};

// Per-worker cancellation. Only the immutable model and ORT sessions are shared.
struct ParakeetRun {
	explicit ParakeetRun(const char *dir) : model(ParakeetModel::acquire(dir)) {}
	std::shared_ptr<ParakeetModel> model;
	void abort();
	std::vector<Sentence> run(const float *samples, size_t count, size_t offset, const std::function<bool()> &stale,
														const parakeet::LangFilter *filter = nullptr, const parakeet::HintTrie *hints = nullptr);

private:
	std::mutex mux;
	Ort::RunOptions *running = nullptr;
};
