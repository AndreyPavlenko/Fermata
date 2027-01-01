#include "WhisperElement.h"

#include <gst/audio/audio.h>

#include <algorithm>
#include <atomic>
#include <cassert>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "TranscriberFactory.h"
#include "ai/translate/Translator.h"

namespace {

enum {
	PROP_0,
	PROP_MODEL_PATH,
	PROP_VAD_MODEL_PATH,
	PROP_LANGUAGE,
	PROP_USE_GPU,
	PROP_CHUNK_DURATION_MS,
	PROP_LOOKAHEAD_MS,
	PROP_ENABLED,
};

GstStaticPadTemplate kSinkTemplate =
		GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS, GST_STATIC_CAPS("audio/x-raw"));

GstStaticPadTemplate kSrcTemplate =
		GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS, GST_STATIC_CAPS("audio/x-raw"));
} // namespace

// All C++ members live here rather than directly in the GObject instance:
// GObject allocates instances with a raw zeroing alloc and never runs C++
// constructors/destructors, so members placed inline each need a manual
// placement-new in _init and a matching explicit destructor call in _finalize.
// One owned pointer collapses that bookkeeping (and the bugs from forgetting
// half of it) into a single new/delete.
struct WeakObject {
	explicit WeakObject(GObject *target) { g_weak_ref_init(&ref, target); }
	~WeakObject() { g_weak_ref_clear(&ref); }

	GWeakRef ref{};
};

// Declared before the queue: the queue's worker uses it until joined.
struct CallbackTarget {
	explicit CallbackTarget(GObject *target);

	WeakObject object;
	TranslationQueue translation;
};

struct Build {
	std::mutex mux;
	std::condition_variable cv;
	std::unique_ptr<Transcriber<>> transcriber;
	std::string error;
	unsigned producer = 0; // the transcriber's id in the translation queue, set before sharing
	std::atomic_bool ready{false};
	std::atomic_bool cancelled{false};
	bool aborted{false};	// guarded by mux; wakes chain() wait on flush
	bool timedOut{false}; // guarded by mux; avoids waiting again per buffer after timeout
};

// Destroys on a background thread: joining workers must neither block the
// caller nor run on the worker itself, e.g. when its unref finalizes the element.
static void fermata_whisper_reap(std::shared_ptr<void> garbage) {
	if (!garbage) return;
	struct Reaper {
		std::mutex mux;
		std::condition_variable cv;
		std::deque<std::shared_ptr<void>> queue;
	};
	static auto *reaper = new Reaper;
	static std::once_flag started;
	std::call_once(started, [] {
		std::thread([] {
			for (;;) {
				std::shared_ptr<void> next;
				{
					std::unique_lock<std::mutex> lock(reaper->mux);
					reaper->cv.wait(lock, [] { return !reaper->queue.empty(); });
					next = std::move(reaper->queue.front());
					reaper->queue.pop_front();
				}
			}
		}).detach();
	});
	{
		std::lock_guard<std::mutex> lock(reaper->mux);
		reaper->queue.push_back(std::move(garbage));
	}
	reaper->cv.notify_one();
}

// By value: consumes the caller's reference.
// NOLINTNEXTLINE(performance-unnecessary-value-param)
static void fermata_whisper_dispose_build(std::shared_ptr<Build> build) {
	if (!build) return;
	std::unique_ptr<Transcriber<>> garbage;
	{
		std::lock_guard<std::mutex> lock(build->mux);
		build->cancelled.store(true, std::memory_order_release);
		if (build->ready.load(std::memory_order_acquire)) garbage = std::move(build->transcriber);
	}
	build->cv.notify_all();
	fermata_whisper_reap(std::move(garbage));
}

