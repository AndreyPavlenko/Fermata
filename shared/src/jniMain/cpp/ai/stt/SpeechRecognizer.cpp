#include "SpeechRecognizer.h"
#include "AsrModelPath.h"
#ifdef FERMATA_PARAKEET
#include "ai/stt/parakeet/ParakeetRecognizer.h"
#endif
#include "ai/stt/whisper/WhisperRecognizer.h"

namespace {
constexpr int msToSamples(int ms) { return ms * WHISPER_SAMPLE_RATE / 1000; }
constexpr int vadWindow = 512; // Silero frame at 16 kHz; whisper_vad_* does not expose it.
constexpr float speechThreshold = 0.5f;
constexpr int minSpeech = msToSamples(96); // Shorter bursts are clicks.
constexpr int preRoll = msToSamples(300);
constexpr int endSilence = msToSamples(800);
constexpr int maxUtterance = msToSamples(28000);
constexpr int noSpeechTimeout = msToSamples(5000);
static_assert(preRoll >= vadWindow, "pre-roll must retain the samples not yet seen by VAD");
} // namespace

std::unique_ptr<SpeechRecognizer> createRecognizer(const char *modelPath, const char *vadPath, bool useGPU) {
	if (isParakeetModelPath(utf8Path(modelPath)))
#ifdef FERMATA_PARAKEET
		return std::make_unique<ParakeetRecognizer>(modelPath, vadPath);
#else
		throw std::runtime_error("Built without Parakeet");
#endif
	return std::make_unique<WhisperRecognizer>(modelPath, vadPath, useGPU);
}

SpeechRecognizer::SpeechRecognizer(const char *path) : Transcriber(1, 1), vad(loadVadContext(path)) {
	if (!vad) throw std::runtime_error("Failed to load VAD model");
}

SpeechRecognizer::~SpeechRecognizer() { whisper_vad_free(vad); }

void SpeechRecognizer::reset() {
	Transcriber::reset();
	onSpeechEnd();
}

void SpeechRecognizer::start(std::string_view tag, std::vector<std::string> hints) {
	reset();
	prepareUtterance(tag, std::move(hints));
	whisper_vad_reset_state(vad);
	analyzed = speechRun = silence = idle = 0;
	speechStart = -1;
	done = false;
	std::lock_guard lock(resultMux);
	pending.reset();
	terminal.reset();
	closed = false;
}

void SpeechRecognizer::publish(Result r) {
	{
		std::lock_guard lock(resultMux);
		if (closed) return;
		if (r.kind == 'P' || r.kind == 'R') {
			if (!pending || pending->kind != 'R') pending = std::move(r);
		} else {
			pending.reset();
			terminal = std::move(r);
			closed = true;
		}
	}
	resultCv.notify_one();
}

std::optional<SpeechRecognizer::Result> SpeechRecognizer::poll(int timeoutMs) {
	std::unique_lock lock(resultMux);
	if (!resultCv.wait_for(lock, std::chrono::milliseconds(timeoutMs), [this] { return pending || terminal; }))
		return std::nullopt;
	return std::exchange(terminal ? terminal : pending, std::nullopt);
}

size_t SpeechRecognizer::finish(Result r) {
	onSpeechEnd();
	publish(std::move(r));
	done = true;
	return 0;
}

size_t SpeechRecognizer::process(RingBuffer<Sentence> &, RingBuffer<float> &samples, size_t, bool) {
	const auto [begin, end] = samples.flatten(true);
	if (done || !begin) return 0;
	const int count = static_cast<int>(end - begin);

	// The tail shorter than a frame waits for the next pass.
	if (const int n = (count - analyzed) / vadWindow * vadWindow; n > 0) {
		std::shared_lock lock(backendMutex);
		if (!whisper_vad_detect_speech_no_reset(vad, begin + analyzed, n))
			return finish({'E', "Voice activity detection failed"});
		const float *probs = whisper_vad_probs(vad);
		for (int i = 0, frames = n / vadWindow; i < frames; ++i) {
			if (probs[i] < speechThreshold) {
				silence += vadWindow;
				speechRun = 0;
			} else {
				silence = 0;
				if (speechStart < 0 && (speechRun += vadWindow) >= minSpeech) {
					speechStart = std::max(0, analyzed + (i + 1) * vadWindow - speechRun - preRoll);
					onSpeechStart();
				}
			}
		}
		if (speechStart < 0) idle += n;
		analyzed += n;
	}

	if (speechStart < 0) {
		if (idle >= noSpeechTimeout) return finish({'F', {}});
		const int keep = std::min(count, preRoll);
		analyzed -= count - keep;
		return keep;
	}

	const float *utterance = begin + speechStart;
	const int length = count - speechStart;
	if (silence >= endSilence || length >= maxUtterance) {
		// Trailing silence beyond the pre-roll length only invites hallucinations.
		auto text = decode(utterance, std::min(length, analyzed - speechStart - silence + preRoll), false);
		return finish(text ? Result{'F', std::move(*text)} : Result{'E', "Speech recognition failed"});
	}
	auto text = decode(utterance, length, true);
	if (!text) return finish({'E', "Speech recognition failed"});
	if (!text->empty()) publish({'P', std::move(*text)});
	analyzed -= speechStart;
	speechStart = 0;
	return length;
}
