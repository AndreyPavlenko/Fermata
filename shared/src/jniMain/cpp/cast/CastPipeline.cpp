#include "CastPipeline.h"

#include "HlsMaster.h"
#include "VttMerge.h"
#include "ai/stt/WhisperElement.h"
#include "ai/stt/whisper/WhisperLang.h"
#include "ai/stt/whisper/WhisperTranscriber.h"
#include "ai/translate/Translator.h"
#include "base/Runtime.h"
#include "base/Utils.h"
#include "subtitles/BurnIn.h"
#include "subtitles/SubtitleCues.h"
#include "subtitles/SubtitleOverlay.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cassert>
#include <charconv>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <map>
#include <mutex>
#include <optional>
#include <set>
#include <thread>
#include <utility>

#ifdef _WIN32
#include <io.h>
#else
#include <fcntl.h>
#include <unistd.h>
#endif
#include <gst/app/gstappsrc.h>
#include <gst/gst.h>

// fermata_player_debug is defined in Runtime.cpp.
#define GST_CAT_DEFAULT fermata_player_debug

// Shared with the player core, see GsPlayer.cpp.
void fermata_set_http_headers(GstElement *src, const std::vector<std::string> &headers);
extern "C" GstPadProbeReturn fermata_join_cue_lines(GstPad *, GstPadProbeInfo *info, gpointer);
std::optional<std::vector<fermata::subs::Cue>> fermata_load_subtitles(const std::string &uri,
																																			const std::vector<std::string> &headers,
																																			const std::atomic<bool> &cancel);
fermata::policy::PlayerError fermata_classify_error(const GError *err, const std::string &uri);

namespace fermata::cast {
namespace {

using fermata::policy::ErrorDomain;
using fermata::policy::PlayerError;
using fermata::subs::Cue;

constexpr const char *CAST_SEEK = "fermata-cast-seek";
constexpr guint CAST_AUDIO_BITRATE = 192000;
constexpr guint PLAYLIST_LENGTH = 15;						 // paced window, target durations
constexpr int64_t CUE_LAG_MS = 4000;						 // growing tracks lag the produced media
constexpr int64_t CUE_WAIT_NS = 15 * GST_SECOND; // of the rendition for cues still being loaded or translated
constexpr guint PROBE_TIMEOUT_S = 20;
constexpr guint PACE_INTERVAL_MS = 1000;
constexpr const char *GENERATED = "gen";
constexpr std::string_view EMBEDDED = "emb:";
constexpr std::string_view EXTERNAL = "ext:";
constexpr std::string_view TRANSLATED = "tr:";

void dropSource(GSource *&s) {
	if (!s) return;
	g_source_destroy(s);
	g_source_unref(s);
	s = nullptr;
}

// Closes the fd unless released to its owner, e.g. when a dropped task never ran.
class OwnedFd {
public:
	explicit OwnedFd(int value) : fd(value) {}
	OwnedFd(OwnedFd &&other) noexcept : fd(std::exchange(other.fd, -1)) {}
	OwnedFd &operator=(OwnedFd &&) = delete;
	~OwnedFd() {
#ifndef _WIN32
		if (fd >= 0) close(fd);
#endif
	}
	int release() { return std::exchange(fd, -1); }

private:
	int fd;
};

GSource *addTimeout(GMainContext *context, guint ms, GSourceFunc fn, gpointer data) {
	GSource *s = g_timeout_source_new(ms);
	g_source_set_callback(s, fn, data, nullptr);
	g_source_attach(s, context);
	return s;
}

// N of "emb:N", -1 if none.
int embeddedIndex(const std::string &id) {
	int n = -1;
	if (!id.starts_with(EMBEDDED)) return -1;
	const char *end = id.data() + id.size();
	const auto r = std::from_chars(id.data() + EMBEDDED.size(), end, n);
	return r.ec == std::errc() && r.ptr == end && n >= 0 ? n : -1;
}

// targetDuration must cover the longest GOP: segments are cut at keyframes. It is the same for every rendition of a
// session, as RFC 8216 6.2.4 requires: their LIVE windows then cover the paced PLAYLIST_LENGTH target durations alike.
// Every kept file but the last evicted one, so a stale playlist never 404s, is listed: a segment ends at the last
// keyframe within the target, past its half, so twice PLAYLIST_LENGTH may be needed.
// Not synced to the clock: the pacing holds the producer ahead of the receiver. Nor does the state wait for a segment
// of every sink: the first one filled would block in PAUSED and starve the others.
GstElement *makeHlsSink(const char *factory, const char *name, const std::string &dir, guint targetDuration,
												guint maxFiles) {
	g_mkdir_with_parents(dir.c_str(), 0700);
	maxFiles = std::max(maxFiles, PLAYLIST_LENGTH + 1);
	GstElement *sink = gst_element_factory_make(factory, name);
	if (!sink) return nullptr;
	const bool vtt = g_str_equal(factory, "hlswebvttsink");
	g_object_set(sink, "location", (dir + (vtt ? "/segment%05d.vtt" : "/segment%05d.m4s")).c_str(), "playlist-location",
							 (dir + "/playlist.m3u8").c_str(), "target-duration", targetDuration, "playlist-length", maxFiles - 1,
							 "max-files", maxFiles, "sync", FALSE, nullptr);
	if (!vtt) g_object_set(sink, "init-location", (dir + "/init%05d.mp4").c_str(), nullptr);
	// The cmafmux default (7.5 s) delays every segment.
	if (g_object_class_find_property(G_OBJECT_GET_CLASS(sink), "latency"))
		gst_util_set_object_arg(G_OBJECT(sink), "latency", std::to_string(targetDuration * GST_SECOND).c_str());
	// Cue times are session (running) time: a fixed X-TIMESTAMP-MAP at 0.
	if (vtt) g_object_set(sink, "mpegts-time-offset", G_MAXUINT64, nullptr);
	GstIterator *it = gst_bin_iterate_all_by_element_factory_name(GST_BIN(sink), "appsink");
	gst_iterator_foreach(
			it, [](const GValue *v, gpointer) { g_object_set(g_value_get_object(v), "async", FALSE, nullptr); }, nullptr);
	gst_iterator_free(it);
	return sink;
}

// RFC 6381 codec string from parsed caps; levels are approximate if absent.
std::string codecString(const GstStructure *s) {
	const char *profile = gst_structure_get_string(s, "profile");
	const char *level = gst_structure_get_string(s, "level");
	// shortcut: avc1 level 1b is 0x0B only with constraint_set3 (baseline); 11 approximates it.
	const int lvl = !level ? 0
									: g_str_equal(level, "1b")
											? 11
											: static_cast<int>(std::max(0L, std::lround(g_ascii_strtod(level, nullptr) * 10)));
	char buf[32];
	if (gst_structure_has_name(s, "video/x-h265")) {
		const bool main10 = profile && g_str_equal(profile, "main-10");
		g_snprintf(buf, sizeof buf, "hvc1.%d.%d.L%d.90", main10 ? 2 : 1, main10 ? 4 : 6, lvl ? lvl * 3 : 150);
		return buf;
	}
	if (const GValue *v = gst_structure_get_value(s, "codec_data"); v && GST_VALUE_HOLDS_BUFFER(v)) {
		GstMapInfo map{};
		if (GstBuffer *b = gst_value_get_buffer(v); b && gst_buffer_map(b, &map, GST_MAP_READ)) {
			const bool ok = map.size >= 4 && map.data[0] == 1;
			if (ok) g_snprintf(buf, sizeof buf, "avc1.%02X%02X%02X", map.data[1], map.data[2], map.data[3]);
			gst_buffer_unmap(b, &map);
			if (ok) return buf;
		}
	}
	const char *p = !profile																			 ? "6400"
									: g_str_equal(profile, "constrained-baseline") ? "42C0"
									: g_str_has_suffix(profile, "baseline")				 ? "42E0"
									: g_str_equal(profile, "main")								 ? "4D40"
																																 : "6400";
	g_snprintf(buf, sizeof buf, "avc1.%s%02X", p, lvl ? lvl : 40);
	return buf;
}

#ifndef NDEBUG
// Run after gst_init: caps parsing needs the GStreamer type system.
bool codecSelfCheck() {
	const auto codec = [](const char *caps) {
		GstStructure *s = gst_structure_from_string(caps, nullptr);
		std::string c = codecString(s);
		gst_structure_free(s);
		return c;
	};
	assert(codec("video/x-h264, profile=(string)high, level=(string)4") == "avc1.640028");
	assert(codec("video/x-h264, profile=(string)baseline, level=(string)1b") == "avc1.42E00B");
	assert(codec("video/x-h264, profile=(string)constrained-baseline, level=(string)4.2") == "avc1.42C02A");
	assert(codec("video/x-h264, codec_data=(buffer)0164002a") == "avc1.64002A");
	assert(codec("video/x-h265, profile=(string)main-10, level=(string)5.1") == "hvc1.2.4.L153.90");
	return true;
}
#endif

} // namespace

// The actor: every command, bus message and timer runs on the loop thread; fields are actor-only unless noted.
// Streaming threads touch atomics, the leaf locks padsMutex and cuesMutex, or post().
struct CastPipeline::Impl : std::enable_shared_from_this<CastPipeline::Impl> {
	explicit Impl(std::shared_ptr<CastCallback> cb) : callback(std::move(cb)) {
		fermata::runtime::init();
#ifndef NDEBUG
		[[maybe_unused]] static const bool codecChecked = codecSelfCheck();
#endif
		context = g_main_context_new();
		loop = g_main_loop_new(context, FALSE);
		translator = std::make_unique<TranslationQueue>(
				[this](const Sentence &s, const std::string &translation, const std::string &tgt) {
					// Same-language cues bypass the queue, so empty is a missing model or a failure unless the source is
					// unknown.
					if (translation.empty() && !s.lang.empty()) return;
					std::string key;
					{
						std::lock_guard lock(cuesMutex);
						// Else translated before the target changed: as good as empty.
						if (s.lang.empty() || tgt == translateTargetLang) key = translatedKey();
					}
					storeCue(key, s.start, s.end, translation.empty() ? s.text : translation);
				},
				[this](const std::string &src) { post([src](Impl &i) { i.event(CastEvent::TranslationMissing, src); }); });
	}

	~Impl() {
		if (!released) teardown();
		if (loop) g_main_loop_unref(loop);
		if (context) g_main_context_unref(context);
	}

	Impl(const Impl &) = delete;
	Impl &operator=(const Impl &) = delete;

	// Registered like a player: released and joined at shutdown, watched by the stall monitor.
	void start() {
		const std::weak_ptr<Impl> self = weak_from_this();
		registryId = fermata::runtime::registerPlayer(
				{[self] {
					 if (const auto s = self.lock()) s->releaseAsync();
				 },
				 [self](std::chrono::milliseconds timeout) {
					 const auto s = self.lock();
					 return !s || s->awaitReleased(timeout);
				 },
				 // The monitor reads only the counter: it never owns the Impl, so never runs ~Impl.
				 [busy = busySinceNs] { return busy->load(std::memory_order_relaxed); },
				 [](bool stalled) { GST_WARNING("cast pipeline actor %s", stalled ? "stalled" : "recovered"); }});
		try {
			std::thread([s = shared_from_this()] { s->run(); }).detach();
		} catch (...) {
			fermata::runtime::unregisterPlayer(registryId);
			throw;
		}
	}