struct Priv {
	// Properties, only touched under GST_OBJECT_LOCK.
	std::string modelPath;
	std::string vadModelPath;
	std::string language{"auto"};
	gboolean useGpu = FALSE;
	guint chunkDurationMs = 3000;
	guint lookaheadMs = 10000;
	// Written under GST_OBJECT_LOCK; read by chain() without it.
	std::atomic<bool> enabled{false};
	// Set by set_property, consumed by the streaming thread. Cheaper and simpler
	// than mirroring every property to compare against later, and it makes the
	// "rebuild the model" vs "just re-pin the language" distinction explicit
	// instead of implied by which of five shadow fields differs.
	bool rebuild = false;
	bool relang = false;
	std::atomic<bool> flushing{false};
	std::atomic<guint> prerollFrames{0};
	std::atomic<bool> blocking{false};
	// Under cueMutex, held while calling cue: clearing waits for in-flight
	// calls, so data stays valid. Never taken with the object lock.
	std::mutex cueMutex;
	FermataWhisperCueFunc cue = nullptr;
	gpointer cueData = nullptr;

	// Written by the streaming thread under GST_OBJECT_LOCK, read there without.
	// segment.format stays UNDEFINED until a SEGMENT event arrives.
	GstSegment segment{};

	// Streaming-thread-only state (chain is never called concurrently).
	bool warnedNonTimeSegment = false;
	GstAudioInfo audioInfo{};
	GstAudioConverter *conv = nullptr;
	std::vector<float> pcm;
	guint64 lastEndMs = 0;	// End of the last transcribed buffer, 0 if unknown.
	unsigned producers = 0; // Builds started, the last one's producer id.

	// The transcriber owns its worker thread; created/destroyed/reset only from
	// the streaming thread (gst_pad chain / sink_event / change_state), so it
	// needs no extra locking beyond what Transcriber<> already does internally.
	std::unique_ptr<Transcriber<>> transcriber;
	std::shared_ptr<CallbackTarget> callbackTarget;
	// Guarded by GST_OBJECT_LOCK: also read by FLUSH_START and PAUSED_TO_READY.
	std::shared_ptr<Build> build;

	Priv() { gst_segment_init(&segment, GST_FORMAT_UNDEFINED); }
	~Priv() {
		if (conv) gst_audio_converter_free(conv);
	}
};

struct _FermataWhisper {
	GstElement parent;

	GstPad *sinkpad;
	GstPad *srcpad;
	Priv *priv;
};

GST_DEBUG_CATEGORY_STATIC(fermata_whisper_debug);
#define GST_CAT_DEFAULT fermata_whisper_debug

G_DEFINE_TYPE(FermataWhisper, fermata_whisper, GST_TYPE_ELEMENT)

// Sentence times are running time; the cue func gets stream time.
static void fermata_whisper_emit_cues(FermataWhisper *self, const Sentence &s, const std::string &translation,
																			const std::string &tgt) {
	assert(s.start <= s.end);
	Priv *p = self->priv;
	GST_OBJECT_LOCK(self);
	const GstSegment segment = p->segment;
	GST_OBJECT_UNLOCK(self);
	if (segment.format != GST_FORMAT_TIME) return;
	const auto streamMs = [&segment](guint64 ms) {
		const guint64 pos = gst_segment_position_from_running_time(&segment, GST_FORMAT_TIME, ms * GST_MSECOND);
		const guint64 t = gst_segment_to_stream_time(&segment, GST_FORMAT_TIME, pos);
		return GST_CLOCK_TIME_IS_VALID(t) ? t / GST_MSECOND : GST_CLOCK_TIME_NONE;
	};
	const guint64 start = streamMs(s.start), end = streamMs(s.end);
	if (start == GST_CLOCK_TIME_NONE || end == GST_CLOCK_TIME_NONE) return;
	std::lock_guard<std::mutex> lock(p->cueMutex);
	if (p->cue) p->cue(p->cueData, start, end, s.text.c_str(), translation.c_str(), tgt.c_str());
}

// Replaces the transcriber, dropping what the old one, reaped asynchronously, still produces.
// Streaming thread only, or with streaming stopped.
static void fermata_whisper_install(Priv *p, std::unique_ptr<Transcriber<>> next = nullptr, unsigned producer = 0) {
	p->callbackTarget->translation.setProducer(producer);
	fermata_whisper_reap(std::move(p->transcriber));
	p->transcriber = std::move(next);
}

