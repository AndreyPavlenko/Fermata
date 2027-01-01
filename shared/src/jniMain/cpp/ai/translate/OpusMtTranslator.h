#pragma once

#include <list>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "Translator.h"

/**
 * Opus-MT (Marian) models converted to CTranslate2, int8 on the CPU. A model is
 * the directory modelsDir/<pair> with model.bin, its vocabulary and
 * source.spm/target.spm. The app writes the route of src to tgt to
 * modelsDir/routes/<src>-<tgt>: a "<pair> [prefix tokens]" line per step, the
 * prefix selecting the target of a multilingual model (e.g. ">>rus<<").
 */
class OpusMtTranslator : public Translator {
public:
	explicit OpusMtTranslator(std::string modelsDir);
	~OpusMtTranslator() override;

	std::vector<std::string> translate(const std::vector<std::string> &texts, const std::string &src,
																		 const std::string &tgt, const std::vector<TranslatedLine> &before) override;

private:
	struct Model;
	std::string dir;
	// Most recently used first; a pivot needs two loaded at once.
	std::list<std::pair<std::string, std::unique_ptr<Model>>> models;

	// nullptr if the pair is missing or broken.
	Model *model(const std::string &pair);
};
