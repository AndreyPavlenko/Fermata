#pragma once

#include <atomic>
#include <memory>
#include <string>
#include <vector>

#include "Translator.h"

/**
 * Translates with an instruction-tuned GGUF model of llama.cpp, using the
 * preceding lines as context. The model loads on the first translate() and is
 * shared by all the instances with the same path and gpu.
 */
class LlmTranslator : public Translator {
public:
	LlmTranslator(std::string path, bool gpu, const std::atomic_bool *stop);
	~LlmTranslator() override;

	std::vector<std::string> translate(const std::vector<std::string> &texts, const std::string &src,
																		 const std::string &tgt, const std::vector<TranslatedLine> &before) override;

private:
	struct Engine;
	std::string path;
	bool gpu;
	const std::atomic_bool *stop;
	std::shared_ptr<Engine> engine;
};