	void run() {
		fermata::runtime::resetThreadScheduling();
		g_main_context_push_thread_default(context);
		callback->onActorStart();
		g_main_loop_run(loop);
		callback->onActorStop();
		g_main_context_pop_thread_default(context);
		{
			std::lock_guard lock(finishedMutex);
			finished = true;
		}
		finishedCv.notify_all();
	}

	void releaseAsync() {
		if (!releaseRequested.exchange(true)) post([](Impl &i) { i.teardown(); });
	}

	bool awaitReleased(std::chrono::milliseconds timeout) {
		std::unique_lock lock(finishedMutex);
		return finishedCv.wait_for(lock, timeout, [this] { return finished; });
	}

	// Queues fn(*this) on the actor, never inline; dropped once released.
	template <typename F> void post(F &&fn) {
		struct Task {
			Impl *impl;
			std::decay_t<F> fn;
		};
		GSource *source = g_idle_source_new();
		g_source_set_priority(source, G_PRIORITY_DEFAULT);
		g_source_set_callback(
				source,
				[](gpointer data) -> gboolean {
					auto *task = static_cast<Task *>(data);
					task->impl->dispatch([task] { task->fn(*task->impl); });
					return G_SOURCE_REMOVE;
				},
				new Task{this, std::forward<F>(fn)}, [](gpointer data) { delete static_cast<Task *>(data); });
		g_source_attach(source, context);
		g_source_unref(source);
	}

	template <typename F> void dispatch(F &&fn) {
		if (released) return;
		if (!busyDepth++) busySinceNs->store(fermata::runtime::steadyNs(), std::memory_order_relaxed);
		fn();
		if (!--busyDepth) busySinceNs->store(0, std::memory_order_relaxed);
	}

	// Timer callback on the actor; false removes it.
	template <typename F> static gboolean onTimer(Impl *impl, F &&fn) {
		if (impl->released || g_source_is_destroyed(g_main_current_source())) return G_SOURCE_REMOVE;
		bool again = false;
		impl->dispatch([&] { again = fn(); });
		return again ? G_SOURCE_CONTINUE : G_SOURCE_REMOVE;
	}

	// -- state ---------------------------------------------------------------

	std::shared_ptr<CastCallback> callback;
	GMainContext *context = nullptr;
	GMainLoop *loop = nullptr;
	uint64_t registryId = 0;
	std::atomic<bool> releaseRequested{false};
	std::mutex finishedMutex; // awaitReleased only
	std::condition_variable finishedCv;
	bool finished = false;
	const std::shared_ptr<std::atomic<int64_t>> busySinceNs = std::make_shared<std::atomic<int64_t>>(0);
	int busyDepth = 0;
	bool released = false;

	// The media. headers are read by streaming threads: written in NULL only.
	int64_t gen = 0;			// of the last open or produce: errors go to it
	int64_t mediaGen = 0; // of the last open
	std::string uri;
	std::vector<std::string> headers;
	int sourceFd = -1; // duplicate of the fd:// media, closed once no pipeline reads it
	int64_t sourceToken = 0;
	PlayerSelection selection; // fixed for the life of the pipeline
	std::atomic<bool> adaptive{false};
	std::atomic<bool> hls{false};
	std::atomic<bool> matroska{false};
	Formats formats;
	std::string cuesKey;

	// The session. Streaming threads read out, burn and bitmapSid: written while the pipeline is in NULL.
	GstElement *pipeline = nullptr;
	GstElement *decode = nullptr;	 // uridecodebin3, owned by pipeline
	GstElement *subsSrc = nullptr; // rendition appsrc, owned by pipeline
	GSource *busWatch = nullptr;
	GSource *probeTimer = nullptr;
	GSource *gateTimer = nullptr;
	GSource *paceTimer = nullptr;
	bool probing = false;
	bool producing = false;
	Output out;
	bool burn = false;			// decoded video with burnt-in subtitles
	bool burnText = false;	// the text slots burnt in ([S1] fallback)
	std::string bitmapSid;	// the bitmap stream burnt in
	bool rendition = false; // WebVTT rendition of the text slots
	int64_t renditionLagMs = 0;
	guint targetDuration = 0; // s, of every rendition
	int64_t startMs = 0;			// media time of the session's start: a keyframe up to out.startMs if passed through
	std::set<std::string> selectedIds; // video and audio of STREAMS_SELECTED
	std::set<std::string> exposedIds;
	bool selected = false;
	Probe probe;
	HlsMaster master;
	std::string masterText;										 // as written
	std::map<std::string, int64_t> producedNs; // end of the segments per sink: video, audio, subs
	bool ready = false;
	int mediaEnded = 0;
	int64_t fragment = 0;			 // next rendition fragment
	int64_t cuesPendingNs = 0; // since when it waits for its cues
	bool cuesTimedOut = false; // it waits no more
	fermata::policy::CastPacingPolicy pacing;
	std::mutex windowMutex;
	std::condition_variable windowCv;
	GstClockTime windowEnd = 0; // session time the media sinks wait at, under windowMutex
	std::array<GstClockTime, 2> sinkTimes{GST_CLOCK_TIME_NONE, GST_CLOCK_TIME_NONE}; // got by video, audio; likewise
	bool pacedPause = false;
	int64_t receiverMs = 0, receiverAtNs = 0; // session time
	bool receiverPaused = false;

	// While casting, a session resuming mid-stream gates the cast bins until the
	// resume seek flushes them: cmafmux cannot restart after a flush.
	// Resume target in ns, 0 = no gate.
	std::atomic<gint64> castGateNs{0};
	std::atomic<gint64> castSeekNs{0}; // where the resume seek goes: there, then to the keyframe before
	// Seeking before every selected stream flows can deadlock the half-configured pipeline.
	std::atomic<int> castGatePassed{0};
	std::atomic<bool> castGateFlowed{false}; // a gated pad got a buffer
	std::atomic<bool> castGatePosted{false}; // resume seek requested
	std::atomic<bool> castGateOpen{false};	 // a gated pad got the last seek's segment
	std::atomic<int> castSeeks{0};					 // resume seeks sent
	std::atomic<bool> castLocating{false};	 // the last one only looks for the keyframe before the target
	std::atomic<bool> castFound{false};			 // the keyframe
	std::atomic<int> castSelected{0};				 // gated streams in STREAMS_SELECTED

	// Streaming side, under padsMutex: pads held while probing, the bins built on demand, the Whisper config.
	std::mutex padsMutex;
	bool blocking = false;
	std::vector<std::pair<GstPad *, gulong>> held;
	GstElement *videoBin = nullptr; // owned by pipeline
	GstElement *audioBin = nullptr;
	FermataWhisper *whisper = nullptr; // owned by audioBin
	struct Transcription {
		std::string model, vad, lang;
		bool gpu = false;
		unsigned lookaheadMs = 0;
		std::string translator, modelsDir, translateLang; // of the generated track
	} transcription;

	// Cues: the store and the routing, under cuesMutex (a leaf lock).
	mutable std::mutex cuesMutex;
	std::shared_ptr<fermata::subs::CueStore> store;
	std::array<std::string, 2> slots;
	std::vector<Player::SubtitleTrack> subtitleStreams;
	std::vector<std::string> textIds;
	std::string translateSrc = GENERATED, translateSrcLang, translateTargetLang;
	struct ExternalSub {
		std::string uri;
		std::vector<std::string> headers;
		std::string lang;
		bool loaded = false; // loaded into the store, a broken file as empty
		bool loading = false;
	};
	std::map<std::string, ExternalSub> externalSubs;
	std::map<std::string, std::string> trackFiles;
	std::atomic<bool> cuesDirty{false};
	// Burn-in markup of the slots; outlives the pipeline's streaming.
	fermata::subs::SubtitleOverlay overlay;

	// External subtitle files load on loaderThread, one at a time.
	struct LoadJob {
		uint32_t gen = 0;
		std::string track;
		std::string uri;
		std::vector<std::string> headers;
	};
	std::mutex loaderMutex;
	std::condition_variable loaderCv;
	std::deque<LoadJob> loadJobs;
	std::atomic<uint32_t> loaderGen{0};
	std::atomic<bool> loaderCancel{false};
	bool loaderStop = false;
	std::thread loaderThread;

	// Translates the tapped embedded track. Reset before the members above go: its worker uses them.
	std::unique_ptr<TranslationQueue> translator;

	// -- lifecycle -----------------------------------------------------------

	void event(CastEvent type, const std::string &text) const { callback->onEvent(gen, type, text); }

	void fail(const PlayerError &e) {
		GST_ERROR("cast pipeline: %s", e.message.c_str());
		stopPipeline();
		callback->onError(gen, e);
	}

	void closeSource() {
#ifndef _WIN32
		if (sourceFd >= 0) close(std::exchange(sourceFd, -1));
#endif
		if (const int64_t token = std::exchange(sourceToken, 0)) callback->onSourceClosed(token);
	}

	void stopLoader() {
		{
			std::lock_guard lock(loaderMutex);
			loaderStop = true;
			loaderCancel.store(true);
		}
		loaderCv.notify_all();
		if (loaderThread.joinable()) loaderThread.join();
	}

	void teardown() {
		released = true;
		stopPipeline();
		closeSource();
		translator.reset();
		stopLoader();
		bindCues("");
		fermata::runtime::unregisterPlayer(registryId);
		if (loop) g_main_loop_quit(loop);
	}

	// The session's pipeline to NULL and gone; the media stays open.
	void stopPipeline() {
		dropSource(probeTimer);
		dropSource(gateTimer);
		dropSource(paceTimer);
		castGateNs.store(0);
		setWindowEnd(GST_CLOCK_TIME_NONE); // no stream waits in the way of NULL
		if (pipeline) {
			gst_element_set_state(pipeline, GST_STATE_NULL);
			dropSource(busWatch);
			g_signal_handlers_disconnect_by_data(pipeline, this);
			{
				std::lock_guard lock(padsMutex);
				for (auto &[pad, id] : held) gst_object_unref(pad);
				held.clear();
				blocking = false;
				videoBin = audioBin = nullptr;
				if (whisper) fermata_whisper_set_cue_func(whisper, nullptr, nullptr);
				whisper = nullptr;
			}
			gst_object_unref(std::exchange(pipeline, nullptr));
		}
		sinkTimes.fill(GST_CLOCK_TIME_NONE);
		decode = subsSrc = nullptr;
		probing = producing = selected = ready = pacedPause = false;
		castSelected.store(0);
		adaptive.store(false);
		selectedIds.clear();
		exposedIds.clear();
		producedNs.clear();
		masterText.clear();
		master = {};
		mediaEnded = 0;
		fragment = cuesPendingNs = 0;
		cuesTimedOut = false;
		pacing.reset();
		receiverMs = receiverAtNs = 0;
		receiverPaused = false;
		translator->clear();
	}

	// Forgets the media's subtitles: tracks, slots, loads. Pipeline gone.
	void clearMedia() {
		const bool staticTranslation = translateSrc != GENERATED;
		if (staticTranslation) translator->configure("", "", "");
		std::lock_guard cues(cuesMutex);
		{
			std::lock_guard loader(loaderMutex);
			loaderGen++;
			loaderCancel.store(true);
			loadJobs.clear();
		}
		slots = {};
		if (staticTranslation) {
			translateSrc = GENERATED;
			translateSrcLang.clear();
			translateTargetLang.clear();
		}
		externalSubs.clear();
		trackFiles.clear();
		subtitleStreams.clear();
		textIds.clear();
	}

