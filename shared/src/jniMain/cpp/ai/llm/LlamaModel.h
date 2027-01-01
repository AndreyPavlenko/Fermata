#pragma once

#include <atomic>
#include <exception>
#include <string>

// Brings llama's common.h, which sentencepiece's include path would shadow here: include this only in .cpp files.
#include "chat.h"
#include "llama-cpp.h"

/** Thrown when the caller's stop flag is set. */
struct Cancelled : std::exception {
	[[nodiscard]] const char *what() const noexcept override { return "Cancelled"; }
};

/** A GGUF chat model with its context. */
struct LlamaModel {
	llama_model_ptr modelPtr; // Outlives ctxPtr.
	llama_context_ptr ctxPtr;
	llama_model *model = nullptr;
	llama_context *ctx = nullptr;
	const llama_vocab *vocab = nullptr;
	common_chat_templates_ptr tmpls;
	bool gpu; // False after a fallback to the CPU.

	/** Setting stop, used only during the construction, aborts it with Cancelled. */
	LlamaModel(const std::string &path, bool useGpu, int nCtx, const std::atomic_bool *stop = nullptr);
};