// Applies whatever set_property recorded since the last call. Runs per buffer,
// so the common "nothing changed" path must stay cheap: one lock, two bools,
// no string copies. Streaming thread only.
static void fermata_whisper_sync_config(FermataWhisper *self) {
	Priv *p = self->priv;
	std::string model, vad, lang;
	gboolean useGpu = FALSE;
	guint chunkMs = 0, lookaheadMs = 0;
	bool rebuild, relang;

	std::shared_ptr<Build> done;

	GST_OBJECT_LOCK(self);
	rebuild = p->rebuild;
	relang = p->relang;
	p->rebuild = p->relang = false;
	if (p->build && p->build->ready.load(std::memory_order_acquire)) done = std::move(p->build);
	if (rebuild || relang) {
		// Disabled: no model, so the transcriber goes and nothing is allocated.
		if (p->enabled.load(std::memory_order_relaxed)) {
			model = p->modelPath;
			vad = p->vadModelPath;
		}
		lang = p->language.empty() ? "auto" : p->language;
		useGpu = p->useGpu;
		chunkMs = p->chunkDurationMs;
		lookaheadMs = p->lookaheadMs;
	}
	GST_OBJECT_UNLOCK(self);

	if (done) {
		std::unique_ptr<Transcriber<>> next;
		std::string error;
		bool cancelled;
		{
			std::lock_guard<std::mutex> lock(done->mux);
			next = std::move(done->transcriber);
			error = std::move(done->error);
			cancelled = done->cancelled.load(std::memory_order_acquire);
		}
		if (next) {
			fermata_whisper_install(p, std::move(next), done->producer);
			// The language may have changed while the model was loading.
			GST_OBJECT_LOCK(self);
			lang = p->language.empty() ? "auto" : p->language;
			GST_OBJECT_UNLOCK(self);
			relang = true;
		} else if (!cancelled) {
			fermata_whisper_install(p);
			// Not an error: playback continues, only without subtitles.
			GST_ELEMENT_WARNING(self, RESOURCE, FAILED, ("Failed to load ASR model: %s", error.c_str()), (nullptr));
		}
	}

	if (!rebuild) {
		if (relang && p->transcriber) p->transcriber->setLanguage(lang);
		return;
	}
	if (model.empty()) {
		std::shared_ptr<Build> old;
		GST_OBJECT_LOCK(self);
		old = std::move(p->build);
		GST_OBJECT_UNLOCK(self);
		fermata_whisper_dispose_build(std::move(old));
		fermata_whisper_install(p); // passthrough
		return;
	}
	// Keep any existing transcriber running while a rebuild loads; only the first
	// load (when p->transcriber is null) blocks chain().
	auto build = std::make_shared<Build>();
	build->producer = ++p->producers;
	std::shared_ptr<Build> old;
	GST_OBJECT_LOCK(self);
	old = std::move(p->build);
	if (p->flushing) build->aborted = true;
	p->build = build;
	GST_OBJECT_UNLOCK(self);
	fermata_whisper_dispose_build(std::move(old));
	auto target = p->callbackTarget;
	std::thread([build, target, model = std::move(model), vad = std::move(vad), lang = std::move(lang), useGpu, chunkMs,
							 lookaheadMs] {
		std::unique_ptr<Transcriber<>> transcriber;
		std::string error;
		try {
			if (!build->cancelled.load(std::memory_order_acquire)) {
				const auto chunk = std::max(1u, std::min(chunkMs / 1000, lookaheadMs / 3000));
				transcriber = createTranscriber(model.c_str(), lang.c_str(), vad.c_str(), useGpu, chunk, lookaheadMs);
				transcriber->onSentence = [target, id = build->producer](const Sentence &s) {
					target->translation.push(s, id);
				};
			}
		} catch (const std::exception &e) {
			error = e.what();
		}
		{
			std::lock_guard<std::mutex> lock(build->mux);
			if (!build->cancelled.load(std::memory_order_acquire)) {
				build->transcriber = std::move(transcriber);
				build->error = std::move(error);
			}
			build->ready.store(true, std::memory_order_release);
		}
		build->cv.notify_all();
	}).detach();
}

// Drops in-flight work and re-pins the configured language, undoing whatever
// auto-detection latched onto the previous stream. Streaming thread only
// (called from FLUSH_STOP). Does not join the worker: it resets itself.
static void fermata_whisper_reset(FermataWhisper *self) {
	Priv *p = self->priv;
	if (p->conv) gst_audio_converter_reset(p->conv);
	p->lastEndMs = 0;
	if (p->transcriber) {
		GST_OBJECT_LOCK(self);
		std::string lang = p->language.empty() ? "auto" : p->language;
		GST_OBJECT_UNLOCK(self);
		p->transcriber->requestReset();
		p->transcriber->setLanguage(lang);
	}
	p->callbackTarget->translation.clear();
}

