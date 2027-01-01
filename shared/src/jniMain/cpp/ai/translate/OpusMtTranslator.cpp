#include "OpusMtTranslator.h"

#include <algorithm>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <stdexcept>
#include <thread>

#include <ctranslate2/translator.h>
#include <sentencepiece_processor.h>

#include "base/Log.h"

namespace {
constexpr size_t maxLoaded = 2;

size_t threads() {
	// Whisper runs at the same time and takes most cores.
	return std::clamp<size_t>(std::thread::hardware_concurrency() / 4, 1, 4);
}

void load(sentencepiece::SentencePieceProcessor &spm, const std::filesystem::path &path) {
	if (const auto status = spm.Load(path.string()); !status.ok())
		throw std::runtime_error("Failed to load " + path.string() + ": " + status.ToString());
}
} // namespace

struct OpusMtTranslator::Model {
	ctranslate2::Translator translator;
	sentencepiece::SentencePieceProcessor source;
	sentencepiece::SentencePieceProcessor target;

	explicit Model(const std::filesystem::path &dir)
			: translator(dir.string(), ctranslate2::Device::CPU, ctranslate2::ComputeType::INT8, {0}, false,
									 {threads(), 0, -1}) {
		load(source, dir / "source.spm");
		load(target, dir / "target.spm");
	}

	std::vector<std::string> translate(const std::vector<std::string> &texts, const std::vector<std::string> &prefix) {
		std::vector<std::vector<std::string>> batch(texts.size());
		size_t maxLength = 0;
		for (size_t i = 0; i < texts.size(); ++i) {
			auto &tokens = batch[i] = prefix;
			std::vector<std::string> pieces;
			source.Encode(texts[i], &pieces);
			tokens.insert(tokens.end(), std::make_move_iterator(pieces.begin()), std::make_move_iterator(pieces.end()));
			tokens.emplace_back("</s>");
			maxLength = std::max(maxLength, tokens.size());
		}
		ctranslate2::TranslationOptions options;
		options.beam_size = 2;
		options.max_decoding_length = std::min<size_t>(256, maxLength * 2 + 8);
		auto results = translator.translate_batch(batch, options);
		std::vector<std::string> out(results.size());
		for (size_t i = 0; i < results.size(); ++i)
			if (!results[i].hypotheses.empty()) target.Decode(results[i].hypotheses[0], &out[i]);
		return out;
	}
};

OpusMtTranslator::OpusMtTranslator(std::string modelsDir) : dir(std::move(modelsDir)) {}

OpusMtTranslator::~OpusMtTranslator() = default;

OpusMtTranslator::Model *OpusMtTranslator::model(const std::string &pair) {
	if (auto it = std::find_if(models.begin(), models.end(), [&](const auto &m) { return m.first == pair; });
			it != models.end()) {
		models.splice(models.begin(), models, it);
		return models.front().second.get();
	}
	const auto path = std::filesystem::path(dir) / pair;
	std::error_code ec;
	if (!std::filesystem::exists(path / "model.bin", ec)) return nullptr;
	LOG_I("Loading Opus-MT model %s", pair.c_str());
	try {
		auto m = std::make_unique<Model>(path);
		if (models.size() >= maxLoaded) models.pop_back();
		models.emplace_front(pair, std::move(m));
		return models.front().second.get();
	} catch (const std::exception &e) {
		// Reported missing: the app deletes the broken files.
		LOG_E("Failed to load Opus-MT model %s: %s", pair.c_str(), e.what());
		return nullptr;
	}
}

std::vector<std::string> OpusMtTranslator::translate(const std::vector<std::string> &texts, const std::string &src,
																										 const std::string &tgt, const std::vector<TranslatedLine> &) {
	if (texts.empty()) return {};
	std::vector<std::pair<Model *, std::vector<std::string>>> steps;
	std::ifstream route(std::filesystem::path(dir) / "routes" / (src + '-' + tgt));
	for (std::string line; std::getline(route, line);) {
		std::istringstream in(line);
		std::string pair;
		in >> pair;
		// A pivot loads two: the second load evicts neither, the first is the most recent.
		// A longer route would evict a model an earlier step points to.
		if (steps.size() == maxLoaded) return {};
		auto *m = model(pair);
		if (!m) return {};
		auto &prefix = steps.emplace_back(m, std::vector<std::string>{}).second;
		for (std::string token; in >> token;) prefix.push_back(std::move(token));
	}
	if (steps.empty()) return {};
	auto out = texts;
	for (const auto &[m, prefix] : steps) out = m->translate(out, prefix);
	return out;
}
