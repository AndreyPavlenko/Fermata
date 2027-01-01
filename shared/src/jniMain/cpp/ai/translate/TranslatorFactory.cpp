#include "LlmTranslator.h"
#include "OpusMtTranslator.h"
#include "base/Log.h"

std::unique_ptr<Translator> createTranslator(const std::string &impl, const std::string &path,
																						 const std::atomic_bool *stop) {
	if (impl == "opusmt") return std::make_unique<OpusMtTranslator>(path);
	if (impl == "llm-gpu" || impl == "llm-cpu") return std::make_unique<LlmTranslator>(path, impl == "llm-gpu", stop);
	LOG_W("Unknown translator: %s", impl.c_str());
	return nullptr;
}
