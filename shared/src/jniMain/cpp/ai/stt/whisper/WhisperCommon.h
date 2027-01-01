#pragma once

#include <utility>

#include "WhisperLang.h"
#include "ai/GgmlBackends.h"
#include "whisper.h"

/** Loads the model on the best GPU if requested, falling back to CPU; returns the context and whether it uses GPU. */
std::pair<whisper_context *, bool> loadWhisperContext(const char *modelPath, bool useGPU);

/** Greedy sampling on the worker thread count, console output off. */
whisper_full_params baseWhisperParams();

/** CPU encoder context scaled to the sample count instead of the fixed 30 s window. */
int scaledAudioCtx(int samples);

void logVadCpuLimitation();

whisper_vad_context *loadVadContext(const char *path);