	void bindCues(std::string key) {
		auto &registry = fermata::subs::CueRegistry::instance();
		auto next = key.empty() ? nullptr : registry.acquire(key);
		{
			std::lock_guard lock(cuesMutex);
			store = std::move(next);
		}
		overlay.setTracks(store, "", "");
		if (!cuesKey.empty()) registry.release(cuesKey);
		cuesKey = std::move(key);
	}

	// -- cues ----------------------------------------------------------------

	std::string translatedKey() const {
		return translateTargetLang.empty() ? std::string()
																			 : std::string(TRANSLATED) + translateSrc + ':' + translateTargetLang;
	}

	// Any thread, after a store write.
	void cuesChanged() {
		if (!cuesDirty.exchange(true))
			post([](Impl &i) {
				i.cuesDirty.store(false);
				std::shared_ptr<fermata::subs::CueStore> s;
				{
					std::lock_guard lock(i.cuesMutex);
					s = i.store;
				}
				if (s) i.callback->onCues(s->version());
			});
	}

	// Any thread.
	void storeCue(const std::string &track, uint64_t startMs, uint64_t endMs, std::string text) {
		std::shared_ptr<fermata::subs::CueStore> s;
		{
			std::lock_guard lock(cuesMutex);
			s = store;
		}
		if (!s || track.empty() || endMs <= startMs) return;
		s->append(track, {startMs, endMs, std::move(text)});
		cuesChanged();
	}

	// Caller holds cuesMutex.
	void queueLoad(std::string track, std::string fileUri, std::vector<std::string> reqHeaders) {
		{
			std::lock_guard lock(loaderMutex);
			loadJobs.push_back({loaderGen.load(), std::move(track), std::move(fileUri), std::move(reqHeaders)});
			if (!loaderThread.joinable()) loaderThread = std::thread([this] { loadSubtitles(); });
		}
		loaderCv.notify_one();
	}

	// loaderThread. Results of jobs that went stale meanwhile are dropped.
	void loadSubtitles() {
		for (;;) {
			LoadJob job;
			{
				std::unique_lock lock(loaderMutex);
				loaderCv.wait(lock, [this] { return loaderStop || !loadJobs.empty(); });
				if (loaderStop) return;
				job = std::move(loadJobs.front());
				loadJobs.pop_front();
				loaderCancel.store(false);
			}
			if (job.gen != loaderGen.load()) continue;
			auto cues = fermata_load_subtitles(job.uri, job.headers, loaderCancel);
			{
				std::lock_guard lock(cuesMutex);
				if (job.gen != loaderGen.load()) continue;
				if (const auto it = externalSubs.find(job.track); it != externalSubs.end()) {
					if (it->second.uri != job.uri) continue;
					it->second.loaded = true;
					it->second.loading = false;
				} else if (const auto f = trackFiles.find(job.track); !cues || f == trackFiles.end() || f->second != job.uri) {
					continue;
				}
				if (store) store->replaceTrack(job.track, cues ? std::move(*cues) : std::vector<Cue>());
			}
			cuesChanged();
			post([track = job.track](Impl &i) { i.event(CastEvent::TrackLoaded, track); });
		}
	}

	// Stores the slots and loads their external tracks. Embedded bitmap tracks are never paired.
	void selectSubtitles(std::string primary, std::string secondary) {
		std::array<std::string, 2> next{std::move(primary), std::move(secondary)};
		std::vector<std::string> loaded;
		{
			std::lock_guard lock(cuesMutex);
			const auto bitmap = [this](const std::string &id) {
				const int e = embeddedIndex(id);
				return e >= 0 && e < static_cast<int>(subtitleStreams.size()) && !subtitleStreams[e].text;
			};
			if (next[0].empty() || next[1] == next[0] || bitmap(next[0]) || bitmap(next[1])) next[1].clear();
			slots = next;
			for (const std::string &t : slots)
				if (auto it = externalSubs.find(t); it != externalSubs.end()) {
					if (it->second.loaded) loaded.push_back(t);
					else if (!it->second.loading) {
						it->second.loading = true;
						queueLoad(t, it->second.uri, it->second.headers);
					}
				}
		}
		for (const std::string &t : loaded) event(CastEvent::TrackLoaded, t);
	}

	// Any text stream's buffer: embedded text tracks are stored whether shown or not.
	void onTextBuffer(GstPad *pad, GstBuffer *buffer) {
		gchar *sid = gst_pad_get_stream_id(pad);
		if (!sid) return;
		std::string track, key, srcLang;
		bool same = false;
		{
			std::lock_guard lock(cuesMutex);
			const auto it = std::find(textIds.begin(), textIds.end(), sid);
			const auto i = it - textIds.begin();
			if (it != textIds.end() && i < static_cast<std::ptrdiff_t>(subtitleStreams.size()) && subtitleStreams[i].text) {
				track = subtitleStreams[i].id;
				if (translateSrc == track) key = translatedKey();
				srcLang = translateSrcLang;
				same = srcLang == translateTargetLang;
			}
		}
		g_free(sid);
		if (track.empty()) return;
		std::optional<subcues::Cue> cue = padCue(pad, buffer);
		if (!cue) return;
		std::string text = subcues::plain(cue->text);
		if (text.find_first_not_of(" \t\n") == std::string::npos) return;
		const uint64_t startMs = cue->start / GST_MSECOND, endMs = cue->end / GST_MSECOND;
		if (!key.empty()) {
			if (same) storeCue(key, startMs, endMs, text);
			else translator->push({text, startMs, endMs, std::move(srcLang)});
		}
		storeCue(track, startMs, endMs, std::move(text));
	}

	static void onWhisperCue(gpointer data, guint64 startMs, guint64 endMs, const char *original, const char *translation,
													 const char *targetLang) {
		auto *impl = static_cast<Impl *>(data);
		bool shown = false;
		std::string key;
		{
			std::lock_guard lock(impl->cuesMutex);
			shown = impl->slots[0] == GENERATED || impl->slots[1] == GENERATED;
			if (impl->translateSrc == GENERATED) key = impl->translatedKey();
			if (impl->translateTargetLang != targetLang) translation = ""; // the target changed meanwhile
		}
		// Without a translation (same language, no model yet) the original stands in, unless shown already.
		const char *tr = key.empty() ? nullptr : *translation || shown ? translation : original;
		if (*original) impl->storeCue(GENERATED, startMs, endMs, original);
		if (tr && *tr) impl->storeCue(key, startMs, endMs, tr);
	}

	// -- pipeline ------------------------------------------------------------

	// Video the receiver plays as is: passed through undecoded unless subtitles are burnt in.
	std::string passthroughCaps() const {
		const int h = formats.uhd ? 2160 : formats.maxHeight;
		const std::string size =
				", width=(int)[1," + std::to_string(h * 16 / 9) + "], height=(int)[1," + std::to_string(h) + "]";
		std::string caps = "video/x-h264, profile=(string){ constrained-baseline, baseline, main, high }" + size;
		if (formats.hevc) caps += "; video/x-h265, profile=(string){ main, main-10 }" + size;
		return caps;
	}

	// uridecodebin3 of the media in a new pipeline, not started; false (reported) if unavailable.
	bool buildPipeline(bool passthrough) {
		pipeline = gst_pipeline_new("fermata-cast");
		decode = gst_element_factory_make("uridecodebin3", nullptr);
		if (!pipeline || !decode) {
			if (decode) gst_object_unref(decode);
			if (pipeline) gst_object_unref(std::exchange(pipeline, nullptr));
			decode = nullptr;
			fail({ErrorDomain::Pipeline, 0, false, "Cast pipeline unavailable (uridecodebin3)"});
			return false;
		}
		gst_object_ref_sink(pipeline);
		fermata::runtime::shareGlDisplay(pipeline);
		GstCaps *caps = nullptr;
		g_object_get(decode, "caps", &caps, nullptr);
		caps = caps ? gst_caps_make_writable(caps) : gst_caps_new_empty();
		if (passthrough) gst_caps_append(caps, gst_caps_from_string(passthroughCaps().c_str()));
		g_object_set(decode, "uri", uri.c_str(), "caps", caps, nullptr);
		gst_caps_unref(caps);
		g_signal_connect(decode, "pad-added", G_CALLBACK(&Impl::onPadAdded), this);
		g_signal_connect(pipeline, "deep-element-added", G_CALLBACK(&Impl::onDeepElementAdded), this);
		gst_bin_add(GST_BIN(pipeline), decode);
		GstBus *bus = gst_element_get_bus(pipeline);
		// Answer the adaptive demuxer before it starts the default audio; decodebin3 drops early selections.
		gst_bus_set_sync_handler(
				bus,
				[](GstBus *, GstMessage *msg, gpointer data) {
					if (GST_MESSAGE_TYPE(msg) != GST_MESSAGE_STREAM_COLLECTION) return GST_BUS_PASS;
					auto *impl = static_cast<Impl *>(data);
					GstElement *src = GST_ELEMENT(GST_MESSAGE_SRC(msg));
					GstQuery *q = gst_query_new_selectable();
					gboolean selectable = FALSE;
					if (gst_element_query(src, q)) gst_query_parse_selectable(q, &selectable);
					gst_query_unref(q);
					if (selectable && !impl->adaptive.exchange(true)) impl->selectStreams(src, msg);
					return GST_BUS_PASS;
				},
				this, nullptr);
		busWatch = gst_bus_create_watch(bus);
		gst_object_unref(bus);
		g_source_set_callback(busWatch, reinterpret_cast<GSourceFunc>(G_CALLBACK(&Impl::onBusMessage)), this, nullptr);
		g_source_attach(busWatch, context);
		return true;
	}

	// fd:// sources keep the file offset of the previous run; rewind so typefind sees the header again.
	void rewind() const {
#ifndef _WIN32
		if (sourceFd >= 0) lseek(sourceFd, 0, SEEK_SET);
#endif
	}

	static void onDeepElementAdded(GstBin *, GstBin *, GstElement *element, gpointer data) {
		auto *impl = static_cast<Impl *>(data);
		GstElementFactory *factory = gst_element_get_factory(element);
		const char *type = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : nullptr;
		if (!type) return;
		if (g_str_equal(type, "souphttpsrc")) {
			fermata_set_http_headers(element, impl->headers);
		} else if (g_str_equal(type, "hlsdemux2") || g_str_equal(type, "dashdemux2")) {
			const auto set = [element](const char *name, auto v) {
				if (g_object_class_find_property(G_OBJECT_GET_CLASS(element), name)) g_object_set(element, name, v, nullptr);
			};
			if (g_str_equal(type, "hlsdemux2")) {
				impl->hls.store(true);
				set("single-video-codec", TRUE);
			}
			// The best representation the receiver takes; ABR may drop later.
			const guint h = impl->formats.uhd ? 2160u : static_cast<guint>(std::max(0, impl->formats.maxHeight));
			set("start-bitrate", G_MAXUINT);
			set("max-video-height", h);
		} else if (g_str_equal(type, "matroskademux")) {
			impl->matroska.store(true);
		} else if (g_str_equal(type, "subparse")) {
			if (GstPad *pad = gst_element_get_static_pad(element, "sink")) {
				gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, fermata_join_cue_lines, nullptr, nullptr);
				gst_object_unref(pad);
			}
		}
	}

