#pragma once

#include "Transcriber.h"
#include "ai/stt/whisper/WhisperLang.h"
#include <memory>

/** Upper bound of the lookahead, seconds; exposed to the Kotlin slider via JNI. */
constexpr unsigned maxLookaheadSec = 30;

std::unique_ptr<Transcriber<>> createTranscriber(const char *model, const char *lang, const char *vad, bool gpu,
																								 size_t chunkDurationSec, size_t lookaheadMs, bool offline = false);