// Drain both stages, not just the first pass to finish. A flush or shutdown must be able to
// unblock the streaming thread before the parent element takes STREAM_LOCK.
static void fermata_whisper_wait(FermataWhisper *self, std::chrono::milliseconds timeout) {
	using namespace std::chrono;
	auto *p = self->priv;
	const auto deadline = steady_clock::now() + timeout;
	while (!p->flushing && p->enabled) {
		if (p->transcriber->waitIdle(milliseconds(50)) && p->callbackTarget->translation.waitIdle(milliseconds(50))) return;
		if (steady_clock::now() >= deadline) {
			GST_WARNING_OBJECT(self, "timed out waiting for subtitles after %lld ms",
												 static_cast<long long>(timeout.count()));
			return;
		}
	}
}

static GstFlowReturn fermata_whisper_chain(GstPad *, GstObject *parent, GstBuffer *buf) {
	auto *self = FERMATA_WHISPER(parent);
	Priv *p = self->priv;

	fermata_whisper_sync_config(self);
	if (!p->transcriber) {
		std::shared_ptr<Build> build;
		GST_OBJECT_LOCK(self);
		build = p->build;
		GST_OBJECT_UNLOCK(self);
		if (build) {
			bool aborted = false;
			{
				std::unique_lock<std::mutex> lock(build->mux);
				if (!build->timedOut && !build->cv.wait_for(lock, std::chrono::seconds(30), [&] {
							return build->ready.load(std::memory_order_acquire) || build->cancelled.load(std::memory_order_acquire) ||
										 build->aborted;
						})) {
					build->timedOut = true;
					GST_WARNING_OBJECT(self, "timed out waiting for ASR model to load");
				}
				aborted = build->cancelled.load(std::memory_order_acquire) || build->aborted;
			}
			// Disabling cancels the load: the buffer then passes through.
			if (aborted && p->enabled.load(std::memory_order_relaxed)) {
				gst_buffer_unref(buf);
				return GST_FLOW_FLUSHING;
			}
			fermata_whisper_sync_config(self);
		}
	}
	if (!p->transcriber) return gst_pad_push(self->srcpad, buf); // passthrough

	GstClockTime pts = GST_BUFFER_PTS(buf);
	guint64 nowMs = 0;
	if (p->segment.format == GST_FORMAT_TIME && GST_CLOCK_TIME_IS_VALID(pts)) {
		// Running time: monotonic across segments; emit_cues maps it back to stream time.
		GstClockTime runningTime = gst_segment_to_running_time(&p->segment, GST_FORMAT_TIME, pts);
		if (GST_CLOCK_TIME_IS_VALID(runningTime)) nowMs = static_cast<guint64>(runningTime / GST_MSECOND);
	}

	if (!GST_BUFFER_FLAG_IS_SET(buf, GST_BUFFER_FLAG_GAP)) {
		if (!p->conv) {
			GST_ELEMENT_ERROR(self, STREAM, FORMAT, ("Audio CAPS not configured"),
												("Cannot transcribe without an audio converter"));
			gst_buffer_unref(buf);
			return GST_FLOW_NOT_NEGOTIATED;
		}
		GstAudioBuffer audio;
		if (gst_audio_buffer_map(&audio, &p->audioInfo, buf, GST_MAP_READ)) {
			// Retained transcriber audio must not be joined across a real time jump;
			// live segment joins flag DISCONT with contiguous timestamps.
			if (GST_BUFFER_FLAG_IS_SET(buf, GST_BUFFER_FLAG_DISCONT) && p->lastEndMs &&
					(nowMs + 50 < p->lastEndMs || nowMs > p->lastEndMs + 500))
				fermata_whisper_reset(self);
			gsize frames = gst_audio_converter_get_out_frames(p->conv, audio.n_samples);
			p->pcm.resize(std::max<gsize>(frames, 1));
			gpointer output[] = {p->pcm.data()};
			gboolean converted = gst_audio_converter_samples(p->conv, GST_AUDIO_CONVERTER_FLAG_NONE, audio.planes,
																											 audio.n_samples, output, frames);
			gst_audio_buffer_unmap(&audio);
			if (!converted) {
				GST_ELEMENT_ERROR(self, STREAM, FORMAT, ("Audio conversion failed"),
													("Cannot convert audio for transcription"));
				gst_buffer_unref(buf);
				return GST_FLOW_ERROR;
			}
			if (frames) {
				p->transcriber->addSamples(nowMs, p->pcm.data(), frames);
				p->lastEndMs = nowMs + frames * 1000 / 16000;
				// While playback is paused for prebuffering, bound the initial burst and let the
				// first translation finish before this buffer can open the downstream gate.
				auto left = p->prerollFrames.load();
				if (left) {
					const auto remaining = left - std::min<gsize>(left, frames);
					if (p->prerollFrames.compare_exchange_strong(left, remaining) && !remaining)
						fermata_whisper_wait(self, std::chrono::seconds(15));
				}
				if (p->blocking.load(std::memory_order_relaxed)) fermata_whisper_wait(self, std::chrono::seconds(15));
			}
		} else {
			GST_WARNING_OBJECT(self, "audio buffer map failed");
		}
	}

	return gst_pad_push(self->srcpad, buf);
}

