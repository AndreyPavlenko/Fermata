#include "TranscriberFactory.h"
#include "AsrModelPath.h"
#ifdef FERMATA_PARAKEET
#include "ai/stt/parakeet/ParakeetTranscriber.h"
#endif
#include "ai/stt/whisper/WhisperTranscriber.h"

std::unique_ptr<Transcriber<>> createTranscriber(const char *model, const char *lang, const char *vad, bool gpu,
																								 size_t chunkDurationSec, size_t lookaheadMs, bool offline) {
	if (isParakeetModelPath(utf8Path(model)))
#ifdef FERMATA_PARAKEET
		return std::make_unique<ParakeetTranscriber>(model, lang, vad, chunkDurationSec, lookaheadMs, offline);
#else
		throw std::runtime_error("Built without Parakeet");
#endif
	return std::make_unique<WhisperTranscriber>(model, lang, vad, gpu, chunkDurationSec, lookaheadMs, offline);
}