	// Streaming thread: held while probing, else routed at once.
	static void onPadAdded(GstElement *, GstPad *pad, gpointer data) {
		auto *impl = static_cast<Impl *>(data);
		std::lock_guard lock(impl->padsMutex);
		if (impl->blocking) {
			const gulong id = gst_pad_add_probe(
					pad, GST_PAD_PROBE_TYPE_BLOCK_DOWNSTREAM,
					[](GstPad *, GstPadProbeInfo *, gpointer) { return GST_PAD_PROBE_OK; }, nullptr, nullptr);
			impl->held.emplace_back(GST_PAD(gst_object_ref(pad)), id);
			if (gchar *sid = gst_pad_get_stream_id(pad)) {
				impl->post([s = std::string(sid), p = impl->pipeline](Impl &i) {
					if (i.pipeline != p) return;
					i.exposedIds.insert(s);
					i.finishProbe(false);
				});
				g_free(sid);
			}
		} else {
			impl->route(pad);
		}
	}

	// Caller holds padsMutex. Video and audio to their gated bins, the burnt-in bitmap to the video bin, any other text
	// stream to the cue tap.
	void route(GstPad *pad) {
		GstStream *stream = gst_pad_get_stream(pad);
		const GstStreamType type = stream ? gst_stream_get_stream_type(stream) : GST_STREAM_TYPE_UNKNOWN;
		const char *sid = stream ? gst_stream_get_stream_id(stream) : nullptr;
		GstElement *target = nullptr;
		const char *targetPad = "sink";
		if (type & GST_STREAM_TYPE_VIDEO) {
			if (!videoBin) videoBin = addBin(makeVideoBin());
			target = videoBin;
		} else if (type & GST_STREAM_TYPE_AUDIO) {
			if (!audioBin) audioBin = addBin(makeAudioBin());
			target = audioBin;
		} else if (sid && !bitmapSid.empty() && bitmapSid == sid) {
			if (!videoBin) videoBin = addBin(makeVideoBin());
			target = videoBin;
			targetPad = "subtitle";
		} else if (type & GST_STREAM_TYPE_TEXT) {
			target = addBin(makeTap());
		}
		if (stream) gst_object_unref(stream);
		GstPad *sink = target ? gst_element_get_static_pad(target, targetPad) : nullptr;
		if (!sink || gst_pad_is_linked(sink) || gst_pad_link(pad, sink) != GST_PAD_LINK_OK)
			GST_WARNING("cast: stream %s left unlinked", GST_PAD_NAME(pad));
		if (sink) gst_object_unref(sink);
		if (!target && (type & (GST_STREAM_TYPE_VIDEO | GST_STREAM_TYPE_AUDIO)))
			post([p = pipeline](Impl &i) {
				if (i.pipeline == p)
					i.fail(
							{ErrorDomain::Pipeline, 0, false, "Cast elements unavailable (hlscmafsink, avenc_aac or H.264 encoder)"});
			});
	}

	GstElement *addBin(GstElement *bin) const {
		if (!bin) return nullptr;
		gst_bin_add(GST_BIN(pipeline), bin);
		gst_element_sync_state_with_parent(bin);
		return bin;
	}

	GstElement *makeTap() {
		GstElement *sink = gst_element_factory_make("fakesink", nullptr);
		if (!sink) return nullptr;
		g_object_set(sink, "sync", FALSE, "async", FALSE, nullptr);
		GstPad *pad = gst_element_get_static_pad(sink, "sink");
		gst_pad_add_probe(
				pad, GST_PAD_PROBE_TYPE_BUFFER,
				[](GstPad *p, GstPadProbeInfo *info, gpointer data) {
					static_cast<Impl *>(data)->onTextBuffer(p, GST_PAD_PROBE_INFO_BUFFER(info));
					return GST_PAD_PROBE_OK;
				},
				this, nullptr);
		gst_object_unref(pad);
		return sink;
	}

	// -- cast gate -----------------------------------------------------------

	struct CastGatePad {
		Impl *impl;
		bool video;
		bool counted = false; // in castGatePassed
		// A late pad missed the flush.
		std::atomic<int> flushed{impl->castSeeks.load()};
		gint64 keyframe = -1; // the last one up to the target, ns
	};