static gboolean fermata_whisper_sink_event(GstPad *, GstObject *parent, GstEvent *event) {
	auto *self = FERMATA_WHISPER(parent);
	Priv *p = self->priv;
	switch (GST_EVENT_TYPE(event)) {
	case GST_EVENT_CAPS: {
		GstCaps *caps = nullptr;
		gst_event_parse_caps(event, &caps);
		if (p->conv) gst_audio_converter_free(p->conv);
		p->conv = nullptr;
		p->pcm.clear();
		p->lastEndMs = 0;
		GstAudioInfo out;
		gst_audio_info_set_format(&out, GST_AUDIO_FORMAT_F32LE, 16000, 1, nullptr);
		if (!caps || !gst_audio_info_from_caps(&p->audioInfo, caps) ||
				!(p->conv = gst_audio_converter_new(GST_AUDIO_CONVERTER_FLAG_NONE, &p->audioInfo, &out, nullptr))) {
			GST_ELEMENT_ERROR(self, STREAM, FORMAT, ("Unsupported audio CAPS"), ("Cannot configure Whisper audio converter"));
			gst_event_unref(event);
			return FALSE;
		}
		break;
	}
	case GST_EVENT_SEGMENT: {
		const GstSegment *segment = nullptr;
		gst_event_parse_segment(event, &segment);
		if (segment) {
			GST_OBJECT_LOCK(self);
			gst_segment_copy_into(segment, &p->segment);
			GST_OBJECT_UNLOCK(self);
			if (segment->format != GST_FORMAT_TIME && !p->warnedNonTimeSegment) {
				GST_WARNING_OBJECT(self, "non-TIME segment; timestamps use zero");
				p->warnedNonTimeSegment = true;
			}
		}
		break;
	}
	case GST_EVENT_FLUSH_START: {
		std::shared_ptr<Build> build;
		GST_OBJECT_LOCK(self);
		p->flushing = true;
		p->prerollFrames = 0;
		build = p->build;
		GST_OBJECT_UNLOCK(self);
		if (build) {
			{
				std::lock_guard<std::mutex> lock(build->mux);
				build->aborted = true;
			}
			build->cv.notify_all();
		}
		break;
	}
	case GST_EVENT_FLUSH_STOP: {
		std::shared_ptr<Build> build;
		GST_OBJECT_LOCK(self);
		p->flushing = false;
		build = p->build;
		GST_OBJECT_UNLOCK(self);
		if (build) {
			std::lock_guard<std::mutex> lock(build->mux);
			build->aborted = false;
		}
		fermata_whisper_reset(self);
		break;
	}
	case GST_EVENT_EOS: {
		if (p->transcriber) {
			p->transcriber->requestProcess(true);
			guint chunkMs;
			GST_OBJECT_LOCK(self);
			chunkMs = p->chunkDurationMs;
			GST_OBJECT_UNLOCK(self);
			const auto timeout = std::min(std::chrono::milliseconds(5000), std::chrono::milliseconds(2 * chunkMs));
			fermata_whisper_wait(self, timeout);
		}
		break;
	}
	default:
		break;
	}
	// A plain GstElement, unlike GstBaseTransform, does not forward sink events
	// to the src pad by itself: gst_pad_event_default() on a sink pad handles
	// them locally and stops there. Without forwarding CAPS/STREAM_START/SEGMENT
	// ourselves the downstream sink never gets configured and the pipeline hangs
	// in ASYNC preroll forever.
	return gst_pad_push_event(self->srcpad, event);
}

static gboolean fermata_whisper_sink_query(GstPad *pad, GstObject *parent, GstQuery *query) {
	auto *self = FERMATA_WHISPER(parent);
	switch (GST_QUERY_TYPE(query)) {
	case GST_QUERY_CAPS:
	case GST_QUERY_ACCEPT_CAPS:
		// Passthrough caps: what downstream accepts is exactly what we accept.
		return gst_pad_peer_query(self->srcpad, query) || gst_pad_query_default(pad, parent, query);
	default:
		return gst_pad_query_default(pad, parent, query);
	}
}

static gboolean fermata_whisper_src_query(GstPad *pad, GstObject *parent, GstQuery *query) {
	auto *self = FERMATA_WHISPER(parent);
	if (GST_QUERY_TYPE(query) == GST_QUERY_ALLOCATION)
		return gst_pad_peer_query(self->sinkpad, query); // we allocate nothing
	return gst_pad_query_default(pad, parent, query);
}

static GstStateChangeReturn fermata_whisper_change_state(GstElement *element, GstStateChange transition) {
	auto *self = FERMATA_WHISPER(element);
	Priv *p = self->priv;
	if (transition == GST_STATE_CHANGE_PAUSED_TO_READY) {
		// Unblock any chain() wait before parent_class->change_state acquires STREAM_LOCK to deactivate pads.
		std::shared_ptr<Build> build;
		GST_OBJECT_LOCK(self);
		p->flushing = true;
		p->prerollFrames = 0;
		build = std::move(p->build);
		GST_OBJECT_UNLOCK(self);
		fermata_whisper_dispose_build(std::move(build));
	}
	GstStateChangeReturn ret = GST_ELEMENT_CLASS(fermata_whisper_parent_class)->change_state(element, transition);
	if (transition == GST_STATE_CHANGE_PAUSED_TO_READY) {
		std::shared_ptr<Build> build;
		GST_OBJECT_LOCK(self);
		build = std::move(p->build);
		p->flushing = false;
		gst_segment_init(&p->segment, GST_FORMAT_UNDEFINED);
		p->rebuild = true;
		GST_OBJECT_UNLOCK(self);
		fermata_whisper_dispose_build(std::move(build));
		// In this order: nothing of this media gets queued after the clear.
		fermata_whisper_install(p);
		p->callbackTarget->translation.clear();
		if (p->conv) gst_audio_converter_free(p->conv);
		p->conv = nullptr;
		p->pcm.clear();
	}
	return ret;
}