	// Ghost sink pad of a cast bin that drops data while castGateNs is set,
	// requests the resume seek once every gated pad got a buffer and opens on
	// the segment of the last one: the session starts there. Demuxers may resume
	// earlier: video is dropped up to its keyframe there.
	void addCastGate(GstElement *bin, GstPad *target, bool video) {
		GstPad *ghost = gst_ghost_pad_new("sink", target);
		gst_pad_add_probe(
				ghost, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_DATA_DOWNSTREAM | GST_PAD_PROBE_TYPE_EVENT_FLUSH),
				[](GstPad *pad, GstPadProbeInfo *info, gpointer data) {
					auto *gate = static_cast<CastGatePad *>(data);
					Impl *impl = gate->impl;
					if (!impl->castGateNs.load()) return GST_PAD_PROBE_REMOVE;
					// Past the flush of the last seek.
					const int seeks = impl->castSeeks.load();
					const bool sought = seeks && gate->flushed.load() == seeks;
					if (info->type & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
						GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
						switch (GST_EVENT_TYPE(event)) {
						case GST_EVENT_FLUSH_STOP:
							gate->flushed.store(seeks);
							return GST_PAD_PROBE_DROP;
						case GST_EVENT_FLUSH_START:
							return GST_PAD_PROBE_DROP;
						case GST_EVENT_SEGMENT: {
							const GstSegment *segment = nullptr;
							gst_event_parse_segment(event, &segment);
							if (!sought || impl->castLocating.load() || segment->format != GST_FORMAT_TIME ||
									!GST_CLOCK_TIME_IS_VALID(segment->time))
								return GST_PAD_PROBE_OK;
							impl->castGateOpen.store(true);
							impl->post([ms = static_cast<int64_t>(segment->time / GST_MSECOND), p = impl->pipeline](Impl &i) {
								if (i.pipeline == p) i.startMs = ms;
							});
							return gate->video ? GST_PAD_PROBE_OK : GST_PAD_PROBE_REMOVE;
						}
						case GST_EVENT_EOS:
							// A pad ending before any buffer must not hold the gate.
							impl->castGatePass(*gate, false);
							if (sought && gate->video)
								impl->castLocated(gate->keyframe < 0 ? impl->castGateNs.load() : gate->keyframe);
							return GST_PAD_PROBE_OK;
						default:
							return GST_PAD_PROBE_OK;
						}
					}
					impl->castGatePass(*gate, true);
					GstEvent *event = sought && gate->video ? gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0) : nullptr;
					if (!event) return GST_PAD_PROBE_DROP;
					GstBuffer *b = GST_PAD_PROBE_INFO_BUFFER(info);
					const bool key = !GST_BUFFER_FLAG_IS_SET(b, GST_BUFFER_FLAG_DELTA_UNIT);
					const GstSegment *segment = nullptr;
					gst_event_parse_segment(event, &segment);
					guint64 t = 0;
					const bool valid = gst_segment_to_stream_time_full(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(b), &t) > 0;
					const guint64 start = segment->time;
					gst_event_unref(event);
					if (!valid) return GST_PAD_PROBE_DROP;
					if (!impl->castLocating.load())
						return key && t + GST_MSECOND >= start ? GST_PAD_PROBE_REMOVE : GST_PAD_PROBE_DROP;
					const auto pts = static_cast<gint64>(t), wanted = impl->castGateNs.load();
					if (key && (pts <= wanted || gate->keyframe < 0)) gate->keyframe = pts;
					if (pts >= wanted && gate->keyframe >= 0) impl->castLocated(gate->keyframe);
					return GST_PAD_PROBE_DROP;
				},
				new CastGatePad{this, video}, [](gpointer data) { delete static_cast<CastGatePad *>(data); });
		gst_element_add_pad(bin, ghost);
	}

	// Counts a gated pad once, on its first buffer or EOS.
	// Seeking from the streaming thread would deadlock: the actor does.
	void castGatePass(CastGatePad &gate, bool flowed) {
		if (std::exchange(gate.counted, true)) return;
		if (flowed) castGateFlowed.store(true);
		castGatePassed++;
		postCastSeek();
	}

	// The keyframe the media can resume from: the last seek goes there.
	void castLocated(gint64 ns) {
		if (!castLocating.load() || castFound.exchange(true)) return;
		castSeekNs.store(ns);
		castGatePosted.store(false);
		postCastSeek();
	}

	// shortcut: fixed 10 s fallback for a selected pad that never flows; a
	// per-stream readiness signal would be exact.
	void armCastGateTimer() {
		dropSource(gateTimer);
		if (!castGateNs.load()) return;
		gateTimer = addTimeout(
				context, 10'000,
				+[](gpointer data) -> gboolean {
					return onTimer(static_cast<Impl *>(data), [impl = static_cast<Impl *>(data)] {
						// Force the resume seek even if nothing flowed; castGatePosted dedups.
						if (const int n = impl->castSelected.load() - impl->castGatePassed.load(); n > 0) {
							GST_WARNING("cast gate timeout, %d pads silent", n);
							impl->castGatePassed += n;
						}
						impl->castGateFlowed.store(true);
						impl->castLocated(impl->castGateNs.load());
						impl->postCastSeek();
						return false;
					});
				},
				this);
	}

	// Selection can precede pad-added: wait for all selected pads, not just the linked ones. Any thread.
	void postCastSeek() {
		const int n = castSelected.load();
		if (!n || castGatePassed.load() < n || !castGateNs.load() || castGateOpen.load() || !castGateFlowed.load() ||
				castGatePosted.exchange(true))
			return;
		gst_element_post_message(pipeline,
														 gst_message_new_application(GST_OBJECT(pipeline), gst_structure_new_empty(CAST_SEEK)));
	}

	// hlscmafsink rejects seeks, so the resume seek is pushed upstream from the cast bins, bypassing the HLS sinks.
	// Passed through video starts at the keyframe before the target whatever the segment says, and fmp4mux collapses
	// the frames before the segment to 0. Demuxers may not snap to it (hlsdemux2), so a first seek finds it.
	void resumeSeek() {
		bool ok = false;
		GstPad *video, *audio;
		{
			std::lock_guard lock(padsMutex);
			// In this order: a pad still to get the first seek's segment must not take it for the last one's.
			const bool first = !castSeeks++;
			castLocating.store(first && !burn && videoBin);
			video = videoBin ? gst_element_get_static_pad(videoBin, "sink") : nullptr;
			audio = audioBin ? gst_element_get_static_pad(audioBin, "sink") : nullptr;
		}
		// The flush waits for streaming threads that may need padsMutex in onPadAdded.
		GstEvent *event = gst_event_new_seek(1.0, GST_FORMAT_TIME,
																				 static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE),
																				 GST_SEEK_TYPE_SET, castSeekNs.load(), GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE);
		for (GstPad *pad : {video, audio}) {
			if (!pad) continue;
			if (!ok) ok = gst_pad_push_event(pad, gst_event_ref(event));
			gst_object_unref(pad);
		}
		gst_event_unref(event);
		translator->clear();
		if (!ok) {
			GST_WARNING("Cast resume seek failed");
			castGateNs.store(0);
			startMs = 0;
		}
	}

	// -- video ---------------------------------------------------------------

	// The chain depends on the negotiated caps (raw or passthrough), so it is
	// built on the first CAPS event.
	GstElement *makeVideoBin() {
		GstElement *bin = gst_bin_new("fermata-cast-video");
		GstElement *filter = gst_element_factory_make("capsfilter", nullptr);
		GstElement *subs = bitmapSid.empty() ? nullptr : gst_element_factory_make("subtitleoverlay", "subtitles");
		if (!bin || !filter || (!bitmapSid.empty() && !subs)) {
			for (GstElement *e : {bin, filter, subs})
				if (e) gst_object_unref(e);
			GST_ERROR("cast video: capsfilter or subtitleoverlay unavailable");
			return nullptr;
		}
		GstCaps *caps = gst_caps_from_string("video/x-raw; video/x-h264; video/x-h265");
		g_object_set(filter, "caps", caps, nullptr);
		gst_caps_unref(caps);
		gst_bin_add(GST_BIN(bin), filter);
		if (subs) {
			gst_bin_add(GST_BIN(bin), subs);
			GstPad *pad = gst_element_get_static_pad(subs, "subtitle_sink");
			gst_element_add_pad(bin, gst_ghost_pad_new("subtitle", pad));
			gst_object_unref(pad);
		}
		GstPad *pad = gst_element_get_static_pad(filter, "sink");
		addCastGate(bin, pad, true);
		gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM, &Impl::onCastVideoCaps, this, nullptr);
		gst_object_unref(pad);
		return bin;
	}

	static GstPadProbeReturn onCastVideoCaps(GstPad *pad, GstPadProbeInfo *info, gpointer data) {
		GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
		if (GST_EVENT_TYPE(event) != GST_EVENT_CAPS) return GST_PAD_PROBE_OK;
		GstCaps *caps = nullptr;
		gst_event_parse_caps(event, &caps);
		gchar *str = caps ? gst_caps_to_string(caps) : nullptr;
		GST_INFO("cast video caps: %s", str ? str : "(null)");
		g_free(str);
		GstElement *filter = gst_pad_get_parent_element(pad);
		if (!filter) return GST_PAD_PROBE_REMOVE;
		auto *bin = GST_BIN(gst_object_get_parent(GST_OBJECT(filter)));
		if (bin) {
			if (!static_cast<Impl *>(data)->buildCastVideo(bin, filter, caps))
				GST_ELEMENT_ERROR(filter, CORE, NEGOTIATION, ("Cannot stream this video to Chromecast"), (nullptr));
			gst_object_unref(bin);
		}
		gst_object_unref(filter);
		return GST_PAD_PROBE_REMOVE;
	}

	// The parser's output caps carry the actual profile, level and size; they may change mid-stream (DASH bitrate
	// switch in passthrough).
	static GstPadProbeReturn onCastVideoParsedCaps(GstPad *, GstPadProbeInfo *info, gpointer data) {
		GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
		if (GST_EVENT_TYPE(event) != GST_EVENT_CAPS) return GST_PAD_PROBE_OK;
		GstCaps *caps = nullptr;
		gst_event_parse_caps(event, &caps);
		if (!caps || gst_caps_is_empty(caps) || gst_caps_is_any(caps)) return GST_PAD_PROBE_OK;
		const GstStructure *s = gst_caps_get_structure(caps, 0);
		int width = 0, height = 0;
		gst_structure_get_int(s, "width", &width);
		gst_structure_get_int(s, "height", &height);
		std::string codec = codecString(s);
		GST_INFO("cast video codec: %s", codec.c_str());
		static_cast<Impl *>(data)->post([codec = std::move(codec), width, height](Impl &i) {
			i.master.videoCodec = codec;
			if (width > 0 && height > 0) {
				i.master.width = width;
				i.master.height = height;
			}
			i.writeMaster();
		});
		return GST_PAD_PROBE_OK;
	}

	bool buildCastVideo(GstBin *bin, GstElement *filter, GstCaps *caps) {
		if (!caps || gst_caps_is_empty(caps) || gst_caps_is_any(caps)) return false;
		const GstStructure *s = gst_caps_get_structure(caps, 0);
		int width = 0, height = 0;
		gst_structure_get_int(s, "width", &width);
		gst_structure_get_int(s, "height", &height);
		std::vector<GstElement *> chain{gst_element_factory_make("queue", nullptr)};
		guint bitrate = 20'000'000; // passthrough: unknown, generous
		const bool raw = gst_structure_has_name(s, "video/x-raw"), hevc = gst_structure_has_name(s, "video/x-h265");
		GstElement *subs = gst_bin_get_by_name(bin, "subtitles"); // bitmap burn-in
		if (raw) {
			if (subs) chain.push_back(subs);
			chain.push_back(gst_element_factory_make("videoconvert", nullptr));
			// Burns in the overlay's text cues.
			if (burnText) {
				GstElement *text = gst_element_factory_make("overlaycomposition", nullptr);
				if (text) overlay.connect(text);
				chain.push_back(text);
			}
			const H264Chain h264 = makeH264Chain(s, formats.maxHeight);
			width = h264.width;
			height = h264.height;
			bitrate = h264.bitrate;
			chain.insert(chain.end(), h264.elements.begin(), h264.elements.end());
		} else {
			chain.push_back(gst_element_factory_make(hevc ? "h265parse" : "h264parse", nullptr));
		}
		GstElement *parse = chain.back();
		// fmp4mux requires the DTS Matroska does not have.
		if (!raw && matroska.load())
			chain.push_back(gst_element_factory_make(hevc ? "h265timestamper" : "h264timestamper", nullptr));
		chain.push_back(makeHlsSink("hlscmafsink", "video", out.dir + "/video", targetDuration, out.maxFiles));
		if (subs) gst_object_unref(subs); // the bin owns it
		if (std::any_of(chain.begin(), chain.end(), [](GstElement *e) { return !e; })) {
			for (size_t i = 0; i < chain.size(); ++i)
				if (!chain[i]) GST_ERROR("cast video: chain element %zu not created", i);
			for (GstElement *e : chain)
				if (e && e != subs) gst_object_unref(e);
			return false;
		}
		GstElement *prev = filter;
		for (GstElement *e : chain)
			if (e != subs) gst_bin_add(bin, e); // the bin owns all, even on link failure
		for (GstElement *e : chain) {
			if (!gst_element_link_pads(prev, nullptr, e, e == subs ? "video_sink" : nullptr)) {
				GST_ERROR("cast video: cannot link %s -> %s", GST_ELEMENT_NAME(prev), GST_ELEMENT_NAME(e));
				return false;
			}
			prev = e;
		}
		watchSink(chain.back(), 0);
		GstPad *src = gst_element_get_static_pad(parse, "src");
		gst_pad_add_probe(src, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM, &Impl::onCastVideoParsedCaps, this, nullptr);
		gst_object_unref(src);
		std::for_each(chain.rbegin(), chain.rend(), gst_element_sync_state_with_parent);
		post([width, height, bitrate](Impl &i) {
			i.master.width = width;
			i.master.height = height;
			i.master.videoBitrate = bitrate;
		});
		GST_INFO("cast video: %dx%d", width, height);
		return true;
	}

	// -- audio ---------------------------------------------------------------

	// shortcut: audio is always re-encoded to AAC (cheap); upgrade path is
	// passing AAC through like video. Whisper taps it before the encoder.
	GstElement *makeAudioBin() {
		GstElement *bin = gst_bin_new("fermata-cast-audio");
		GstElement *queue = gst_element_factory_make("queue", nullptr);
		GstElement *pre = gst_element_factory_make("audioconvert", nullptr);
		auto *tap = GST_ELEMENT(g_object_new(FERMATA_TYPE_WHISPER, nullptr));
		GstElement *convert = gst_element_factory_make("audioconvert", nullptr);
		GstElement *resample = gst_element_factory_make("audioresample", nullptr);
		GstElement *filter = gst_element_factory_make("capsfilter", nullptr);
		GstElement *encoder = gst_element_factory_make("avenc_aac", nullptr);
		GstElement *parse = gst_element_factory_make("aacparse", nullptr);
		GstElement *sink = makeHlsSink("hlscmafsink", "audio", out.dir + "/audio", targetDuration, out.maxFiles);
		const std::initializer_list<GstElement *> all{bin,			queue,	pre,		 tap,		convert,
																									resample, filter, encoder, parse, sink};
		if (!std::all_of(all.begin(), all.end(), [](GstElement *e) { return e; })) {
			for (GstElement *e : all)
				if (e) gst_object_unref(e);
			GST_ERROR("cast audio: element unavailable (avenc_aac, hlscmafsink)");
			return nullptr;
		}
		GstCaps *caps = gst_caps_from_string("audio/x-raw, channels=(int)[1,2]");
		g_object_set(filter, "caps", caps, nullptr);
		gst_caps_unref(caps);
		g_object_set(encoder, "bitrate", static_cast<gint>(CAST_AUDIO_BITRATE), nullptr);
		gst_bin_add_many(GST_BIN(bin), queue, pre, tap, convert, resample, filter, encoder, parse, sink, nullptr);
		if (!gst_element_link_many(queue, pre, tap, convert, resample, filter, encoder, parse, sink, nullptr)) {
			gst_object_unref(bin);
			return nullptr;
		}
		whisper = FERMATA_WHISPER(tap);
		fermata_whisper_set_cue_func(whisper, &Impl::onWhisperCue, this);
		// Read far faster than transcribed unless it streams in realtime.
		fermata_whisper_set_blocking(whisper, !realtime());
		applyTranscription();
		watchSink(sink, 1);
		GstPad *pad = gst_element_get_static_pad(queue, "sink");
		addCastGate(bin, pad, false);
		gst_object_unref(pad);
		return bin;
	}

	// Caller holds padsMutex.
	void applyTranscription() const {
		if (!whisper) return;
		const Transcription &t = transcription;
		if (!t.model.empty())
			g_object_set(whisper, "model-path", t.model.c_str(), "vad-model-path", t.vad.c_str(), "use-gpu",
									 static_cast<gboolean>(t.gpu), "lookahead-ms", t.lookaheadMs, "language",
									 t.lang.empty() ? "auto" : t.lang.c_str(), nullptr);
		g_object_set(whisper, "enabled", static_cast<gboolean>(!t.model.empty()), nullptr);
		fermata_whisper_set_translation(whisper, t.translator.c_str(), t.modelsDir.c_str(), t.translateLang.c_str());
	}

	void setWindowEnd(GstClockTime end) {
		{
			std::lock_guard lock(windowMutex);
			windowEnd = end;
		}
		windowCv.notify_all();
	}

	void setSinkTime(size_t index, GstClockTime t) {
		{
			std::lock_guard lock(windowMutex);
			sinkTimes[index] = t;
		}
		windowCv.notify_all();
	}

	struct SinkPad {
		Impl *impl;
		size_t index; // in sinkTimes
	};

	// Holds a media sink's stream at windowEnd, a faster one would evict segments the receiver has yet to play, and
	// a target duration past the other's: a receiver joins at the end of the longest playlist, where a slower stream
	// (audio being transcribed) has nothing yet. Reports its end: the rendition then ends too.
	void watchSink(GstElement *sink, size_t index) {
		setSinkTime(index, 0);
		GstPad *pad = gst_element_get_static_pad(sink, "sink");
		gst_pad_add_probe(
				pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM),
				[](GstPad *pad, GstPadProbeInfo *info, gpointer data) {
					Impl *impl = static_cast<SinkPad *>(data)->impl;
					const size_t index = static_cast<SinkPad *>(data)->index;
					const bool buffer = info->type & GST_PAD_PROBE_TYPE_BUFFER;
					GstClockTime t = GST_CLOCK_TIME_NONE;
					if (buffer) {
						t = GST_BUFFER_PTS(GST_PAD_PROBE_INFO_BUFFER(info));
					} else if (GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info); GST_EVENT_TYPE(event) == GST_EVENT_GAP) {
						gst_event_parse_gap(event, &t, nullptr);
					} else {
						if (GST_EVENT_TYPE(event) == GST_EVENT_EOS) {
							impl->setSinkTime(index, GST_CLOCK_TIME_NONE);
							impl->post([](Impl &i) { i.onMediaEnded(); });
						}
						return GST_PAD_PROBE_OK;
					}
					GstEvent *event = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
					if (!event) return GST_PAD_PROBE_OK;
					const GstSegment *segment = nullptr;
					gst_event_parse_segment(event, &segment);
					t = gst_segment_to_running_time(segment, GST_FORMAT_TIME, t);
					gst_event_unref(event);
					if (!GST_CLOCK_TIME_IS_VALID(t)) return GST_PAD_PROBE_OK;
					impl->setSinkTime(index, t);
					if (!buffer) return GST_PAD_PROBE_OK;
					std::unique_lock lock(impl->windowMutex);
					impl->windowCv.wait(lock, [&, lead = impl->targetDuration * GST_SECOND] {
						const GstClockTime other = impl->sinkTimes[1 - index];
						return !GST_CLOCK_TIME_IS_VALID(impl->windowEnd) ||
									 (t < impl->windowEnd && (!GST_CLOCK_TIME_IS_VALID(other) || t <= other + lead));
					});
					return GST_PAD_PROBE_OK;
				},
				new SinkPad{this, index}, [](gpointer data) { delete static_cast<SinkPad *>(data); });
		gst_object_unref(pad);
	}

	// -- rendition -----------------------------------------------------------

	// The rendition's appsrc ! hlswebvttsink; fragments are pushed by emitFragments.
	bool addRendition() {
		GstElement *src = gst_element_factory_make("appsrc", nullptr);
		GstElement *sink = makeHlsSink("hlswebvttsink", "subs", out.dir + "/subs", targetDuration, out.maxFiles);
		if (!src || !sink) {
			for (GstElement *e : {src, sink})
				if (e) gst_object_unref(e);
			return false;
		}
		GstCaps *caps = gst_caps_new_empty_simple("application/x-subtitle-vtt-fragmented");
		g_object_set(src, "caps", caps, "format", GST_FORMAT_TIME, "is-live", FALSE, "block", FALSE, "max-bytes",
								 guint64{0}, nullptr);
		gst_caps_unref(caps);
		gst_bin_add_many(GST_BIN(pipeline), src, sink, nullptr);
		if (!gst_element_link(src, sink)) return false;
		subsSrc = src;
		pushFragmentStart(0);
		return true;
	}

	// The header buffer starting fragment k; it also ends fragment k - 1.
	void pushFragmentStart(int64_t k) const {
		static constexpr std::string_view header = "WEBVTT\n\n";
		GstBuffer *b = gst_buffer_new_memdup(header.data(), header.size());
		GST_BUFFER_PTS(b) = k * targetDuration * GST_SECOND;
		GST_BUFFER_DURATION(b) = targetDuration * GST_SECOND;
		GST_BUFFER_FLAG_SET(b, GST_BUFFER_FLAG_HEADER);
		gst_app_src_push_buffer(GST_APP_SRC(subsSrc), b);
	}

	// Whether cues of the slot starting before untilMs may still come: its file is being loaded or translated, the
	// latter in media order from the position on. translating: the embedded track, in media order too. Caller holds
	// cuesMutex.
	bool cuesPending(const std::string &slot, const std::vector<Cue> &cues, uint64_t untilMs, bool translating) const {
		if (const auto it = externalSubs.find(slot); it != externalSubs.end()) return !it->second.loaded;
		if (!slot.starts_with(TRANSLATED)) return false;
		const std::string_view src = std::string_view(slot).substr(TRANSLATED.size());
		const bool running = src.starts_with(EMBEDDED)
														 ? translating
														 : src.starts_with(EXTERNAL) && (cues.empty() || !trackFiles.contains(slot));
		return running && std::none_of(cues.begin(), cues.end(), [untilMs](const Cue &c) { return c.startMs >= untilMs; });
	}

	// Writes the fragments the producer and the growing tracks are past, once their cues are there: the merged cues of
	// the slots, in session time, each in every fragment it overlaps. Ends the rendition with the media.
	void emitFragments() {
		if (!subsSrc) return;
		const bool ended = mediaEnded && mediaEnded >= static_cast<int>(master.video) + static_cast<int>(master.audio);
		const int64_t end = producedMs() - (ended ? 0 : renditionLagMs);
		const int64_t td = targetDuration * int64_t{1000};
		if (end >= (fragment + 1) * td) {
			std::array<std::vector<Cue>, 2> tracks;
			const auto start = static_cast<uint64_t>(startMs);
			int64_t last = fragment; // past the last fragment to write
			const bool translating = !translator->waitIdle(std::chrono::milliseconds(0));
			{
				std::lock_guard lock(cuesMutex);
				for (size_t i = 0; i < slots.size(); ++i)
					if (store && !slots[i].empty()) tracks[i] = store->snapshotTrack(slots[i]);
				const auto pending = [&](uint64_t until) {
					return cuesPending(slots[0], tracks[0], until, translating) ||
								 cuesPending(slots[1], tracks[1], until, translating);
				};
				while (end >= (last + 1) * td && (cuesTimedOut || !pending(start + (last + 1) * td))) ++last;
			}
			if (last > fragment) {
				cuesPendingNs = 0;
			} else if (const int64_t now = fermata::runtime::steadyNs(); !cuesPendingNs) {
				cuesPendingNs = now;
			} else if (now - cuesPendingNs >= CUE_WAIT_NS) {
				GST_WARNING("cast subtitles are late, not waiting for them");
				cuesTimedOut = true;
				return emitFragments();
			}
			writeFragments(fermata::subs::mergeCues(tracks[0], tracks[1], out.yellow), last);
			if (end >= (fragment + 1) * td) return; // the rest once its cues came
		}
		if (ended) gst_app_src_end_of_stream(GST_APP_SRC(std::exchange(subsSrc, nullptr)));
	}

	// The fragments up to last, exclusive.
	void writeFragments(const std::vector<Cue> &cues, int64_t last) {
		const int64_t td = targetDuration * int64_t{1000};
		const auto start = static_cast<uint64_t>(startMs);
		for (; fragment < last; ++fragment) {
			const uint64_t from = start + fragment * td, until = from + td;
			for (const Cue &c : cues) {
				if (c.endMs <= from || c.startMs >= until) continue;
				std::string text;
				fermata::subs::appendVttCue(text, {std::max(c.startMs, start) - start, c.endMs - start, c.text});
				GstBuffer *b = gst_buffer_new_memdup(text.data(), text.size());
				GST_BUFFER_PTS(b) = (std::max(c.startMs, from) - start) * GST_MSECOND;
				GST_BUFFER_DURATION(b) = (std::min(c.endMs, until) - std::max(c.startMs, from)) * GST_MSECOND;
				GST_BUFFER_FLAG_SET(b, GST_BUFFER_FLAG_DELTA_UNIT);
				gst_app_src_push_buffer(GST_APP_SRC(subsSrc), b);
			}
			pushFragmentStart(fragment + 1);
		}
	}

	void onMediaEnded() {
		if (!producing) return;
		++mediaEnded;
		emitFragments();
	}

	// -- session -------------------------------------------------------------

	// Session ms the receiver can play up to: the end of the shortest media playlist, 0 until each has a segment.
	int64_t producedMs() const {
		int64_t end = -1;
		for (const auto &[sink, present] : {std::pair{"video", master.video}, std::pair{"audio", master.audio}}) {
			if (!present) continue;
			const auto it = producedNs.find(sink);
			const int64_t ns = it == producedNs.end() ? 0 : it->second;
			end = end < 0 ? ns : std::min(end, ns);
		}
		return std::max<int64_t>(end, 0) / 1'000'000;
	}

	void writeMaster() {
		if (!producing || !selected) return;
		std::string m = writeMasterPlaylist(master);
		if (m.empty() || m == masterText) return;
		GError *err = nullptr;
		if (!g_file_set_contents((out.dir + "/master.m3u8").c_str(), m.c_str(), -1, &err)) {
			GST_ERROR("cast master playlist: %s", err->message);
			g_error_free(err);
			return;
		}
		GST_INFO("cast master playlist written: %s", master.videoCodec.c_str());
		masterText = std::move(m);
		checkReady();
	}

	// The master and a segment of every playlist, the requested start in them: the receiver can LOAD.
	void checkReady() {
		if (ready || masterText.empty() || (!mediaEnded && producedMs() <= out.startMs - startMs)) return;
		for (const auto &[sink, present] :
				 {std::pair{"video", master.video}, std::pair{"audio", master.audio}, std::pair{"subs", master.subtitles}})
			if (present && !producedNs.contains(sink)) return;
		ready = true;
		event(CastEvent::Ready, std::to_string(startMs));
	}

	// Paced by the server and the receiver, not by the window.
	bool realtime() const { return probe.live || !probe.seekable; }

	// The sinks hold the media within the playlists' window from the receiver's (extrapolated) position, moved with
	// hysteresis on the producer's lead; realtime inputs are PAUSED with the receiver.
	void pace() {
		if (!producing || producedNs.empty()) return;
		int64_t receiver = receiverMs;
		if (!receiverPaused && receiverAtNs) receiver += (fermata::runtime::steadyNs() - receiverAtNs) / 1'000'000;
		const bool pause = pacing.update(producedMs() - receiver, targetDuration * int64_t{1000}, PLAYLIST_LENGTH,
																		 realtime(), receiverPaused);
		if (!pause && !realtime()) setWindowEnd(receiver * GST_MSECOND + windowNs());
		if (pause == pacedPause) return;
		pacedPause = pause;
		GST_INFO("cast producer %s, %" G_GINT64_FORMAT " ms ahead", pause ? "paused" : "resumed", producedMs() - receiver);
		if (realtime()) gst_element_set_state(pipeline, pause ? GST_STATE_PAUSED : GST_STATE_PLAYING);
	}

	// The segment being written is not listed yet.
	GstClockTime windowNs() const { return (PLAYLIST_LENGTH - 1) * targetDuration * GST_SECOND; }

	void onSegment(const GstStructure *s, const char *sink) {
		guint64 rt = 0, duration = 0;
		gst_structure_get_uint64(s, "running-time", &rt);
		gst_structure_get_uint64(s, "duration", &duration);
		producedNs[sink] = static_cast<int64_t>(rt + duration);
		emitFragments();
		checkReady();
		pace();
	}

	// select-streams replaces the whole selection: every text stream is listed, so the tap stores them all.
	void selectStreams(GstElement *target, GstMessage *msg) const {
		GstStreamCollection *collection = nullptr;
		gst_message_parse_stream_collection(msg, &collection);
		if (!collection) return;
		int video = 0, audio = 0;
		GList *ids = nullptr;
		bool media = false;
		for (guint i = 0, n = gst_stream_collection_get_size(collection); i < n; i++) {
			GstStream *stream = gst_stream_collection_get_stream(collection, i);
			const auto type = gst_stream_get_stream_type(stream);
			if (type & GST_STREAM_TYPE_VIDEO) {
				if (video++ != selection.videoTrack) continue;
			} else if (type & GST_STREAM_TYPE_AUDIO) {
				if (audio++ != selection.audioTrack) continue;
			} else if (!(type & GST_STREAM_TYPE_TEXT)) continue;
			const char *id = gst_stream_get_stream_id(stream);
			if (!id || !*id) continue;
			media |= (type & (GST_STREAM_TYPE_VIDEO | GST_STREAM_TYPE_AUDIO)) != 0;
			ids = g_list_prepend(ids, const_cast<char *>(id));
		}
		if (media && !gst_element_send_event(target, gst_event_new_select_streams(ids)))
			GST_WARNING("cast: select-streams rejected");
		g_list_free(ids);
		gst_object_unref(collection);
	}

	void updateStreams(GstMessage *msg) {
		GstStreamCollection *collection = nullptr;
		gst_message_parse_stream_collection(msg, &collection);
		if (!collection) return;
		Probe next;
		std::vector<std::string> texts;
		const bool isHls = hls.load();
		for (guint i = 0, n = gst_stream_collection_get_size(collection); i < n; i++) {
			GstStream *stream = gst_stream_collection_get_stream(collection, i);
			const GstStreamType type = gst_stream_get_stream_type(stream);
			const char *sid = gst_stream_get_stream_id(stream);
			GstTagList *tags = gst_stream_get_tags(stream);
			gchar *lang = nullptr, *codec = nullptr, *title = nullptr;
			if (tags) {
				gst_tag_list_get_string(tags, GST_TAG_LANGUAGE_CODE, &lang);
				gst_tag_list_get_string(tags, GST_TAG_AUDIO_CODEC, &codec);
				gst_tag_list_get_string(tags, GST_TAG_TITLE, &title);
				gst_tag_list_unref(tags);
			}
			GstCaps *caps = gst_stream_get_caps(stream);
			const GstStructure *s =
					caps && !gst_caps_is_empty(caps) && !gst_caps_is_any(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
			if (type & GST_STREAM_TYPE_VIDEO) {
				int width = 0, height = 0;
				if (s) {
					gst_structure_get_int(s, "width", &width);
					gst_structure_get_int(s, "height", &height);
				}
				next.videoTracks.push_back(width > 0 && height > 0 ? std::to_string(width) + "x" + std::to_string(height)
																													 : "Stream " + std::to_string(next.videoTracks.size() + 1));
			} else if (type & GST_STREAM_TYPE_AUDIO) {
				std::string name = title ? title : "";
				if (isHls && sid) name = hlsRenditionName(sid, "/audio-", lang ? lang : "");
				next.audioTracks.push_back({lang && *lang ? lang : "Audio", codec && *codec ? codec : "", std::move(name)});
			} else if (type & GST_STREAM_TYPE_TEXT) {
				const char *name = s ? gst_structure_get_name(s) : "";
				const bool text = !g_str_has_prefix(name, "subpicture/") && !g_str_has_prefix(name, "video/");
				std::string trackName = title ? title : "";
				if (trackName.empty() && isHls && sid) trackName = hlsRenditionName(sid, "/text-", lang ? lang : "");
				next.subTracks.push_back({std::string(EMBEDDED) + std::to_string(next.subTracks.size()),
																	lang && *lang			? lang
																	: title && *title ? title
																										: "Subtitle",
																	text, std::move(trackName)});
				texts.emplace_back(sid ? sid : "");
			}
			if (caps) gst_caps_unref(caps);
			g_free(lang);
			g_free(codec);
			g_free(title);
		}
		gst_object_unref(collection);
		{
			std::lock_guard lock(cuesMutex);
			subtitleStreams = next.subTracks;
			textIds = std::move(texts);
		}
		probe.videoTracks = std::move(next.videoTracks);
		probe.audioTracks = std::move(next.audioTracks);
		probe.subTracks = std::move(next.subTracks);
		if (!adaptive.load()) selectStreams(decode, msg);
	}

	void updateSelected(GstMessage *msg) {
		selectedIds.clear();
		bool video = false, audio = false;
		for (guint i = 0, n = gst_message_streams_selected_get_size(msg); i < n; i++) {
			GstStream *stream = gst_message_streams_selected_get_stream(msg, i);
			if (!stream) continue;
			const GstStreamType type = gst_stream_get_stream_type(stream);
			if (type & (GST_STREAM_TYPE_VIDEO | GST_STREAM_TYPE_AUDIO))
				if (const char *sid = gst_stream_get_stream_id(stream)) selectedIds.insert(sid);
			video |= (type & GST_STREAM_TYPE_VIDEO) != 0;
			audio |= (type & GST_STREAM_TYPE_AUDIO) != 0;
			gst_object_unref(stream);
		}
		selected = true;
		master.video = video;
		master.audio = audio;
		castSelected.store(video + audio);
		if (probing) return finishProbe(false);
		writeMaster();
		postCastSeek();
	}

	// Once every selected video and audio stream is exposed (or on timeout): its duration and seekability.
	void finishProbe(bool timeout) {
		if (!probing || probeTimer == nullptr) return;
		if (!timeout &&
				(!selected || !std::includes(exposedIds.begin(), exposedIds.end(), selectedIds.begin(), selectedIds.end())))
			return;
		dropSource(probeTimer);
		if (!selected) return fail({ErrorDomain::Source, 0, false, "No streams found"});
		{
			std::lock_guard lock(padsMutex);
			for (const auto &[pad, id] : held) {
				gint64 ns = 0;
				if (!probe.durationMs && gst_pad_query_duration(pad, GST_FORMAT_TIME, &ns) && ns > 0)
					probe.durationMs = ns / GST_MSECOND;
				GstQuery *q = gst_query_new_seeking(GST_FORMAT_TIME);
				gboolean seekable = FALSE;
				if (gst_pad_query(pad, q)) gst_query_parse_seeking(q, nullptr, &seekable, nullptr, nullptr);
				gst_query_unref(q);
				probe.seekable |= seekable != FALSE;
			}
		}
		GST_INFO("cast probe: %zu video, %zu audio, %zu subtitle streams, %" G_GINT64_FORMAT " ms, seekable=%d",
						 probe.videoTracks.size(), probe.audioTracks.size(), probe.subTracks.size(), probe.durationMs,
						 probe.seekable);
		callback->onProbed(gen, probe);
	}

	static gboolean onBusMessage(GstBus *, GstMessage *msg, gpointer data) {
		auto *impl = static_cast<Impl *>(data);
		impl->dispatch([impl, msg] { impl->onMessage(msg); });
		return G_SOURCE_CONTINUE;
	}

	void onMessage(GstMessage *msg) {
		if (!pipeline) return;
		switch (GST_MESSAGE_TYPE(msg)) {
		case GST_MESSAGE_ERROR: {
			GError *err = nullptr;
			gchar *debug = nullptr;
			gst_message_parse_error(msg, &err, &debug);
			GST_ERROR("cast ERROR from %s: %s (%s)", GST_OBJECT_NAME(GST_MESSAGE_SRC(msg)), err ? err->message : "",
								debug ? debug : "");
			PlayerError e = fermata_classify_error(err, uri);
			g_clear_error(&err);
			g_free(debug);
			fail(e);
			break;
		}
		case GST_MESSAGE_WARNING:
			if (FERMATA_IS_WHISPER(GST_MESSAGE_SRC(msg))) {
				GError *err = nullptr;
				gst_message_parse_warning(msg, &err, nullptr);
				event(CastEvent::SubtitleError, err ? err->message : "");
				g_clear_error(&err);
			}
			break;
		case GST_MESSAGE_STREAM_COLLECTION:
			updateStreams(msg);
			break;
		case GST_MESSAGE_STREAMS_SELECTED:
			updateSelected(msg);
			break;
		case GST_MESSAGE_APPLICATION:
			if (gst_message_has_name(msg, CAST_SEEK) && castGateNs.load()) resumeSeek();
			break;
		case GST_MESSAGE_ELEMENT: {
			const GstStructure *s = gst_message_get_structure(msg);
			if (gst_structure_has_name(s, "hls-segment-added")) {
				onSegment(s, GST_OBJECT_NAME(GST_MESSAGE_SRC(msg)));
			} else if (gst_structure_has_name(s, FERMATA_TRANSLATION_MISSING)) {
				if (const char *src = gst_structure_get_string(s, "src")) event(CastEvent::TranslationMissing, src);
			}
			break;
		}
		case GST_MESSAGE_EOS:
			GST_INFO("cast session produced to the end");
			break;
		case GST_MESSAGE_LATENCY:
			gst_bin_recalculate_latency(GST_BIN(pipeline));
			break;
		default:
			break;
		}
	}

	// -- commands ------------------------------------------------------------

	void open(int64_t nextGen, std::string nextUri, std::vector<std::string> nextHeaders, int64_t token, int fd,
						std::string key, PlayerSelection sel, Formats f) {
		stopPipeline();
		closeSource();
		clearMedia();
		hls.store(false);
		matroska.store(false);
		gen = mediaGen = nextGen;
		sourceFd = fd;
		sourceToken = token;
		static std::atomic<uint64_t> fdKeys{0};
		if (key.empty()) key = nextUri.starts_with("fd://") ? "cast-fd#" + std::to_string(++fdKeys) : nextUri;
		bindCues(std::move(key));
		uri = fd >= 0 ? "fd://" + std::to_string(fd) : std::move(nextUri);
		headers = std::move(nextHeaders);
		if (sel.audioTrack == PlayerSelection::DEFAULT_AUDIO) sel.audioTrack = 0;
		selection = sel;
		formats = f;
		probe = {};
		selectSubtitles(std::move(sel.subPrimary), std::move(sel.subSecondary));
		if (!buildPipeline(true)) return;
		probing = true;
		blocking = true; // no streaming thread yet
		probeTimer = addTimeout(
				context, PROBE_TIMEOUT_S * 1000,
				+[](gpointer data) -> gboolean {
					return onTimer(static_cast<Impl *>(data), [impl = static_cast<Impl *>(data)] {
						impl->finishProbe(true);
						return false;
					});
				},
				this);
		const GstStateChangeReturn ret = gst_element_set_state(pipeline, GST_STATE_PAUSED);
		if (ret == GST_STATE_CHANGE_FAILURE) return fail({ErrorDomain::Source, 0, false, "Cannot open " + uri});
		// Live sources stream in PLAYING only; the held pads keep their data back.
		if (ret == GST_STATE_CHANGE_NO_PREROLL) {
			probe.live = true;
			gst_element_set_state(pipeline, GST_STATE_PLAYING);
		}
	}

	void produce(int64_t nextGen, Output next) {
		if (next.media != mediaGen) return;
		gen = nextGen;
		if (uri.empty()) return fail({ErrorDomain::Source, 0, false, "No media"});
		{
			// A bitmap track is shown alone, as the primary (see selectSubtitles).
			std::lock_guard lock(cuesMutex);
			const int e = embeddedIndex(next.selection.subPrimary);
			const bool bitmap = e >= 0 && e < static_cast<int>(subtitleStreams.size()) && !subtitleStreams[e].text;
			bitmapSid = bitmap && e < static_cast<int>(textIds.size()) ? textIds[e] : "";
		}
		const bool text = !next.selection.subPrimary.empty() && bitmapSid.empty();
		burnText = text && next.burnIn;
		burn = burnText || !bitmapSid.empty();
		rendition = text && !burnText;
		if (next.selection.audioTrack == PlayerSelection::DEFAULT_AUDIO) next.selection.audioTrack = 0;
		// Reused for its held pads: a pipe cannot be read again from the start.
		const bool reuse = probing && !burn && next.selection.videoTrack == selection.videoTrack &&
											 next.selection.audioTrack == selection.audioTrack;
		dropSource(probeTimer);
		if (!reuse) {
			stopPipeline();
			selection = next.selection;
			rewind();
		}
		producing = true;
		probing = false;
		out = std::move(next);
		startMs = out.startMs;
		// The encoder's GOP is ~2 s; a passed through one is typically up to 6 s.
		targetDuration = burn ? 2 : 6;
		setWindowEnd(realtime() ? GST_CLOCK_TIME_NONE : windowNs());
		selectSubtitles(out.selection.subPrimary, out.selection.subSecondary);
		{
			std::lock_guard lock(cuesMutex);
			overlay.setTracks(store, slots[0], slots[1]);
			const bool whisper = slots[0] == GENERATED || slots[1] == GENERATED || slots[0].starts_with("tr:gen:") ||
													 slots[1].starts_with("tr:gen:");
			const bool growing = !slots[0].starts_with(EXTERNAL) || (!slots[1].empty() && !slots[1].starts_with(EXTERNAL));
			// Within the paced window, else the subtitle playlist never gets ready.
			renditionLagMs = growing ? std::min<int64_t>(CUE_LAG_MS + (whisper ? transcription.lookaheadMs : 0),
																									 (PLAYLIST_LENGTH - 3) * int64_t{1000} * targetDuration)
															 : 0;
		}
		overlay.setScale(out.subScale);
		master.subtitles = rendition;
		master.subtitlesLang = rendition ? subtitlesLang() : "";
		master.audioBitrate = CAST_AUDIO_BITRATE;
		g_mkdir_with_parents(out.dir.c_str(), 0700);
		castGateNs.store(out.startMs * GST_MSECOND);
		castSeekNs.store(out.startMs * GST_MSECOND);
		castGatePassed.store(0);
		castGateFlowed.store(false);
		castGatePosted.store(false);
		castGateOpen.store(false);
		castSeeks.store(0);
		castLocating.store(false);
		castFound.store(false);
		if (!reuse && !buildPipeline(!burn)) return;
		if (rendition && !addRendition()) return fail({ErrorDomain::Pipeline, 0, false, "Cast subtitles unavailable"});
		armCastGateTimer();
		paceTimer = addTimeout(
				context, PACE_INTERVAL_MS,
				+[](gpointer data) -> gboolean {
					return onTimer(static_cast<Impl *>(data), [impl = static_cast<Impl *>(data)] {
						impl->emitFragments();
						impl->pace();
						return true;
					});
				},
				this);
		if (reuse) {
			// Selected already: the gate may seek once the held pads flow.
			std::lock_guard lock(padsMutex);
			blocking = false;
			for (auto &[pad, id] : held) {
				route(pad);
				gst_pad_remove_probe(pad, id);
				gst_object_unref(pad);
			}
			held.clear();
		} else {
			std::lock_guard lock(padsMutex);
			blocking = false;
		}
		if (gst_element_set_state(pipeline, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE)
			return fail({ErrorDomain::Pipeline, 0, false, "Cannot start the cast session"});
		writeMaster();
	}

	// BCP 47 language of the primary slot, empty if unknown.
	std::string subtitlesLang() {
		std::lock_guard lock(cuesMutex);
		const std::string &id = slots[0];
		if (id.starts_with(TRANSLATED)) return id.substr(id.rfind(':') + 1);
		if (const auto it = externalSubs.find(id); it != externalSubs.end()) return it->second.lang;
		if (const int e = embeddedIndex(id); e >= 0 && e < static_cast<int>(subtitleStreams.size()))
			return subtitleStreams[e].lang == "Subtitle" ? "" : subtitleStreams[e].lang;
		return id == GENERATED ? transcription.lang : "";
	}

	void stop() {
		stopPipeline();
		closeSource();
		clearMedia();
		bindCues("");
		uri.clear();
		headers.clear();
	}

	void updateReceiver(int64_t positionMs, bool paused) {
		receiverMs = positionMs;
		receiverAtNs = fermata::runtime::steadyNs();
		receiverPaused = paused;
		pace();
	}

	void transcribe(Transcription t) {
		std::lock_guard lock(padsMutex);
		t.translator = std::move(transcription.translator);
		t.modelsDir = std::move(transcription.modelsDir);
		t.translateLang = std::move(transcription.translateLang);
		transcription = std::move(t);
		applyTranscription();
	}

	void translate(const std::string &impl, const std::string &modelsDir, const std::string &lang,
								 const std::string &sourceTrack, const std::string &sourceLang) {
		const bool generated = sourceTrack == GENERATED;
		{
			std::lock_guard lock(padsMutex);
			transcription.translator = impl;
			transcription.modelsDir = modelsDir;
			transcription.translateLang = generated ? lang : "";
			applyTranscription();
		}
		// Same-language cues bypass the queue, see storeCue.
		const bool queue = sourceTrack.starts_with(EMBEDDED) && !lang.empty() && lang != sourceLang;
		translator->configure(queue ? impl : "", queue ? modelsDir : "", queue ? lang : "");
		translator->clear();
		std::lock_guard lock(cuesMutex);
		translateSrc = sourceTrack;
		translateSrcLang = sourceLang;
		translateTargetLang = lang;
	}
};

CastPipeline::CastPipeline(std::shared_ptr<CastCallback> callback) : impl(std::make_shared<Impl>(std::move(callback))) {
	impl->start();
}

CastPipeline::~CastPipeline() { impl->releaseAsync(); }

void CastPipeline::open(int64_t gen, std::string uri, std::vector<std::string> headers, int64_t sourceToken,
												std::string cuesKey, PlayerSelection selection, Formats formats) {
	int fd = -1;
#ifndef _WIN32
	// The pipeline reads its own duplicate, closed once no pipeline reads it.
	if (uri.starts_with("fd://")) {
		int n = -1;
		const char *end = uri.data() + uri.size();
		if (const auto r = std::from_chars(uri.data() + 5, end, n); r.ec == std::errc() && r.ptr == end && n >= 0) {
			fd = fcntl(n, F_DUPFD_CLOEXEC, 0);
			if (fd < 0) GST_WARNING("fd %d: dup failed (%s), reading it directly", n, g_strerror(errno));
		}
	}
#endif
	impl->post([=, uri = std::move(uri), headers = std::move(headers), cuesKey = std::move(cuesKey),
							selection = std::move(selection), fd = OwnedFd(fd)](Impl &i) mutable {
		i.open(gen, std::move(uri), std::move(headers), sourceToken, fd.release(), std::move(cuesKey), std::move(selection),
					 formats);
	});
}

void CastPipeline::produce(int64_t gen, Output output) {
	impl->post([gen, output = std::move(output)](Impl &i) mutable { i.produce(gen, std::move(output)); });
}

void CastPipeline::idle(int64_t media) {
	impl->post([media](Impl &i) {
		if (media == i.mediaGen) i.stopPipeline();
	});
}

void CastPipeline::stop() {
	impl->post([](Impl &i) { i.stop(); });
}

void CastPipeline::setSubtitles(std::string primary, std::string secondary) {
	impl->post([primary = std::move(primary), secondary = std::move(secondary)](Impl &i) mutable {
		i.selectSubtitles(std::move(primary), std::move(secondary));
	});
}

void CastPipeline::updateReceiver(int64_t positionMs, bool paused) {
	impl->post([=](Impl &i) { i.updateReceiver(positionMs, paused); });
}

void CastPipeline::addSubtitleStream(std::string id, std::string uri, std::vector<std::string> headers,
																		 std::string lang) {
	if (!id.starts_with(EXTERNAL)) return;
	impl->post([id = std::move(id), uri = std::move(uri), headers = std::move(headers),
							lang = std::move(lang)](Impl &i) mutable {
		std::lock_guard lock(i.cuesMutex);
		const bool selected = i.slots[0] == id || i.slots[1] == id;
		if (selected) i.queueLoad(id, uri, headers);
		i.externalSubs[std::move(id)] = {std::move(uri), std::move(headers), std::move(lang), false, selected};
	});
}

void CastPipeline::transcribe(std::string modelPath, std::string vadModelPath, std::string lang, bool useGpu,
															unsigned lookaheadMs) {
	impl->post([=, model = std::move(modelPath), vad = std::move(vadModelPath), lang = std::move(lang)](Impl &i) mutable {
		const bool on = !model.empty();
		i.transcribe({std::move(model),
									std::move(vad),
									on && lang != "auto" ? toWhisperLang(lang) : "",
									useGpu,
									std::clamp<unsigned>(lookaheadMs, 1, maxLookaheadSec * 1000),
									{},
									{},
									{}});
	});
}

void CastPipeline::translate(std::string translator, std::string modelsDir, std::string lang, std::string sourceTrack,
														 std::string sourceLang) {
	impl->post([translator = std::move(translator), modelsDir = std::move(modelsDir), lang = std::move(lang),
							sourceTrack = std::move(sourceTrack), sourceLang = std::move(sourceLang)](Impl &i) {
		i.translate(translator, modelsDir, lang, sourceTrack, sourceLang);
	});
}

void CastPipeline::addCues(std::string id, std::vector<fermata::subs::Cue> cues) {
	impl->post([id = std::move(id), cues = std::move(cues)](Impl &i) mutable {
		for (auto &c : cues) i.storeCue(id, c.startMs, c.endMs, std::move(c.text));
	});
}

void CastPipeline::setTrackFile(std::string id, std::string uri) {
	if (id.empty()) return;
	impl->post([id = std::move(id), uri = std::move(uri)](Impl &i) mutable {
		std::lock_guard lock(i.cuesMutex);
		i.trackFiles[id] = uri;
		if (!uri.empty()) i.queueLoad(std::move(id), std::move(uri), {});
	});
}

fermata::subs::CueSlice CastPipeline::readCues(const std::string &id, size_t fromIndex,
																							 uint64_t knownGeneration) const {
	std::shared_ptr<fermata::subs::CueStore> store;
	{
		std::lock_guard lock(impl->cuesMutex);
		store = impl->store;
	}
	return store ? store->readFrom(id, fromIndex, knownGeneration) : fermata::subs::CueSlice{};
}

std::string CastPipeline::sidecarVtt(const std::string &primary, const std::string &secondary, bool yellow) const {
	std::shared_ptr<fermata::subs::CueStore> store;
	{
		std::lock_guard lock(impl->cuesMutex);
		store = impl->store;
	}
	const auto track = [&](const std::string &k) {
		return store && !k.empty() ? store->snapshotTrack(k) : std::vector<Cue>();
	};
	return fermata::subs::mergeVtt(track(primary), track(secondary), yellow);
}

void CastPipeline::releaseAsync() { impl->releaseAsync(); }

bool CastPipeline::awaitReleased(std::chrono::milliseconds timeout) { return impl->awaitReleased(timeout); }

} // namespace fermata::cast