static void fermata_whisper_set_property(GObject *object, guint propId, const GValue *value, GParamSpec *pspec) {
	auto *self = FERMATA_WHISPER(object);
	Priv *p = self->priv;
	// Only an actual change marks the config dirty: callers re-set the whole
	// property set on every open, and rebuilding reloads the model (and
	// reallocates on the GPU), which is far too expensive to do for a no-op.
	auto assign = [](auto &field, const auto &next, bool &dirty) {
		if (field == next) return;
		field = next;
		dirty = true;
	};
	std::shared_ptr<Build> cancelled;
	GST_OBJECT_LOCK(self);
	switch (propId) {
	case PROP_ENABLED: {
		const bool on = g_value_get_boolean(value);
		if (p->enabled.exchange(on, std::memory_order_relaxed) == on) break;
		p->rebuild = true;
		// Wakes a chain() waiting for the first load.
		if (!on) cancelled = std::move(p->build);
		break;
	}
	case PROP_MODEL_PATH: {
		const char *s = g_value_get_string(value);
		assign(p->modelPath, std::string(s ? s : ""), p->rebuild);
		break;
	}
	case PROP_VAD_MODEL_PATH: {
		const char *s = g_value_get_string(value);
		assign(p->vadModelPath, std::string(s ? s : ""), p->rebuild);
		break;
	}
	case PROP_LANGUAGE: {
		const char *s = g_value_get_string(value);
		assign(p->language, std::string(s ? s : "auto"), p->relang);
		break;
	}
	case PROP_USE_GPU:
		assign(p->useGpu, g_value_get_boolean(value), p->rebuild);
		break;
	case PROP_CHUNK_DURATION_MS:
		assign(p->chunkDurationMs, g_value_get_uint(value), p->rebuild);
		break;
	case PROP_LOOKAHEAD_MS:
		assign(p->lookaheadMs, g_value_get_uint(value), p->rebuild);
		break;
	default:
		GST_OBJECT_UNLOCK(self);
		G_OBJECT_WARN_INVALID_PROPERTY_ID(object, propId, pspec);
		return;
	}
	GST_OBJECT_UNLOCK(self);
	fermata_whisper_dispose_build(std::move(cancelled));
}

static void fermata_whisper_get_property(GObject *object, guint propId, GValue *value, GParamSpec *pspec) {
	auto *self = FERMATA_WHISPER(object);
	Priv *p = self->priv;
	GST_OBJECT_LOCK(self);
	switch (propId) {
	case PROP_MODEL_PATH:
		g_value_set_string(value, p->modelPath.c_str());
		break;
	case PROP_VAD_MODEL_PATH:
		g_value_set_string(value, p->vadModelPath.c_str());
		break;
	case PROP_LANGUAGE:
		g_value_set_string(value, p->language.c_str());
		break;
	case PROP_USE_GPU:
		g_value_set_boolean(value, p->useGpu);
		break;
	case PROP_CHUNK_DURATION_MS:
		g_value_set_uint(value, p->chunkDurationMs);
		break;
	case PROP_LOOKAHEAD_MS:
		g_value_set_uint(value, p->lookaheadMs);
		break;
	case PROP_ENABLED:
		g_value_set_boolean(value, p->enabled.load(std::memory_order_relaxed));
		break;
	default:
		GST_OBJECT_UNLOCK(self);
		G_OBJECT_WARN_INVALID_PROPERTY_ID(object, propId, pspec);
		return;
	}
	GST_OBJECT_UNLOCK(self);
}

static void fermata_whisper_finalize(GObject *object) {
	auto *self = FERMATA_WHISPER(object);
	fermata_whisper_reap(std::move(self->priv->transcriber));
	fermata_whisper_dispose_build(std::move(self->priv->build));
	fermata_whisper_reap(std::move(self->priv->callbackTarget));
	delete self->priv;
	self->priv = nullptr;

	G_OBJECT_CLASS(fermata_whisper_parent_class)->finalize(object);
}

static void fermata_whisper_init(FermataWhisper *self) {
	self->priv = new Priv();
	self->priv->callbackTarget = std::make_shared<CallbackTarget>(G_OBJECT(self));

	self->sinkpad = gst_pad_new_from_static_template(&kSinkTemplate, "sink");
	gst_pad_set_chain_function(self->sinkpad, fermata_whisper_chain);
	gst_pad_set_event_function(self->sinkpad, fermata_whisper_sink_event);
	gst_pad_set_query_function(self->sinkpad, fermata_whisper_sink_query);
	gst_element_add_pad(GST_ELEMENT(self), self->sinkpad);

	self->srcpad = gst_pad_new_from_static_template(&kSrcTemplate, "src");
	gst_pad_set_query_function(self->srcpad, fermata_whisper_src_query);
	gst_element_add_pad(GST_ELEMENT(self), self->srcpad);
}

static void fermata_whisper_class_init(FermataWhisperClass *klass) {
	GST_DEBUG_CATEGORY_INIT(fermata_whisper_debug, "fermatawhisper", 0, "Fermata whisper transcriber");
	auto *gobjectClass = G_OBJECT_CLASS(klass);
	auto *elementClass = GST_ELEMENT_CLASS(klass);

	gobjectClass->set_property = fermata_whisper_set_property;
	gobjectClass->get_property = fermata_whisper_get_property;
	gobjectClass->finalize = fermata_whisper_finalize;
	elementClass->change_state = fermata_whisper_change_state;

	g_object_class_install_property(gobjectClass, PROP_MODEL_PATH,
																	g_param_spec_string("model-path", "Model path",
																											"Whisper file or Parakeet directory; empty = passthrough", "",
																											G_PARAM_READWRITE));
	g_object_class_install_property(gobjectClass, PROP_VAD_MODEL_PATH,
																	g_param_spec_string("vad-model-path", "VAD model path",
																											"Path to a ggml Silero VAD model; empty = no VAD", "",
																											G_PARAM_READWRITE));
	g_object_class_install_property(
			gobjectClass, PROP_LANGUAGE,
			g_param_spec_string("language", "Language", "ISO-639-1 code or \"auto\"", "auto", G_PARAM_READWRITE));
	g_object_class_install_property(
			gobjectClass, PROP_USE_GPU,
			g_param_spec_boolean("use-gpu", "Use GPU", "Use GPU backend if available", FALSE, G_PARAM_READWRITE));
	g_object_class_install_property(gobjectClass, PROP_CHUNK_DURATION_MS,
																	g_param_spec_uint("chunk-duration-ms", "Chunk duration (ms)",
																										"Audio chunk size fed to the model", 500, 30000, 3000,
																										G_PARAM_READWRITE));
	g_object_class_install_property(gobjectClass, PROP_LOOKAHEAD_MS,
																	g_param_spec_uint("lookahead-ms", "Lookahead (ms)",
																										"Downstream lookahead; bounds how long unfinished "
																										"sentences are held",
																										0, maxLookaheadSec * 1000, 10000, G_PARAM_READWRITE));
	g_object_class_install_property(gobjectClass, PROP_ENABLED,
																	g_param_spec_boolean("enabled", "Enabled",
																											 "Transcribe; off passes audio through without inference", FALSE,
																											 G_PARAM_READWRITE));
	gst_element_class_add_static_pad_template(elementClass, &kSinkTemplate);
	gst_element_class_add_static_pad_template(elementClass, &kSrcTemplate);
	gst_element_class_set_static_metadata(elementClass, "Fermata Whisper", "Filter/Analyzer/Audio",
																				"Inline whisper.cpp transcription, audio passthrough", "Fermata");
}

CallbackTarget::CallbackTarget(GObject *target)
		: object(target),
			translation(
					[this](const Sentence &s, const std::string &translated, const std::string &tgt) {
						GObject *o = G_OBJECT(g_weak_ref_get(&object.ref));
						if (!o) return;
						fermata_whisper_emit_cues(FERMATA_WHISPER(o), s, translated, tgt);
						g_object_unref(o);
					},
					[this](const std::string &src) {
						GObject *o = G_OBJECT(g_weak_ref_get(&object.ref));
						if (!o) return;
						GST_INFO_OBJECT(o, "no translation model for %s", src.c_str());
						gst_element_post_message(
								GST_ELEMENT(o),
								gst_message_new_element(GST_OBJECT(o), gst_structure_new(FERMATA_TRANSLATION_MISSING, "src",
																																				 G_TYPE_STRING, src.c_str(), nullptr)));
						g_object_unref(o);
					}) {}

void fermata_whisper_set_translation(FermataWhisper *self, const char *impl, const char *path, const char *lang) {
	self->priv->callbackTarget->translation.configure(impl ? impl : "", path ? path : "", lang ? lang : "");
}

void fermata_whisper_set_preroll(FermataWhisper *self, guint delayMs) {
	// Leave room for the first sink buffer and any audio already in the idle queue.
	self->priv->prerollFrames = std::min(10000u, delayMs * 4 / 5) * 16;
}

void fermata_whisper_set_blocking(FermataWhisper *self, gboolean blocking) {
	self->priv->blocking.store(blocking, std::memory_order_relaxed);
}

void fermata_whisper_set_cue_func(FermataWhisper *self, FermataWhisperCueFunc func, gpointer data) {
	std::lock_guard<std::mutex> lock(self->priv->cueMutex);
	self->priv->cue = func;
	self->priv->cueData = data;
}
