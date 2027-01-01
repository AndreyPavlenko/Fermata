#include "Player.h"
#include "SurfaceBinding.h"
#include "ai/stt/whisper/WhisperTranscriber.h"
#include "ai/translate/Translator.h"
#include "base/Log.h"
#include "base/Runtime.h"
#include "base/Utils.h"
#include "subtitles/SubtitleCues.h"
#include "subtitles/SubtitleOverlay.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <deque>
#include <exception>
#include <functional>
#include <initializer_list>
#include <iterator>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <thread>
#include <type_traits>
#include <utility>
#include <vector>

#ifdef _WIN32
#include <io.h>
#else
#include <fcntl.h>
#include <unistd.h>
#endif
#include <gst/app/gstappsink.h>
#include <gst/gst.h>
#include <gst/gstdebugutils.h>
#include <gst/video/videooverlay.h>

#include "SubCombiner.h"
#include "ai/stt/WhisperElement.h"
#include "subtitles/BurnIn.h"

// fermata_player_debug is defined in Runtime.cpp.
#define GST_CAT_DEFAULT fermata_player_debug

namespace {

#ifdef _WIN32
constexpr const char *VIDEO_SINK = "d3d11videosink";
#else
constexpr const char *VIDEO_SINK = "glimagesink";
#endif

#ifdef __ANDROID__
// Compose renders text subtitles from the CueStore.
constexpr bool NATIVE_TEXT = false;
#else
constexpr bool NATIVE_TEXT = true;
#endif

constexpr int GST_PLAY_FLAG_VIDEO = 1 << 0;
constexpr int GST_PLAY_FLAG_AUDIO = 1 << 1;
constexpr int GST_PLAY_FLAG_TEXT = 1 << 2;
constexpr GstClockTime MIN_MULTIQUEUE_TIME = 3 * GST_SECOND;
// Lookahead queue limit while Whisper is off; zero would mean unlimited.
constexpr GstClockTime IDLE_LOOKAHEAD = GST_SECOND;

// Position pushes while playing: consumers extrapolate in between.
constexpr guint DRIFT_RESYNC_MS = 2000;
constexpr guint STUCK_CHECK_MS = 10'000;
constexpr int64_t NEAR_SEEK_MS = 15'000;

// Scrubbing: the nearest keyframe.
constexpr auto SCRUB_SEEK_FLAGS =
		static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_KEY_UNIT | GST_SEEK_FLAG_SNAP_NEAREST);
// Re-seeks to the current position must not snap back to a keyframe.
constexpr auto ACCURATE_SEEK_FLAGS = static_cast<GstSeekFlags>(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE);

template <typename T> struct GstUnref {
	void operator()(T *value) const {
		if (value) gst_object_unref(value);
	}
};

template <typename T> class GstPtr : public std::unique_ptr<T, GstUnref<T>> {
	using Base = std::unique_ptr<T, GstUnref<T>>;

public:
	using Base::Base;
	using Base::operator=;
	// Implicit raw conversion for GStreamer C calls. Truth tests still pick the
	// inherited explicit operator bool, an exact match.
	operator T *() const { return this->get(); }
	GstPtr &operator=(T *value) {
		this->reset(value);
		return *this;
	}
};

// All-or-nothing element creation: returns true when every element exists,
// otherwise unrefs the ones that were created so the caller can just bail.
bool allCreated(std::initializer_list<GstElement *> elements) {
	if (std::all_of(elements.begin(), elements.end(), [](GstElement *e) { return e != nullptr; })) return true;
	for (GstElement *e : elements)
		if (e) gst_object_unref(e);
	return false;
}

void logVideoElement(const char *role, GstElement *el, const char *padName, const char *detail) {
	GST_INFO("%s: %s (%s)", role, GST_ELEMENT_NAME(el), detail);
	const GstPtr<GstPad> pad{gst_element_get_static_pad(el, padName)};
	if (!pad) {
		GST_INFO("%s: no pad", role);
		return;
	}
	GstCaps *caps = gst_pad_get_current_caps(pad);
	if (!caps) {
		GST_INFO("%s: no negotiated caps", role);
		return;
	}
	gchar *text = gst_caps_to_string(caps);
	GST_INFO("%s caps: %s", role, text);
	g_free(text);
	for (guint i = 0; i < gst_caps_get_size(caps); i++) {
		gchar *featureText = gst_caps_features_to_string(gst_caps_get_features(caps, i));
		GST_INFO("%s features[%u]: %s", role, i, featureText);
		g_free(featureText);
	}
	gst_caps_unref(caps);
}

// Innermost sink of a sink bin (e.g. glimagesinkelement inside glimagesink).
GstElement *leafSink(GstElement *element) {
	if (!GST_IS_BIN(element)) return GST_ELEMENT(gst_object_ref(element));
	GstIterator *it = gst_bin_iterate_sinks(GST_BIN(element));
	GValue item = G_VALUE_INIT;
	GstElement *leaf = gst_iterator_next(it, &item) == GST_ITERATOR_OK ? leafSink(GST_ELEMENT(g_value_get_object(&item)))
																																		 : GST_ELEMENT(gst_object_ref(element));
	g_value_unset(&item);
	gst_iterator_free(it);
	return leaf;
}

// Consumes the iterator. A resync may revisit elements; callers are idempotent.
template <typename F> void forEachElement(GstIterator *it, F &&fn) {
	if (!it) return;
	GValue item = G_VALUE_INIT;
	for (GstIteratorResult r; (r = gst_iterator_next(it, &item)) != GST_ITERATOR_DONE && r != GST_ITERATOR_ERROR;) {
		if (r == GST_ITERATOR_RESYNC) {
			gst_iterator_resync(it);
			continue;
		}
		fn(GST_ELEMENT(g_value_get_object(&item)));
		g_value_reset(&item);
	}
	g_value_unset(&item);
	gst_iterator_free(it);
}

void dropSource(GSource *&s) {
	if (!s) return;
	g_source_destroy(s);
	g_source_unref(s);
	s = nullptr;
}

} // namespace

// Subparse sink probe undoing hlsdemux2's CRLF mangling of WebVTT cues; shared with the downloader.
extern "C" GstPadProbeReturn fermata_join_cue_lines(GstPad *, GstPadProbeInfo *info, gpointer) {
	GstBuffer *buf = GST_PAD_PROBE_INFO_BUFFER(info);
	GstMapInfo map{};
	if (!gst_buffer_map(buf, &map, GST_MAP_READ)) return GST_PAD_PROBE_OK;
	const std::string text = subcues::joinOrphanCueLines({reinterpret_cast<const char *>(map.data), map.size});
	gst_buffer_unmap(buf, &map);
	if (text.empty()) return GST_PAD_PROBE_OK;
	GstBuffer *out = gst_buffer_new_memdup(text.data(), text.size());
	gst_buffer_copy_into(out, buf, GST_BUFFER_COPY_METADATA, 0, -1);
	gst_buffer_unref(buf);
	GST_PAD_PROBE_INFO_DATA(info) = out;
	return GST_PAD_PROBE_OK;
}

// Sets the request headers, name/value pairs, of souphttpsrc: User-Agent and Cookie have their own properties, which
// hlsdemux2/dashdemux2 forward to the playlist and segment requests, unlike extra-headers; shared with the downloader.
void fermata_set_http_headers(GstElement *src, const std::vector<std::string> &headers) {
	if (headers.empty()) return;
	GstStructure *extra = gst_structure_new_empty("extra-headers");
	for (size_t i = 0; i + 1 < headers.size(); i += 2) {
		const char *name = headers[i].c_str();
		if (!*name) continue;
		const char *value = headers[i + 1].c_str();
		if (g_ascii_strcasecmp(name, "User-Agent") == 0) {
			g_object_set(src, "user-agent", value, nullptr);
		} else if (g_ascii_strcasecmp(name, "Cookie") == 0) {
			gchar **cookies = g_strsplit(value, ";", -1);
			size_t n = 0;
			for (gchar **c = cookies; *c; ++c) {
				if (*g_strstrip(*c)) cookies[n++] = *c;
				else g_free(*c);
			}
			cookies[n] = nullptr;
			if (n) g_object_set(src, "cookies", cookies, nullptr); // GStrv property: copied by the setter
			g_strfreev(cookies);
		} else {
			gst_structure_set(extra, name, G_TYPE_STRING, value, nullptr);
		}
	}
	if (gst_structure_n_fields(extra)) g_object_set(src, "extra-headers", extra, nullptr);
	gst_structure_free(extra);
}

// Parses a subtitle file (path or URI) in a pipeline of its own; uridecodebin runs subparse on SRT/VTT/etc. Plain
// text cues sorted by start; none if failed or cancelled. Any thread; shared by the player cores.
std::optional<std::vector<fermata::subs::Cue>> fermata_load_subtitles(const std::string &uri,
																																			const std::vector<std::string> &headers,
																																			const std::atomic<bool> &cancel) {
	constexpr auto STALL_TIMEOUT = std::chrono::seconds(30);
	gchar *fileUri = nullptr;
	if (uri.starts_with('/')) fileUri = g_filename_to_uri(uri.c_str(), nullptr, nullptr);
	else if (uri.starts_with("file:///") && uri.find('%') == std::string::npos)
		fileUri = g_filename_to_uri(uri.c_str() + 7, nullptr, nullptr);
	GstElement *pipeline = gst_pipeline_new(nullptr);
	GstElement *decode = gst_element_factory_make("uridecodebin", nullptr);
	GstElement *sink = gst_element_factory_make("appsink", nullptr);
	if (!allCreated({pipeline, decode, sink})) {
		g_free(fileUri);
		return std::nullopt;
	}
	GstCaps *caps = gst_caps_from_string("text/x-raw; application/x-ssa; application/x-ass");
	g_object_set(decode, "uri", fileUri ? fileUri : uri.c_str(), "caps", caps, nullptr);
	g_object_set(sink, "sync", FALSE, "caps", caps, nullptr);
	gst_caps_unref(caps);
	g_free(fileUri);
	g_signal_connect(decode, "source-setup", G_CALLBACK(+[](GstElement *, GstElement *src, gpointer data) {
										 GstElementFactory *factory = gst_element_get_factory(src);
										 if (factory &&
												 g_str_equal(gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)), "souphttpsrc"))
											 fermata_set_http_headers(src, *static_cast<const std::vector<std::string> *>(data));
									 }),
									 const_cast<std::vector<std::string> *>(&headers));
	// The first subtitle pad wins; others stay unlinked.
	g_signal_connect(decode, "pad-added", G_CALLBACK(+[](GstElement *, GstPad *pad, gpointer data) {
										 GstPad *target = gst_element_get_static_pad(GST_ELEMENT(data), "sink");
										 if (!gst_pad_is_linked(target)) gst_pad_link(pad, target);
										 gst_object_unref(target);
									 }),
									 sink);
	gst_bin_add_many(GST_BIN(pipeline), decode, sink, nullptr);
	GstPad *pad = gst_element_get_static_pad(sink, "sink");
	GstBus *bus = gst_element_get_bus(pipeline);
	std::vector<fermata::subs::Cue> cues;
	bool ok = gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE;
	auto lastActivity = std::chrono::steady_clock::now();
	while (ok && !gst_app_sink_is_eos(GST_APP_SINK(sink))) {
		if (cancel.load()) ok = false;
		else if (GstSample *sample = gst_app_sink_try_pull_sample(GST_APP_SINK(sink), 50 * GST_MSECOND)) {
			lastActivity = std::chrono::steady_clock::now();
			// The pad carries the file's only caps and segment.
			if (GstBuffer *buf = gst_sample_get_buffer(sample)) {
				if (auto cue = padCue(pad, buf); cue && !cue->text.empty())
					cues.push_back({cue->start / GST_MSECOND, cue->end / GST_MSECOND, subcues::plain(cue->text)});
			}
			gst_sample_unref(sample);
		} else if (GstMessage *msg = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR)) {
			GError *err = nullptr;
			gst_message_parse_error(msg, &err, nullptr);
			GST_WARNING("subtitle %s: %s", uri.c_str(), err ? err->message : "error");
			g_clear_error(&err);
			gst_message_unref(msg);
			ok = false;
		} else if (std::chrono::steady_clock::now() - lastActivity > STALL_TIMEOUT) {
			GST_WARNING("subtitle %s: timed out", uri.c_str());
			ok = false;
		}
	}
	gst_element_set_state(pipeline, GST_STATE_NULL);
	gst_object_unref(bus);
	gst_object_unref(pad);
	gst_object_unref(pipeline);
	if (!ok) return std::nullopt;
	std::stable_sort(cues.begin(), cues.end(),
									 [](const fermata::subs::Cue &a, const fermata::subs::Cue &b) { return a.startMs < b.startMs; });
	GST_INFO("subtitle %s: %zu cues", uri.c_str(), cues.size());
	return cues;
}

namespace {

using fermata::policy::BufferingPolicy;
using fermata::policy::ErrorDomain;
using fermata::policy::PlayerError;
using fermata::policy::SeekCoalescer;
using fermata::policy::SeekRequest;

// N of prefix + N (N >= 0), -1 if none.
int indexAfter(const std::string &s, std::string_view prefix) {
	if (!s.starts_with(prefix)) return -1;
	const char *start = s.c_str() + prefix.size();
	char *end = nullptr;
	errno = 0;
	const long n = std::strtol(start, &end, 10);
	return !errno && end != start && !*end && n >= 0 && n <= INT_MAX ? static_cast<int>(n) : -1;
}

// N of an fd://N uri, -1 if none.
int fdOf(const std::string &uri) { return indexAfter(uri, "fd://"); }

// Subtitle track ids, see Player.h.
constexpr const char *GENERATED = "gen";
constexpr std::string_view EMBEDDED = "emb:";
constexpr std::string_view EXTERNAL = "ext:";
constexpr std::string_view TRANSLATED = "tr:";

class OwnedFd {
public:
	OwnedFd() = default;
	explicit OwnedFd(int value) : fd(value) {}
	OwnedFd(OwnedFd &&other) noexcept : fd(std::exchange(other.fd, -1)) {}
	OwnedFd &operator=(OwnedFd &&other) noexcept {
		if (this != &other) {
			if (fd >= 0) close(fd);
			fd = std::exchange(other.fd, -1);
		}
		return *this;
	}
	~OwnedFd() {
		if (fd >= 0) close(fd);
	}
	[[nodiscard]] int get() const { return fd; }

private:
	int fd = -1;
};

} // namespace

// Resource errors of remote media are network errors, retryable unless permanent. Shared by the player cores.
PlayerError fermata_classify_error(const GError *err, const std::string &uri) {
	std::string text = err && err->message && *err->message ? err->message : "GStreamer error";
	if (!err) return {ErrorDomain::Pipeline, 0, false, std::move(text)};
	if (err->domain == GST_RESOURCE_ERROR) {
		const bool remote = uri.find("://") != std::string::npos && !uri.starts_with("file:") && !uri.starts_with("fd:");
		const bool permanent = err->code == GST_RESOURCE_ERROR_NOT_FOUND || err->code == GST_RESOURCE_ERROR_NOT_AUTHORIZED;
		return {remote ? ErrorDomain::Network : ErrorDomain::Source, err->code, remote && !permanent, std::move(text)};
	}
	if (err->domain == GST_STREAM_ERROR) {
		const bool codec = err->code == GST_STREAM_ERROR_CODEC_NOT_FOUND || err->code == GST_STREAM_ERROR_DECODE ||
											 err->code == GST_STREAM_ERROR_ENCODE || err->code == GST_STREAM_ERROR_DECRYPT ||
											 err->code == GST_STREAM_ERROR_DECRYPT_NOKEY;
		return {codec ? ErrorDomain::Codec : ErrorDomain::Source, err->code, false, std::move(text)};
	}
	return {ErrorDomain::Pipeline, err->code, false, std::move(text)};
}

// ---------------------------------------------------------------------------
// Player implementation
// ---------------------------------------------------------------------------

// The actor: every command, bus message and timer runs on the loop thread; fields are actor-only unless noted.
// Streaming threads only touch atomics and the leaf locks (cuesMutex, SurfaceBinding) or post().
struct Player::Impl : std::enable_shared_from_this<Player::Impl> {
	explicit Impl(std::shared_ptr<Callback> cb) : callback(std::move(cb)) {
		fermata::runtime::init();
		// The actor runs without a pipeline too: commands then report initError.
		context = g_main_context_new();
		loop = g_main_loop_new(context, FALSE);
		// Re-armed ~49 days ahead on each dispatch; Stall::onStalled fires it at once.
		stall->wake = g_timeout_source_new(G_MAXUINT);
		g_source_set_callback(
				stall->wake,
				[](gpointer data) -> gboolean {
					static_cast<Impl *>(data)->dispatch([] {});
					return G_SOURCE_CONTINUE;
				},
				this, nullptr);
		g_source_attach(stall->wake, context);
		staticTranslator = std::make_unique<TranslationQueue>(
				[this](const Sentence &s, const std::string &translation, const std::string &tgt) {
					// Same-language cues bypass the queue, so empty is a missing model or a failure
					// unless the source is unknown.
					if (translation.empty() && !s.lang.empty()) return;
					std::string key;
					{
						std::lock_guard<std::mutex> lock(cuesMutex);
						// Else translated before the target changed: as good as empty.
						if (s.lang.empty() || tgt == translateTargetLang) key = translatedKey();
					}
					storeCue(key, s.start, s.end, translation.empty() ? s.text : translation);
				},
				[this](const std::string &src) {
					post([src, gen = translateGen.load()](Impl &i) {
						if (gen == i.translateGen.load() && i.translateSrc.starts_with(EMBEDDED) && !i.translateTargetLang.empty())
							i.cur.translationMissing = src;
					});
				});
		if (GstElement *pb = gst_element_factory_make("playbin3", "fermata-player"))
			playbin = GST_ELEMENT(gst_object_ref_sink(pb));
		if (!playbin) {
			GST_ERROR("Failed to create GStreamer playbin3 element - is the "
								"plugin registered/statically linked?");
			initError = "Failed to create GStreamer playbin";
			return;
		}
		GST_INFO("playbin3 created");
		fermata::runtime::shareGlDisplay(playbin);
		g_object_set(playbin, "flags", GST_PLAY_FLAG_VIDEO | GST_PLAY_FLAG_AUDIO | GST_PLAY_FLAG_TEXT, nullptr);
		// Headless integration tests: no window system, no audio device.
		const char *fakeSinksEnv = g_getenv("FERMATA_TEST_FAKE_SINKS");
		const bool fakeSinks = fakeSinksEnv != nullptr;
		requireWindow = !fakeSinks || std::string_view(fakeSinksEnv) == "window";
		// Permanent: playsink applies a changed video-sink only from NULL. overlaycomposition passes buffers untouched
		// while it draws nothing.
		GstElement *bin = gst_bin_new("fermata-video-sink");
		GstElement *compose = gst_element_factory_make("overlaycomposition", nullptr);
		GstElement *sink = gst_element_factory_make(fakeSinks ? "fakesink" : VIDEO_SINK, nullptr);
		if (!allCreated({bin, compose, sink})) {
			GST_ERROR("Failed to create the video sink (overlaycomposition, %s)", VIDEO_SINK);
			initError = std::string("Failed to create the video sink (overlaycomposition, ") + VIDEO_SINK + ")";
			playbin.reset();
			return;
		}
		gst_bin_add_many(GST_BIN(bin), compose, sink, nullptr);
		gst_element_link(compose, sink);
		if (GstPtr<GstPad> pad{gst_element_get_static_pad(compose, "sink")})
			gst_element_add_pad(bin, gst_ghost_pad_new("sink", pad));
		videoSink = GST_ELEMENT(gst_object_ref_sink(bin));
		if (GstPtr<GstPad> pad{gst_element_get_static_pad(sink, "sink")})
			gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM, &Impl::onVideoCaps, this, nullptr);
		surface = fermata::makeSurfaceBinding(sink);
#ifndef __ANDROID__
		overlay.connect(compose);
#endif
		if (fakeSinks) {
			fakeAudioSink = GST_ELEMENT(gst_object_ref_sink(gst_element_factory_make("fakesink", nullptr)));
			for (GstElement *e : {sink, fakeAudioSink.get()}) g_object_set(e, "sync", TRUE, nullptr);
		}
		g_object_set(playbin, "video-sink", bin, nullptr);
		g_signal_connect(playbin, "deep-element-added", G_CALLBACK(&Impl::onDeepElementAdded), this);
		g_signal_connect(playbin, "deep-element-removed",
										 G_CALLBACK(+[](GstBin *, GstBin *, GstElement *element, gpointer data) {
											 // Same loadGen and adaptiveDemux still holds its reference: the address cannot be reused.
											 auto *impl = static_cast<Impl *>(data);
											 impl->post([element, gen = impl->loadGen.load()](Impl &i) {
												 if (gen == i.loadGen.load() && element == i.adaptiveDemux.get()) i.adaptiveDemux.reset();
											 });
										 }),
										 this);

		forEachElement(
				gst_bin_iterate_all_by_element_factory_name(GST_BIN(playbin.get()), "uridecodebin3"),
				[this](GstElement *e) { g_signal_connect(e, "select-stream", G_CALLBACK(&Impl::onSelectStream), this); });

		// Permanent too: Whisper and the lookahead toggle in place, see applyLookahead.
		if (GstElement *filter = createAudioFilter()) {
			audioFilter = GST_ELEMENT(gst_object_ref_sink(filter));
			fermata_whisper_set_cue_func(whisperElement, &Impl::onWhisperCue, this);
			g_object_set(playbin.get(), "audio-filter", filter, nullptr);
		}

		subCombiner = FERMATA_SUB_COMBINER(gst_object_ref_sink(g_object_new(FERMATA_TYPE_SUB_COMBINER, nullptr)));
		fermata_sub_combiner_set_cue_func(subCombiner, &Impl::onTextBuffer, this);
		g_object_set(playbin.get(), "text-stream-combiner", subCombiner.get(), nullptr);

		bus = gst_element_get_bus(playbin);
		gst_bus_set_sync_handler(
				bus,
				[](GstBus *, GstMessage *msg, gpointer data) -> GstBusSyncReply {
					auto *impl = static_cast<Impl *>(data);
					if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_EOS) impl->eosSeek.store(impl->seekCount.load());
					if (!gst_is_video_overlay_prepare_window_handle_message(msg)) return GST_BUS_PASS;
					LOG_I("prepare-window-handle from %s", GST_MESSAGE_SRC_NAME(msg));
					impl->surface->onPrepareWindowHandle(GST_VIDEO_OVERLAY(GST_MESSAGE_SRC(msg)));
					gst_message_unref(msg);
					return GST_BUS_DROP;
				},
				this, nullptr);
		busWatch = gst_bus_create_watch(bus);
		g_source_set_callback(
				busWatch, reinterpret_cast<GSourceFunc>(G_CALLBACK(+[](GstBus *, GstMessage *msg, gpointer data) -> gboolean {
					auto *impl = static_cast<Impl *>(data);
					impl->dispatch([impl, msg] { impl->onMessage(msg); });
					return G_SOURCE_CONTINUE;
				})),
				this, nullptr);
		g_source_attach(busWatch, context);
	}

	// The last owner: the actor thread once it stopped, or the facade.
	~Impl() {
		// Torn down on the actor unless it never ran: the pipeline must reach NULL anyway.
		if (!released) teardown();
		if (loop) g_main_loop_unref(loop);
		// Drops the tasks still queued; they only own their arguments.
		if (context) g_main_context_unref(context);
	}

	Impl(const Impl &) = delete;
	Impl &operator=(const Impl &) = delete;

	// Registers the stall monitor and shutdown hooks, then starts the actor thread, which owns a reference.
	void start() {
		const std::weak_ptr<Impl> self = weak_from_this();
		registryId =
				fermata::runtime::registerPlayer({[self] {
																						if (const auto s = self.lock()) s->releaseAsync();
																					},
																					[self](std::chrono::milliseconds timeout) {
																						const auto s = self.lock();
																						return !s || s->awaitReleased(timeout);
																					},
																					[st = stall] { return st->busySinceNs.load(std::memory_order_relaxed); },
																					[st = stall](bool stalled) { st->onStalled(stalled); }});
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
		actorStopped.store(true);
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

	// Queues fn(*this) on the actor, never inline, so callbacks may command the player; dropped once released.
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

	// busySinceNs covers the whole dispatch, nested ones included.
	struct Busy {
		Impl &impl;
		explicit Busy(Impl &i) : impl(i) {
			if (!impl.busyDepth++) impl.stall->busySinceNs.store(fermata::runtime::steadyNs(), std::memory_order_relaxed);
		}
		~Busy() {
			if (!--impl.busyDepth) impl.stall->busySinceNs.store(0, std::memory_order_relaxed);
		}
	};

	template <typename F> void dispatch(F &&fn) {
		if (released) return;
		const Busy busy(*this);
		fn();
		markDirty();
	}

	// -- state ---------------------------------------------------------------

	std::shared_ptr<Callback> callback;

	// The stall monitor's only view of the actor: it never owns the Impl or a GStreamer object, so the monitor thread
	// never runs ~Impl.
	struct Stall {
		explicit Stall(std::shared_ptr<Callback> cb) : callback(std::move(cb)) {}

		// Stall monitor thread: never waits for the actor.
		void onStalled(bool value) {
			stalled.store(value);
			{
				std::lock_guard lock(mutex);
				if (!wake) return;								// torn down
				g_source_set_ready_time(wake, 0); // the snapshot carries the flag once the actor runs again
			}
			if (value) {
				const int64_t since = busySinceNs.load(std::memory_order_relaxed);
				GST_WARNING("player actor stalled for %" G_GINT64_FORMAT " ms",
										since ? (fermata::runtime::steadyNs() - since) / 1'000'000 : int64_t{0});
			} else {
				GST_INFO("player actor recovered");
			}
			callback->onStalled(value);
		}

		const std::shared_ptr<Callback> callback;
		std::atomic<int64_t> busySinceNs{0};
		std::atomic<bool> stalled{false};
		std::mutex mutex;				 // wake against teardown
		GSource *wake = nullptr; // owned by the Impl, dropped in teardown
	};
	const std::shared_ptr<Stall> stall = std::make_shared<Stall>(callback);

	// Reported by prepare: the owner cannot receive callbacks during construction.
	std::string initError;

	GMainContext *context = nullptr;
	GMainLoop *loop = nullptr;
	GSource *busWatch = nullptr;
	uint64_t registryId = 0;
	std::atomic<bool> releaseRequested{false};
	std::atomic<bool> actorStopped{false};
	std::mutex finishedMutex; // awaitReleased only
	std::condition_variable finishedCv;
	bool finished = false;
	int busyDepth = 0;
	bool released = false;

	// The working snapshot: epoch, selection, tracks, error and settings are kept here directly;
	// status, position, seek target, buffering and stall are derived when publishing.
	Snapshot cur;
	Snapshot last;					// last pushed
	bool speedZero = false; // setSpeed(0) paused: published as speed 0 until play or a positive speed
	GSource *publishSource = nullptr;
	GSource *driftTimer = nullptr;
	GSource *stuckTimer = nullptr;
	std::optional<int64_t> stuckAt; // consumed() at the last check
	bool positionDirty = false;			// a discontinuity: push even if nothing else changed

	std::string loadedUri;
	// HTTP request name/value pairs of loadedUri, read by streaming threads: written in NULL only.
	std::vector<std::string> headers;
	OwnedFd sourceFd; // duplicate of the fd:// media, closed once the pipeline reached NULL
	int64_t sourceToken = 0;
	bool wantPlaying = false;
	bool ended = false; // EOS: the pipeline is in NULL until play() restarts it
	bool prerolling = false;
	bool pipelinePlaying = false; // playbin settled in PLAYING
	// Prerolls in PAUSED, seeks to deferredSeek and only then plays: no frames from the wrong position (N3).
	bool seekBeforePlay = false;
	// Whisper on or the lookahead raised while running: PAUSED until the lookahead queue filled, see startWarmup.
	bool warmup = false;
	std::atomic<bool> warmupArmed{false}; // the queue's overrun or EOS ends the warm-up
	GSource *warmupTimer = nullptr;
	bool noPreroll = false; // GStreamer-live: never prerolls, so the lookahead raises the latency instead
	GstClockTime liveBaseLatency = GST_CLOCK_TIME_NONE; // before the lookahead raised it; NONE = not raised
	// A window arrived during preroll; restarting then races hlsdemux2's startup.
	bool windowReload = false;
	bool reselect = false; // explicit audio request or restore the stream selection on the next collection (reload)
	bool pickHeld = false; // cur.videoTrack and cur.audioTrack wait for the preroll, see selectStreams
	// The selection of a new stream collection, see onSelectStream: indices as in Selection.
	std::atomic<int> startVideo{0};
	std::atomic<int> startAudio{PlayerSelection::DEFAULT_AUDIO};
	bool pipelineLogged = false;
	int64_t lastPositionMs = 0;
	SeekCoalescer seeks;
	std::atomic<uint32_t> seekCount{0};			 // flushing seeks, counted before the flush unless refused
	std::atomic<uint32_t> eosSeek{0};				 // seekCount when the last EOS was posted
	std::optional<SeekRequest> deferredSeek; // applied once prerolled: a reload's resume position or a user seek
	BufferingPolicy buffering;
	// Bumped by reset(): drops cues streaming threads posted for the previous run.
	std::atomic<uint32_t> loadGen{0};
	// Loaded without a window: audio only, so the video sink never
	// opens a window of its own. attachSurface reloads with video.
	std::atomic<bool> noVideo{false};
	GSource *lookaheadGateTimer = nullptr;
	std::atomic<gulong> lookaheadProbe{0}; // blocking src probe on lookaheadQueueElement
	// Desktop screen text from the CueStore; outlives the pipeline's streaming.
	fermata::subs::SubtitleOverlay overlay;
	GstPtr<GstElement> playbin;
	GstPtr<GstElement> videoSink;			// fermata-video-sink bin: overlaycomposition ! sink
	GstPtr<GstElement> fakeAudioSink; // tests only, see FERMATA_TEST_FAKE_SINKS
	bool requireWindow = true;				// false under FERMATA_TEST_FAKE_SINKS unless set to "window"
	GstPtr<GstElement> adaptiveDemux;
	std::atomic<bool> hls{false};			// hlsdemux2 in the pipeline; read by streaming threads
	std::atomic<guint> hlsBitrate{0}; // pinned variant, 0 = adaptive
	// Bandwidths of the HLS variants, descending and distinct (patch 0015). More than one: cur.videoTracks is
	// "Auto" then them, cur.videoTrack 0 is adaptive and k pins variant k - 1; the media has one video stream.
	std::vector<guint> hlsVariants;
	std::atomic<guint> maxBitrate{0};		 // adaptive variant cap, 0 = none
	std::atomic<guint> maxVideoWidth{0}; // adaptive resolution cap, 0 = none
	std::atomic<guint> maxVideoHeight{0};
	GstPtr<GstBus> bus;

	// Non-null iff videoSink is. Drained whenever playbin reaches NULL.
	std::shared_ptr<fermata::SurfaceBinding> surface;

	// fermata-audio-filter bin: FermataWhisper ! queue (lookahead) ! audioconvert ! scaletempo.
	GstPtr<GstElement> audioFilter;
	FermataWhisper *whisperElement = nullptr;		 // owned by audioFilter
	GstElement *lookaheadQueueElement = nullptr; // owned by audioFilter
	// Zero while transcription is off. Atomic: read on streaming threads.
	std::atomic<GstClockTime> lookahead{0};

	// Every text stream goes through subCombiner, which taps each buffer into the media's CueStore (plain text,
	// any thread, then cuesChanged); only a bitmap track passes through to playsink. overlay shows the slots' text
	// cues active at the video buffer's stream time: slot 0 white at the bottom, 1 yellow above it.
	GstPtr<FermataSubCombiner> subCombiner;
	std::mutex cuesMutex;
	// Written by the actor under cuesMutex; cuesKey is actor-only.
	std::shared_ptr<fermata::subs::CueStore> store;
	std::string cuesKey;
	std::atomic<bool> cuesDirty{false}; // a store change awaits its snapshot
	// Written by the actor under cuesMutex: slotTracks, translate*, externalSubs, trackFiles, subtitleStreams,
	// subtitleStreamIds.
	std::array<std::string, 2> slotTracks;
	bool bitmapSub = false; // slot 0 is an embedded bitmap track, rendered by playsink
	std::string translateSrc = GENERATED;
	std::string translateSrcLang, translateTargetLang;
	std::atomic<uint32_t> translateGen{0}; // bumped by translate() and clearMedia()
	// Serializes staticTranslator push against configure/clear; lock order: translatePushMutex > outMux > {mux,
	// cuesMutex}.
	std::mutex translatePushMutex;
	struct ExternalSub {
		std::string uri;
		std::vector<std::string> headers;
		std::string lang;
		bool loaded = false; // into the store, a broken file as empty
		bool loading = false;
	};
	std::map<std::string, ExternalSub> externalSubs;
	std::map<std::string, std::string> trackFiles; // setTrackFile: id -> file being loaded or loaded into the store

	// External subtitle files load on loaderThread, one at a time.
	struct LoadJob {
		uint32_t gen = 0;
		std::string track; // an external track or one of trackFiles
		std::string uri;
		std::vector<std::string> headers;
	};
	std::mutex loaderMutex;
	std::condition_variable loaderCv;
	std::deque<LoadJob> loadJobs;
	std::atomic<uint32_t> loaderGen{0}; // bumped by clearMedia(): pending and running jobs are stale
	std::atomic<bool> loaderCancel{false};
	bool loaderStop = false;
	std::thread loaderThread;

	// Empty whisperLang follows the audio track.
	std::string whisperLang;
	std::vector<std::string> videoStreams;			// stream labels from collection; cur.videoTracks swaps in HLS variants
	std::vector<SubtitleTrack> subtitleStreams; // embedded; cur.subTracks adds the external ones
	std::vector<std::string> videoStreamIds;
	std::vector<std::string> audioStreamIds;
	std::vector<std::string> subtitleStreamIds;
	bool collected = false; // the stream collection arrived, subtitleStreams are known
	// Demuxers like matroskademux tag streams after posting the collection; relabel on stream-notify::tags.
	GstPtr<GstStreamCollection> streams;
	std::atomic<bool> streamTagsDirty{false};
	// Audio confirmed by STREAMS_SELECTED since the last start, -1 none;
	// cur.audioTrack may already hold a request.
	int playingAudio = -1;

	int subScale = 100; // subtitle font size percent
	fermata::VideoScale videoScale = fermata::VideoScale::BestFit;

	// Translates the tapped embedded track. Reset before the members above go: its worker uses them.
	std::unique_ptr<TranslationQueue> staticTranslator;

	// -- snapshot ------------------------------------------------------------

	void markDirty() {
		if (publishSource || released) return;
		publishSource = g_idle_source_new();
		// Below the commands and bus messages: one push per batch.
		g_source_set_priority(publishSource, G_PRIORITY_DEFAULT_IDLE);
		g_source_set_callback(
				publishSource,
				[](gpointer data) -> gboolean {
					auto *impl = static_cast<Impl *>(data);
					const Busy busy(*impl);
					impl->publish();
					return G_SOURCE_REMOVE;
				},
				this, nullptr);
		g_source_attach(publishSource, context);
	}

	// Wanted playing but held in PAUSED: buffering, the lookahead warm-up or the start seek.
	bool held() const { return buffering.isBufferingPaused() || warmup || seekBeforePlay; }

	std::optional<uint64_t> seekTargetMs() const {
		return deferredSeek ? std::optional(deferredSeek->posMs) : seeks.targetMs();
	}

	void resume() const {
		if (wantPlaying && !held() && !ended && cur.error.empty() && !loadedUri.empty())
			gst_element_set_state(playbin, GST_STATE_PLAYING);
	}

	// Pushes the snapshot unless only the position moved without a discontinuity.
	void publish() {
		dropSource(publishSource);
		if (released) return;
		Snapshot next = cur;
		next.status = fermata::policy::computeStatus(
				!cur.error.empty(), ended, !loadedUri.empty(), wantPlaying, pipelinePlaying,
				buffering.isBufferingPaused() || (warmup && wantPlaying), prerolling || seekBeforePlay);
		next.positionMs = position();
		next.live = buffering.isLive();
		const auto target = seekTargetMs();
		next.seekTargetMs = target ? static_cast<int64_t>(*target) : -1;
		next.bufferingPct = buffering.percent();
		next.cuesVersion = store ? store->version() : 0;
		next.stalled = stall->stalled.load();
		if (speedZero) next.speed = 0.f;
		updateDriftTimer(next.status == fermata::policy::Status::Playing);
		updateStuckTimer();
		const int64_t pos = std::exchange(next.positionMs, last.positionMs);
		const bool same = next == last;
		next.positionMs = pos;
		if (same && !positionDirty) return;
		positionDirty = false;
		callback->onSnapshot(next);
		last = std::move(next);
	}

	// Resyncs the consumers' position extrapolation while playing only.
	void updateDriftTimer(bool playing) {
		if (!playing) {
			dropSource(driftTimer);
			return;
		}
		if (driftTimer) return;
		driftTimer = g_timeout_source_new(DRIFT_RESYNC_MS);
		g_source_set_callback(
				driftTimer,
				[](gpointer data) -> gboolean {
					auto *impl = static_cast<Impl *>(data);
					impl->positionDirty = true;
					impl->markDirty();
					return G_SOURCE_CONTINUE;
				},
				this, nullptr);
		g_source_attach(driftTimer, context);
	}

	// Bytes read and not queued any more: a slow decoder still takes them once the file is read to its end. nullopt if
	// unknown (a pipe) or legitimately resting: the lookahead gate or the warm-up, e.g. loading the model, holds it.
	std::optional<int64_t> consumed() const {
		if (lookaheadProbe.load() || warmup) return std::nullopt;
		// Waits for a read in progress: a blocked one is not a stall.
		int64_t bytes = lseek(sourceFd.get(), 0, SEEK_CUR);
		if (bytes < 0) return std::nullopt;
		forEachElement(gst_bin_iterate_all_by_element_factory_name(GST_BIN(playbin.get()), "multiqueue"),
									 [&bytes](GstElement *mq) {
										 gst_element_foreach_sink_pad(
												 mq,
												 [](GstElement *, GstPad *pad, gpointer data) -> gboolean {
													 guint level = 0;
													 g_object_get(pad, "current-level-bytes", &level, nullptr);
													 *static_cast<int64_t *>(data) -= level;
													 return TRUE;
												 },
												 &bytes);
									 });
		return bytes;
	}

	// A wedged decoder never ends a preroll or a seek. It takes nothing meanwhile, unlike a slow one.
	void updateStuckTimer() {
		if (sourceFd.get() < 0 || !(prerolling || seeks.inFlight())) {
			dropSource(stuckTimer);
			return;
		}
		if (stuckTimer) return;
		stuckAt = consumed();
		stuckTimer = g_timeout_source_new(STUCK_CHECK_MS);
		g_source_set_callback(
				stuckTimer,
				[](gpointer data) -> gboolean {
					auto *impl = static_cast<Impl *>(data);
					impl->dispatch([impl] {
						const auto prev = std::exchange(impl->stuckAt, impl->consumed());
						if (!prev || prev != impl->stuckAt) return;
						GST_ERROR("no preroll or seek end, nothing decoded from %" G_GINT64_FORMAT, static_cast<gint64>(*prev));
						impl->fail({ErrorDomain::Pipeline, 0, false, "Playback stalled"});
					});
					return G_SOURCE_CONTINUE;
				},
				this, nullptr);
		g_source_attach(stuckTimer, context);
	}

	void fail(PlayerError error) {
		position(); // snapshot lastPositionMs before reset() takes the pipeline to NULL
		cur.error = std::move(error);
		wantPlaying = false;
		buffering.setWantPlaying(false);
		windowReload = false;
		reset();
	}

	// Embedded then external subtitle tracks; every track list change bumps tracksVersion.
	void tracksChanged() {
		cur.subTracks = subtitleStreams;
		{
			std::lock_guard lock(cuesMutex);
			for (const auto &[id, sub] : externalSubs) cur.subTracks.push_back({id, sub.lang, true, {}});
		}
		++cur.tracksVersion;
	}

	// -- lifecycle -----------------------------------------------------------

	// The previous media's pipeline is in NULL: its source can go.
	void closeSource() {
		sourceFd = OwnedFd();
		if (const int64_t token = std::exchange(sourceToken, 0)) callback->onSourceClosed(token);
	}

	// The pipeline reaches NULL before the source closes; then the actor stops.
	void teardown() {
		LOG_I("GStreamer pipeline teardown started");
		released = true;
		dropSource(publishSource);
		dropSource(driftTimer);
		dropSource(stuckTimer);
		dropSource(lookaheadGateTimer);
		dropSource(warmupTimer);
		openLookaheadGate();
		if (playbin) {
			// Changes to NULL never return ASYNC, so there is nothing to wait for.
			surface->sinkToNull([this] {
				if (gst_element_set_state(playbin, GST_STATE_NULL) == GST_STATE_CHANGE_FAILURE)
					GST_ERROR_OBJECT(playbin.get(), "Failed stopping pipeline");
			});
		}
		closeSource();
		if (whisperElement) fermata_whisper_set_cue_func(whisperElement, nullptr, nullptr);
		if (subCombiner) fermata_sub_combiner_set_cue_func(subCombiner, nullptr, nullptr);
		staticTranslator.reset();
		{
			std::lock_guard<std::mutex> lock(loaderMutex);
			loaderStop = true;
			loaderCancel.store(true);
		}
		loaderCv.notify_all();
		if (loaderThread.joinable()) loaderThread.join();
		bindCues("");
		if (bus) gst_bus_set_sync_handler(bus, nullptr, nullptr, nullptr);
		if (playbin) g_signal_handlers_disconnect_by_data(playbin, this);
		dropStreams();
		dropSource(busWatch);
		fermata::runtime::unregisterPlayer(registryId);
		{
			std::lock_guard lock(stall->mutex);
			dropSource(stall->wake);
		}
		if (loop) g_main_loop_quit(loop);
		LOG_I("GStreamer pipeline teardown finished");
	}

	// -- setup ---------------------------------------------------------------

	// Paused desktop video shows changed subtitles once a frame is drawn again: an accurate seek to the position.
	// Non-seekable media updates on resume.
	void redrawPaused() {
		if constexpr (NATIVE_TEXT) {
			if (wantPlaying || prerolling || ended || loadedUri.empty() || !cur.error.empty() || !cur.seekable ||
					noVideo.load() || cur.videoTrack < 0)
				return;
			requestSeek(seeks.targetMs().value_or(static_cast<uint64_t>(position())), true);
		}
	}

	// fd:// sources (SAF) keep the file offset of the previous run; rewind so
	// typefind sees the header again. Pipe-backed fds cannot seek (ESPIPE).
	void rewindFd() const {
		if (const int fd = fdOf(loadedUri); fd >= 0) lseek(fd, 0, SEEK_SET);
		else if (loadedUri.starts_with("fd://")) GST_WARNING("invalid fd uri: %s", loadedUri.c_str());
	}

	// Pipeline in NULL with its uri set: prerolls towards the intent.
	void startPipeline() {
		prerolling = true;
		pipelinePlaying = false;
		seekBeforePlay = deferredSeek.has_value();
		startVideo.store(cur.videoTrack);
		startAudio.store(reselect ? cur.audioTrack : PlayerSelection::DEFAULT_AUDIO);
		armLookaheadGate();
		// PAUSED first: going straight to PLAYING hides the NO_PREROLL of live sources.
		GstStateChangeReturn ret = gst_element_set_state(playbin, GST_STATE_PAUSED);
		if (ret == GST_STATE_CHANGE_NO_PREROLL) {
			setLive(true);
			// Live sources preroll in PLAYING only: no ASYNC_DONE follows a paused start.
			if (!wantPlaying) prerolling = false;
			if (std::exchange(seekBeforePlay, false)) deferredSeek.reset();
		}
		if (ret != GST_STATE_CHANGE_FAILURE && wantPlaying && !held())
			ret = gst_element_set_state(playbin, GST_STATE_PLAYING);
		GST_INFO("start: %s, live=%d", gst_element_state_change_return_get_name(ret), noPreroll);
		if (ret == GST_STATE_CHANGE_FAILURE) {
			if (GstMessage *msg = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR)) {
				onMessage(msg);
				gst_message_unref(msg);
			} else {
				fail(cur.error.empty() ? PlayerError{ErrorDomain::Pipeline, 0, false, "Failed to start playback"} : cur.error);
			}
		}
	}

	// Restarts the current media to apply the video filter, resuming position
	// (or [resume] if >= 0), play intent and stream selection.
	void reload(gint64 resume = -1) {
		if (loadedUri.empty() || !cur.error.empty()) return;
		updateDuration();
		gint64 pos = ended || !cur.seekable || cur.durationMs <= 0 ? 0 : position() * GST_MSECOND;
		// A pending seek supersedes the position.
		if (const auto t = seekTargetMs(); t && !ended) pos = static_cast<gint64>(*t) * GST_MSECOND;
		if (resume >= 0) pos = resume;
		GST_INFO("reload at %" GST_TIME_FORMAT " (seekable=%s, duration=%" G_GINT64_FORMAT " ms)", GST_TIME_ARGS(pos),
						 cur.seekable ? "yes" : "no", cur.durationMs);
		if (std::exchange(ended, false)) ++cur.epoch;
		reset();
		applyOutput();
		lastPositionMs = pos / GST_MSECOND;
		if (pos > 0) deferredSeek = SeekRequest{static_cast<uint64_t>(pos / GST_MSECOND), true};
		reselect = true;
		rewindFd();
		startPipeline();
	}

	// Video only: an instant rate change keeps the position; not every source supports it. Otherwise a coalesced
	// flushing seek: scaletempo and audiobasesink ignore instant rate changes (N17).
	bool setRate(float rate) {
		if (cur.audioTracks.empty() && gst_element_seek(playbin, rate, GST_FORMAT_TIME, GST_SEEK_FLAG_INSTANT_RATE_CHANGE,
																										GST_SEEK_TYPE_NONE, 0, GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE))
			return true;
		const bool queued = seeks.inFlight();
		const float prev = std::exchange(cur.speed, rate);
		requestSeek(seeks.targetMs().value_or(static_cast<uint64_t>(position())), true);
		if (queued || seeks.inFlight()) return true;
		cur.speed = prev;
		return false;
	}

	bool seek(gint64 pos, double rate, GstSeekFlags flags) {
		// Before the flush: cues tapped after it are already the new position's.
		staticTranslator->clear();
		++seekCount;
		const bool sent =
				gst_element_send_event(playbin, gst_event_new_seek(rate, GST_FORMAT_TIME, flags, GST_SEEK_TYPE_SET, pos,
																													 GST_SEEK_TYPE_NONE, GST_CLOCK_TIME_NONE));
		if (!sent) --seekCount;
		return sent;
	}

	// Sends the seek; a refused one completes at once so the coalescer drains to the latest target.
	void drainSeek(std::optional<SeekRequest> r) {
		while (r && !seek(static_cast<gint64>(r->posMs) * GST_MSECOND, cur.speed,
											r->accurate ? ACCURATE_SEEK_FLAGS : SCRUB_SEEK_FLAGS))
			r = seeks.onAsyncDone();
	}

	// Coalesced seek: a refused one completes at once, so the target always settles.
	void requestSeek(uint64_t posMs, bool accurate) {
		drainSeek(seeks.request(posMs, accurate));
		positionDirty = true;
	}

	// -- subtitle cues -------------------------------------------------------

	bool isBitmap(const std::string &id) const {
		const int t = indexAfter(id, EMBEDDED);
		return t >= 0 && t < static_cast<int>(subtitleStreams.size()) && !subtitleStreams[t].text;
	}

	// The translation's track id, empty while off. Caller holds cuesMutex or is the actor.
	std::string translatedKey() const {
		return translateTargetLang.empty() ? std::string()
																			 : std::string(TRANSLATED) + translateSrc + ':' + translateTargetLang;
	}

	// Routes the slots: a bitmap track passes through to playsink, the only one rendering it; text tracks the
	// overlay draws from the CueStore (desktop screen).
	void applySubtitles() {
		const int t = indexAfter(slotTracks[0], EMBEDDED);
		const std::string id =
				bitmapSub && t >= 0 && t < static_cast<int>(subtitleStreamIds.size()) ? subtitleStreamIds[t] : std::string();
		fermata_sub_combiner_select(subCombiner, id.c_str());
		const auto key = [this](const std::string &s) { return isBitmap(s) ? std::string() : s; };
		overlay.setTracks(store, key(slotTracks[0]), key(slotTracks[1]));
	}

	// Swaps the media's CueStore; empty key = none. Pipeline in NULL, slots off.
	void bindCues(std::string key) {
		auto &registry = fermata::subs::CueRegistry::instance();
		auto next = key.empty() ? nullptr : registry.acquire(key);
		{
			std::lock_guard<std::mutex> lock(cuesMutex);
			store = std::move(next);
		}
		overlay.setTracks(store, "", "");
		if (!cuesKey.empty()) registry.release(cuesKey);
		cuesKey = std::move(key);
	}

	// Any thread, after a store write: the next snapshot of the actor batch carries the version.
	void cuesChanged() {
		if (!cuesDirty.exchange(true)) post([](Impl &i) { i.cuesDirty.store(false); });
	}

	// Any thread. Appends a plain text cue (ms) to track's store log.
	void storeCue(const std::string &track, uint64_t startMs, uint64_t endMs, std::string text) {
		std::shared_ptr<fermata::subs::CueStore> s;
		{
			std::lock_guard<std::mutex> lock(cuesMutex);
			s = store;
		}
		if (!s || track.empty() || endMs <= startMs) return;
		s->append(track, {startMs, endMs, std::move(text)});
		cuesChanged();
	}

	// Caller holds cuesMutex.
	bool queueLoad(std::string track, std::string uri, std::vector<std::string> reqHeaders) {
		{
			std::lock_guard<std::mutex> lock(loaderMutex);
			loadJobs.push_back({loaderGen.load(), std::move(track), std::move(uri), std::move(reqHeaders)});
			if (!loaderThread.joinable()) {
				try {
					loaderThread = std::thread([this] { loadSubtitles(); });
				} catch (const std::exception &e) {
					loadJobs.pop_back();
					GST_WARNING("Failed to start subtitle loader thread: %s", e.what());
					return false;
				}
			}
		}
		loaderCv.notify_one();
		return true;
	}

	// loaderThread. Results of jobs that went stale meanwhile are dropped.
	void loadSubtitles() {
		for (;;) {
			LoadJob job;
			{
				std::unique_lock<std::mutex> lock(loaderMutex);
				loaderCv.wait(lock, [this] { return loaderStop || !loadJobs.empty(); });
				if (loaderStop) return;
				job = std::move(loadJobs.front());
				loadJobs.pop_front();
				loaderCancel.store(false);
			}
			if (job.gen != loaderGen.load()) continue;
			auto cues = fermata_load_subtitles(job.uri, job.headers, loaderCancel);
			{
				std::lock_guard<std::mutex> lock(cuesMutex);
				if (job.gen != loaderGen.load()) continue;
				if (const auto it = externalSubs.find(job.track); it != externalSubs.end()) {
					if (it->second.uri != job.uri) continue;
					// A broken file stays empty instead of reloading on every selection.
					it->second.loaded = true;
					it->second.loading = false;
				} else if (const auto f = trackFiles.find(job.track); !cues || f == trackFiles.end() || f->second != job.uri) {
					continue;
				}
				// Loaded once: the whole file as one generation.
				if (store) store->replaceTrack(job.track, cues ? std::move(*cues) : std::vector<fermata::subs::Cue>());
			}
			cuesChanged();
		}
	}

	static void onWhisperCue(gpointer data, guint64 startMs, guint64 endMs, const char *original, const char *translation,
													 const char *targetLang) {
		auto *impl = static_cast<Impl *>(data);
		bool shown = false;
		std::string key; // of the generated track's translation
		{
			std::lock_guard<std::mutex> lock(impl->cuesMutex);
			const auto &slots = impl->slotTracks;
			shown = slots[0] == GENERATED || slots[1] == GENERATED;
			if (impl->translateSrc == GENERATED) key = impl->translatedKey();
			if (impl->translateTargetLang != targetLang) translation = ""; // the target changed meanwhile
		}
		// Without a translation (same language, no model yet) the original stands in, unless shown already.
		const char *tr = key.empty() ? nullptr : *translation || shown ? translation : original;
		if (*original) impl->storeCue(GENERATED, startMs, endMs, original);
		if (tr && *tr) impl->storeCue(key, startMs, endMs, tr);
	}

	// Any text stream's buffer, see FermataCueFunc: embedded text tracks are stored whether shown or not.
	static void onTextBuffer(gpointer data, GstBuffer *buffer, GstPad *pad) {
		auto *impl = static_cast<Impl *>(data);
		gchar *sid = gst_pad_get_stream_id(pad);
		if (!sid) return;
		std::string track, key; // key: of the track's translation, if translated
		bool same = false;
		std::string srcLang;
		uint32_t trGen = 0;
		{
			std::lock_guard<std::mutex> lock(impl->cuesMutex);
			const auto &ids = impl->subtitleStreamIds;
			const auto it = std::find(ids.begin(), ids.end(), sid);
			const auto i = it - ids.begin();
			if (it != ids.end() && i < static_cast<std::ptrdiff_t>(impl->subtitleStreams.size()) &&
					impl->subtitleStreams[i].text) {
				track = impl->subtitleStreams[i].id;
				if (impl->translateSrc == track) key = impl->translatedKey();
				srcLang = impl->translateSrcLang;
				same = srcLang == impl->translateTargetLang;
				trGen = impl->translateGen.load();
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
			if (same) {
				impl->storeCue(key, startMs, endMs, text);
			} else {
				std::lock_guard<std::mutex> pushLock(impl->translatePushMutex);
				if (trGen == impl->translateGen.load())
					impl->staticTranslator->push({text, startMs, endMs, std::move(srcLang)});
			}
		}
		impl->storeCue(track, startMs, endMs, std::move(text));
	}

	// Display size of the negotiated video caps, for the letterbox of the subtitles rendered over the view.
	static GstPadProbeReturn onVideoCaps(GstPad *, GstPadProbeInfo *info, gpointer data) {
		GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
		if (GST_EVENT_TYPE(event) != GST_EVENT_CAPS) return GST_PAD_PROBE_OK;
		GstCaps *caps = nullptr;
		gst_event_parse_caps(event, &caps);
		const GstStructure *s = caps && !gst_caps_is_empty(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
		int w = 0, h = 0, parN = 1, parD = 1;
		if (!s || !gst_structure_get_int(s, "width", &w) || !gst_structure_get_int(s, "height", &h))
			return GST_PAD_PROBE_OK;
		if (gst_structure_get_fraction(s, "pixel-aspect-ratio", &parN, &parD) && parN > 0 && parD > 0)
			w = static_cast<int>(int64_t{w} * parN / parD);
		auto *impl = static_cast<Impl *>(data);
		impl->post([w, h, gen = impl->loadGen.load()](Impl &i) {
			if (gen != i.loadGen.load()) return;
			i.cur.videoWidth = w;
			i.cur.videoHeight = h;
			i.surface->setVideoScale(i.videoScale, w, h);
		});
		return GST_PAD_PROBE_OK;
	}

	// Taps the decoded audio inline, before scaletempo: Whisper sees un-stretched audio at any speed. WhisperElement
	// is a passthrough; the lookahead queue after it holds audio so Whisper sees it before it plays.
	GstElement *createAudioFilter() {
		GstElement *bin = gst_bin_new("fermata-audio-filter");
		auto *whisper = GST_ELEMENT(g_object_new(FERMATA_TYPE_WHISPER, nullptr));
		GstElement *queue = gst_element_factory_make("queue", nullptr);
		GstElement *conv = gst_element_factory_make("audioconvert", nullptr);
		GstElement *tempo = gst_element_factory_make("scaletempo", nullptr);
		if (!allCreated({bin, whisper, queue, conv})) {
			if (tempo) gst_object_unref(tempo);
			return nullptr;
		}
		g_object_set(queue, "max-size-time", IDLE_LOOKAHEAD, "max-size-bytes", 0U, "max-size-buffers", 0U, nullptr);
		gst_bin_add_many(GST_BIN(bin), whisper, queue, conv, nullptr);
		if (tempo) gst_bin_add(GST_BIN(bin), tempo);
		else GST_WARNING("scaletempo unavailable; variable speed changes audio pitch");
		if (!gst_element_link_many(whisper, queue, conv, tempo, nullptr)) {
			gst_object_unref(bin);
			return nullptr;
		}
		if (GstPtr<GstPad> pad{gst_element_get_static_pad(whisper, "sink")})
			gst_element_add_pad(bin, gst_ghost_pad_new("sink", pad));
		if (GstPtr<GstPad> pad{gst_element_get_static_pad(tempo ? tempo : conv, "src")})
			gst_element_add_pad(bin, gst_ghost_pad_new("src", pad));
		g_signal_connect(queue, "overrun",
										 G_CALLBACK(+[](GstElement *, gpointer data) { static_cast<Impl *>(data)->onLookaheadFilled(); }),
										 this);
		// Short streams (< lookahead) reach EOS without triggering overrun.
		if (GstPtr<GstPad> sink{gst_element_get_static_pad(queue, "sink")}) {
			gst_pad_add_probe(
					sink, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
					[](GstPad *, GstPadProbeInfo *info, gpointer data) {
						if (GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info)) == GST_EVENT_EOS)
							static_cast<Impl *>(data)->onLookaheadFilled();
						return GST_PAD_PROBE_OK;
					},
					this, nullptr);
		}
		whisperElement = FERMATA_WHISPER(whisper);
		lookaheadQueueElement = queue;
		return bin;
	}

	// Any thread: the lookahead queue is full or got EOS. Overrun repeats while playing with a full queue.
	void onLookaheadFilled() {
		openLookaheadGate();
		if (warmupArmed.load(std::memory_order_relaxed) && warmupArmed.exchange(false))
			post([gen = loadGen.load()](Impl &i) {
				if (gen == i.loadGen.load()) i.endWarmup();
			});
	}

	// Any thread.
	void openLookaheadGate(bool timedOut = false) {
		if (!lookaheadProbe.load(std::memory_order_relaxed)) return;
		const gulong id = lookaheadProbe.exchange(0, std::memory_order_acq_rel);
		if (!id || !lookaheadQueueElement) return;
		fermata_whisper_set_preroll(whisperElement, 0);
		if (GstPtr<GstPad> pad{gst_element_get_static_pad(lookaheadQueueElement, "src")}) gst_pad_remove_probe(pad, id);
		if (timedOut) GST_WARNING("lookahead queue did not fill, starting playback");
	}

	// Pipeline in NULL. Blocks the first audio buffer until the lookahead queue
	// fills (overrun) so preroll and clock start wait for the full lookahead.
	// shortcut: track switch (flush seek) does not re-arm; live streams cannot seek.
	void armLookaheadGate() {
		if (!lookaheadQueueElement) return;
		dropSource(lookaheadGateTimer);
		openLookaheadGate();
		const guint64 gate = lookahead.load();
		fermata_whisper_set_preroll(whisperElement, gate / GST_MSECOND);
		if (!gate) return;
		if (GstPtr<GstPad> pad{gst_element_get_static_pad(lookaheadQueueElement, "src")}) {
			lookaheadProbe.store(gst_pad_add_probe(
															 pad, static_cast<GstPadProbeType>(GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_BLOCK),
															 [](GstPad *, GstPadProbeInfo *, gpointer) { return GST_PAD_PROBE_OK; }, nullptr,
															 nullptr),
													 std::memory_order_release);
		}
		lookaheadGateTimer = g_timeout_source_new((gate + 30 * GST_SECOND) / GST_MSECOND);
		g_source_set_callback(
				lookaheadGateTimer,
				[](gpointer data) -> gboolean {
					auto *impl = static_cast<Impl *>(data);
					if (impl->released || g_source_is_destroyed(g_main_current_source())) return G_SOURCE_REMOVE;
					const Busy busy(*impl);
					impl->openLookaheadGate(true);
					return G_SOURCE_REMOVE;
				},
				this, nullptr);
		g_source_attach(lookaheadGateTimer, context);
	}

	// Whisper on with lookahead next, or off (0), without a reload or a seek. Raising grows every multiqueue first,
	// so the lookahead queue can fill, then the queue, then turns Whisper on; lowering only lowers them.
	void applyLookahead(GstClockTime next) {
		if (!whisperElement) return;
		const GstClockTime prev = lookahead.exchange(next);
		if (next == prev) return;
		if (next > prev) {
			applyMultiqueueLimits();
			if (!noPreroll) startWarmup(next);
		}
		g_object_set(lookaheadQueueElement, "max-size-time", next ? next : IDLE_LOOKAHEAD, nullptr);
		g_object_set(whisperElement, "enabled", static_cast<gboolean>(next != 0), nullptr);
		if (next < prev) applyMultiqueueLimits();
		if (noPreroll) applyLiveLookahead(next);
		else if (next > prev && warmup) {
			// Armed after the queue grew: an overrun of the old limit cannot end it.
			warmupArmed.store(true);
			// A fast refill may have reached the new limit before the notification was armed.
			guint64 level = 0;
			g_object_get(lookaheadQueueElement, "current-level-time", &level, nullptr);
			if (level >= next) endWarmup();
		} else if (!next) {
			openLookaheadGate();
			endWarmup();
		}
	}

	// Non-GStreamer-live, running: PAUSED, reported as Buffering, until the raised lookahead queue fills (overrun)
	// or gets EOS; the timeout is the gate's.
	void startWarmup(GstClockTime delay) {
		// Without audio nothing fills the queue.
		if (loadedUri.empty() || ended || !cur.error.empty() || cur.audioTrack < 0) return;
		warmup = true;
		warmupArmed.store(false);
		gst_element_set_state(playbin, GST_STATE_PAUSED);
		guint64 level = 0;
		g_object_get(lookaheadQueueElement, "current-level-time", &level, nullptr);
		fermata_whisper_set_preroll(whisperElement, (delay - std::min(delay, level)) / GST_MSECOND);
		dropSource(warmupTimer);
		warmupTimer = g_timeout_source_new((delay + 30 * GST_SECOND) / GST_MSECOND);
		g_source_set_callback(
				warmupTimer,
				[](gpointer data) -> gboolean {
					auto *impl = static_cast<Impl *>(data);
					if (impl->released || g_source_is_destroyed(g_main_current_source())) return G_SOURCE_REMOVE;
					impl->dispatch([impl] { impl->endWarmup(true); });
					return G_SOURCE_REMOVE;
				},
				this, nullptr);
		g_source_attach(warmupTimer, context);
	}

	void endWarmup(bool timedOut = false) {
		if (!std::exchange(warmup, false)) return;
		if (timedOut) GST_WARNING("lookahead queue did not fill, resuming playback");
		warmupArmed.store(false);
		fermata_whisper_set_preroll(whisperElement, 0);
		dropSource(warmupTimer);
		resume();
	}

	// GStreamer-live: the lookahead queue holds back delay once and the pipeline latency grows by delay, so the sinks
	// stay in sync behind a single gap of delay.
	void applyLiveLookahead(GstClockTime delay) {
		if (!lookaheadQueueElement) return;
		fermata_whisper_set_preroll(whisperElement, 0);
		g_object_set(lookaheadQueueElement, "min-threshold-time", delay, nullptr);
		auto *pipeline = GST_PIPELINE(playbin.get());
		if (!delay) {
			if (GST_CLOCK_TIME_IS_VALID(std::exchange(liveBaseLatency, GST_CLOCK_TIME_NONE)))
				gst_pipeline_set_latency(pipeline, GST_CLOCK_TIME_NONE);
			return;
		}
		if (!GST_CLOCK_TIME_IS_VALID(liveBaseLatency)) {
			// NONE before the first PLAYING: then the sinks' own latency is below the lookahead anyway.
			liveBaseLatency = gst_pipeline_get_configured_latency(pipeline);
			if (!GST_CLOCK_TIME_IS_VALID(liveBaseLatency)) liveBaseLatency = 0;
		}
		gst_pipeline_set_latency(pipeline, liveBaseLatency + delay);
	}

	// -- output --------------------------------------------------------------

	// Pipeline in NULL: video only with a window.
	void applyOutput() {
		// Headless tests (fake sinks) render video without a window unless set to "window".
		noVideo.store(requireWindow && !surface->hasWindow());
		applySubtitles();
		// Windowless, a text sink lets playsink keep the text chain without video,
		// so the combiner still sees the cues.
		GstElement *text = noVideo ? gst_element_factory_make("fakesink", nullptr) : nullptr;
		if (text) g_object_set(text, "sync", FALSE, "async", FALSE, nullptr);
		g_object_set(playbin, "flags", GST_PLAY_FLAG_AUDIO | GST_PLAY_FLAG_TEXT | (noVideo ? 0 : GST_PLAY_FLAG_VIDEO),
								 "audio-sink", fakeAudioSink.get(), "text-sink", text, nullptr);
	}

	// -- bus / signal handlers -----------------------------------------------

	// Stops the pipeline and drops queued bus messages, so an error from a
	// previous attempt cannot mark the next one as failed.
	void reset() {
		dropSource(stuckTimer);
		dropSource(lookaheadGateTimer);
		openLookaheadGate();
		dropHolds();
		playingAudio = -1; // the restart empties the lookahead queue
		pickHeld = false;
		surface->sinkToNull([this] { gst_element_set_state(playbin, GST_STATE_NULL); });
		dropStreams(); // the next run posts a new collection
		// The configured latency outlives NULL.
		if (std::exchange(noPreroll, false)) applyLiveLookahead(0);
		gst_bus_set_flushing(bus, TRUE);
		gst_bus_set_flushing(bus, FALSE);
		// After the flush: a cue posted during the teardown is stale too.
		loadGen++;
		hls.store(false);
		adaptiveDemux.reset();
		prerolling = pipelinePlaying = false;
		seeks.reset();
		deferredSeek.reset();
		positionDirty = true;
	}

	// The pipeline stops: nothing holds PAUSED any more.
	void dropHolds() {
		warmup = seekBeforePlay = false;
		warmupArmed.store(false);
		dropSource(warmupTimer);
	}

	// Forgets the media: tracks, subtitle selection and cues, duration, error. Pipeline in NULL.
	void clearMedia() {
		staticTranslator->clear();
		hlsBitrate.store(0);
		hlsVariants.clear();
		// Static translation refers to a track of the previous media; generated translation is kept.
		const bool staticTranslation = translateSrc != GENERATED;
		if (staticTranslation) staticTranslator->configure("", "", "");
		{
			std::lock_guard<std::mutex> cues(cuesMutex);
			{
				std::lock_guard<std::mutex> loader(loaderMutex);
				loaderGen++;
				loaderCancel.store(true);
				loadJobs.clear();
			}
			slotTracks = {};
			if (staticTranslation) {
				translateSrc = GENERATED;
				translateSrcLang.clear();
				translateTargetLang.clear();
			}
			translateGen++;
			externalSubs.clear();
			trackFiles.clear();
			subtitleStreams.clear();
			subtitleStreamIds.clear();
		}
		bitmapSub = false;
		cur.subTrack.clear();
		cur.subTrack2.clear();
		videoStreams.clear();
		cur.videoTracks.clear();
		cur.audioTracks.clear();
		cur.videoWidth = cur.videoHeight = 0;
		if (surface) surface->setVideoScale(videoScale, 0, 0);
		videoStreamIds.clear();
		audioStreamIds.clear();
		collected = false;
		cur.videoTrack = cur.audioTrack = 0;
		tracksChanged();
		cur.durationMs = 0;
		cur.seekable = false;
		lastPositionMs = 0;
		cur.error = {};
		cur.subtitleError.clear();
		cur.translationMissing.clear();
		ended = false;
		buffering.reset(false);
	}

	// gstLive: a GStreamer-live pipeline (NO_PREROLL), whose lookahead raises the latency instead of gating.
	void setLive(bool gstLive) {
		if (gstLive && !std::exchange(noPreroll, true)) {
			dropSource(lookaheadGateTimer);
			openLookaheadGate();
			endWarmup();
			applyLiveLookahead(lookahead.load());
		}
		if (buffering.isLive()) return;
		const bool paused = buffering.isBufferingPaused();
		buffering.setLive(true);
		GST_INFO("live source");
		if (paused) resume();
	}

	void updateDuration() {
		if (!playbin || ended) return;
		if (gint64 ns = 0; gst_element_query_duration(playbin, GST_FORMAT_TIME, &ns) && ns > 0)
			cur.durationMs = ns / GST_MSECOND;
		GstQuery *query = gst_query_new_seeking(GST_FORMAT_TIME);
		gboolean seekable = FALSE;
		if (gst_element_query(playbin, query)) gst_query_parse_seeking(query, nullptr, &seekable, nullptr, nullptr);
		gst_query_unref(query);
		cur.seekable = seekable;
	}

	int64_t position() {
		if (gint64 ns = 0; playbin && !ended && gst_element_query_position(playbin, GST_FORMAT_TIME, &ns) && ns >= 0)
			lastPositionMs = ns / GST_MSECOND;
		return lastPositionMs;
	}

	// After EOS the pipeline is in NULL: plays the media again from the start as a new epoch.
	void restart() {
		ended = false;
		++cur.epoch;
		lastPositionMs = 0;
		applyOutput(); // the window may have come or gone since
		reselect = true;
		rewindFd();
		startPipeline();
	}

	void onMessage(GstMessage *msg) {
		switch (GST_MESSAGE_TYPE(msg)) {
		// ERROR and WARNING carry the same payload, only the severity differs.
		case GST_MESSAGE_ERROR:
		case GST_MESSAGE_WARNING: {
			const bool isError = GST_MESSAGE_TYPE(msg) == GST_MESSAGE_ERROR;
			GError *err = nullptr;
			gchar *debug = nullptr;
			if (isError) gst_message_parse_error(msg, &err, &debug);
			else gst_message_parse_warning(msg, &err, &debug);
			const char *source = GST_OBJECT_NAME(GST_MESSAGE_SRC(msg));
			const char *text = err ? err->message : "unknown";
			if (isError) {
				GST_ERROR("GStreamer ERROR from %s: %s (debug: %s)", source, text, debug ? debug : "none");
				if (!loadedUri.empty() && cur.error.empty()) {
					if (g_getenv("GST_DEBUG_DUMP_DOT_DIR"))
						GST_DEBUG_BIN_TO_DOT_FILE_WITH_TS(GST_BIN(playbin.get()), GST_DEBUG_GRAPH_SHOW_ALL, "fermata-player-error");
					fail(fermata_classify_error(err, loadedUri));
				}
			} else {
				GST_WARNING("GStreamer WARNING from %s: %s (debug: %s)", source, text, debug ? debug : "none");
				if (FERMATA_IS_WHISPER(GST_MESSAGE_SRC(msg))) cur.subtitleError = text;
			}
			g_clear_error(&err);
			g_free(debug);
			break;
		}
		case GST_MESSAGE_BUFFERING: {
			gint percent = 0;
			gst_message_parse_buffering(msg, &percent);
			GstBufferingMode mode = GST_BUFFERING_STREAM;
			gst_message_parse_buffering_stats(msg, &mode, nullptr, nullptr, nullptr);
			GST_LOG("buffering: %d%%", percent);
			if (mode == GST_BUFFERING_LIVE) setLive(false);
			if (!cur.error.empty() || ended || loadedUri.empty()) break;
			switch (buffering.onBuffering(percent)) {
			case BufferingPolicy::Action::PauseForBuffering:
				GST_INFO("buffering %d%%: pausing", percent);
				gst_element_set_state(playbin, GST_STATE_PAUSED);
				break;
			case BufferingPolicy::Action::ResumeFromBuffering:
				GST_INFO("buffered: resuming");
				resume();
				break;
			case BufferingPolicy::Action::None:
				break;
			}
			break;
		}
		case GST_MESSAGE_QOS: {
			gboolean live = FALSE;
			GstFormat format = GST_FORMAT_UNDEFINED;
			guint64 processed = 0;
			guint64 dropped = 0;
			gst_message_parse_qos(msg, &live, nullptr, nullptr, nullptr, nullptr);
			gst_message_parse_qos_stats(msg, &format, &processed, &dropped);
			GST_INFO("QoS from %s: live=%s processed=%" G_GUINT64_FORMAT " dropped=%" G_GUINT64_FORMAT " format=%s",
							 GST_OBJECT_NAME(GST_MESSAGE_SRC(msg)), live ? "yes" : "no", processed, dropped,
							 gst_format_get_name(format));
			break;
		}
		case GST_MESSAGE_STATE_CHANGED: {
			if (GST_MESSAGE_SRC(msg) != GST_OBJECT(playbin.get())) break;
			GstState oldState = GST_STATE_NULL, newState = GST_STATE_NULL, pending = GST_STATE_VOID_PENDING;
			gst_message_parse_state_changed(msg, &oldState, &newState, &pending);
			GST_INFO("playbin state changed: %s -> %s (pending %s)", gst_element_state_get_name(oldState),
							 gst_element_state_get_name(newState), gst_element_state_get_name(pending));
			// Flushing seeks pass through PAUSED with PLAYING pending: only settled changes count.
			if (pending != GST_STATE_VOID_PENDING) break;
			pipelinePlaying = newState == GST_STATE_PLAYING;
			positionDirty = true;
			if (pipelinePlaying && !std::exchange(pipelineLogged, true)) {
				if (gst_debug_category_get_threshold(fermata_player_debug) >= GST_LEVEL_INFO) logPipeline();
				if (g_getenv("GST_DEBUG_DUMP_DOT_DIR"))
					GST_DEBUG_BIN_TO_DOT_FILE_WITH_TS(GST_BIN(playbin.get()), GST_DEBUG_GRAPH_SHOW_ALL, "fermata-player-playing");
			}
			break;
		}
		case GST_MESSAGE_ASYNC_DONE: {
			if (loadedUri.empty()) break;
			positionDirty = true;
			dropSource(stuckTimer); // progress: a coalesced seek that follows gets its own time
			if (std::exchange(prerolling, false)) {
				updateDuration();
				GST_INFO("prerolled, duration=%" G_GINT64_FORMAT " ms", cur.durationMs);
				// The window may have gone again since attachSurface flagged it.
				if (std::exchange(windowReload, false) && noVideo.load() && surface->hasWindow() && cur.videoTrack >= 0 &&
						!videoStreamIds.empty()) {
					reload(deferredSeek ? static_cast<gint64>(deferredSeek->posMs) * GST_MSECOND : -1);
					break;
				}
				// A start at or past the end (finished media) plays from 0.
				if (deferredSeek && cur.durationMs > 0 && deferredSeek->posMs >= static_cast<uint64_t>(cur.durationMs)) {
					deferredSeek.reset();
					lastPositionMs = 0;
				}
				if (deferredSeek) {
					const SeekRequest d = *std::exchange(deferredSeek, std::nullopt);
					requestSeek(d.posMs, d.accurate);
					// Its own ASYNC_DONE completes it.
					if (seeks.inFlight()) break;
				} else if (cur.speed != 1.f) {
					// A start from NULL (play after EOS, reload without a resume seek) runs at rate 1.
					GstQuery *query = gst_query_new_segment(GST_FORMAT_TIME);
					gdouble rate = 1;
					if (gst_element_query(playbin, query)) gst_query_parse_segment(query, &rate, nullptr, nullptr, nullptr);
					gst_query_unref(query);
					if (rate != cur.speed && !setRate(cur.speed)) GST_WARNING("Failed to restore playback speed %.2f", cur.speed);
					// A flushing rate seek completes on its own ASYNC_DONE.
					if (seeks.inFlight()) break;
				}
			}
			if (seeks.inFlight()) drainSeek(seeks.onAsyncDone());
			// Prerolled paused at the start position: play from there.
			if (!seeks.inFlight() && std::exchange(seekBeforePlay, false)) resume();
			if (pickHeld) selectStreams(videoStream(), cur.audioTrack);
			break;
		}
		case GST_MESSAGE_DURATION_CHANGED:
			updateDuration();
			break;
		case GST_MESSAGE_EOS: {
			GST_INFO("end of stream");
			if (loadedUri.empty() || prerolling || ended || !cur.error.empty()) break;
			// Posted before the latest seek, which does not remove it from the bus.
			if (eosSeek.load() < seekCount.load()) break;
			// EOS may follow a failed seek on malformed media. Stop playback before
			// reporting so the pipeline releases its playback resources.
			updateDuration();
			ended = true;
			wantPlaying = false;
			buffering.setWantPlaying(false);
			reset();
			if (cur.durationMs > 0) lastPositionMs = cur.durationMs;
			break;
		}
		case GST_MESSAGE_STREAM_COLLECTION: {
			if (loadedUri.empty()) break;
			GST_INFO("stream-collection received");
			applyMultiqueueLimits();
			GstStreamCollection *raw = nullptr;
			gst_message_parse_stream_collection(msg, &raw);
			if (!raw) break;
			dropStreams();
			streams.reset(raw);
			g_signal_connect(raw, "stream-notify::tags",
											 G_CALLBACK(+[](GstStreamCollection *, GstStream *, GParamSpec *, gpointer data) {
												 auto *impl = static_cast<Impl *>(data);
												 // The flag spans collections: refresh whichever is current when the task runs.
												 if (!impl->streamTagsDirty.exchange(true))
													 impl->post([](Impl &i) {
														 i.streamTagsDirty.store(false);
														 if (i.streams) i.updateStreams(i.streams.get());
													 });
											 }),
											 this);
			const bool initial = !collected;
			const int defaultAudio = updateStreams(raw);
			applySubtitles(); // the stream ids are known now
			// After a reload playbin picks defaults; restore the user's choice.
			// For a single input decodebin3 picks the first audio even when a later one is flagged SELECT.
			const bool restore = std::exchange(reselect, false);
			const bool hlsText = hls.load() && !subtitleStreamIds.empty();
			if (restore || (initial && (cur.videoTrack != 0 || defaultAudio > 0 || hlsText))) {
				const int video = videoStream();
				int audio = restore ? cur.audioTrack : defaultAudio;
				if (audio >= 0 && audioStreamIds.empty()) audio = -1;
				cur.audioTrack = audio;
				// The container's default replaces the audio at once, or the first one would be heard.
				const bool ok = selectStreams(video, audio, restore || video != 0);
				GST_INFO("reselect video=%d/%zu audio=%d/%zu: %s", video, videoStreamIds.size(), audio, audioStreamIds.size(),
								 pickHeld ? "held"
								 : ok			? "sent"
													: "FAILED");
			}
			break;
		}
		case GST_MESSAGE_STREAMS_SELECTED: {
			if (loadedUri.empty()) break;
			GST_INFO("streams-selected received");
			applyMultiqueueLimits();
			updateSelectedStreams(msg);
			break;
		}
		case GST_MESSAGE_ELEMENT: {
			const GstStructure *details = gst_message_get_structure(msg);
			if (details && gst_structure_has_name(details, FERMATA_TRANSLATION_MISSING)) {
				if (FERMATA_IS_WHISPER(GST_MESSAGE_SRC(msg)))
					if (const char *src = gst_structure_get_string(details, "src")) cur.translationMissing = src;
			} else if (details && gst_structure_has_name(details, "fermata-hls-variants")) {
				if (hls.load() && !loadedUri.empty()) updateVariants(details);
			} else if (details && gst_structure_has_name(details, "missing-plugin")) {
				gchar *text = gst_structure_to_string(details);
				GST_WARNING("missing plugin from %s: %s", GST_OBJECT_NAME(GST_MESSAGE_SRC(msg)), text);
				g_free(text);
			}
			break;
		}
		case GST_MESSAGE_CLOCK_LOST:
			// The clock provider went away (e.g. audio output switch): PAUSED -> PLAYING selects a new one.
			GST_INFO("clock lost");
			if (wantPlaying && !ended && !prerolling && !held() && cur.error.empty()) {
				gst_element_set_state(playbin, GST_STATE_PAUSED);
				gst_element_set_state(playbin, GST_STATE_PLAYING);
			}
			break;
		case GST_MESSAGE_LATENCY:
			gst_bin_recalculate_latency(GST_BIN(playbin.get()));
			break;
		case GST_MESSAGE_REQUEST_STATE: {
			GstState state = GST_STATE_VOID_PENDING;
			gst_message_parse_request_state(msg, &state);
			GST_INFO("%s requests state %s", GST_MESSAGE_SRC_NAME(msg), gst_element_state_get_name(state));
			if (state == GST_STATE_PLAYING) play();
			else if (state == GST_STATE_PAUSED) pause();
			else if (state == GST_STATE_NULL || state == GST_STATE_READY) stop();
			break;
		}
		default:
			break;
		}
	}

	// Streaming thread, for each new collection, the first one before any pads: 1 selects stream, 0 does not, -1 leaves
	// it to decodebin3. Deselecting a stream of its default selection by select-streams while prerolling can block
	// playsink forever.
	static gint onSelectStream(GstElement *, GstStreamCollection *collection, GstStream *stream, gpointer data) {
		const auto *impl = static_cast<Impl *>(data);
		int video = impl->startVideo.load(), audio = impl->startAudio.load();
		const auto type = gst_stream_get_stream_type(stream);
		// The adaptive demuxer selects by itself.
		if (impl->hls.load() || (video == 0 && audio == PlayerSelection::DEFAULT_AUDIO) ||
				!(type & (GST_STREAM_TYPE_VIDEO | GST_STREAM_TYPE_AUDIO)))
			return -1;
		int videos = 0, audios = 0, defaultAudio = -1, index = 0;
		for (guint i = 0, n = gst_stream_collection_get_size(collection); i < n; i++) {
			GstStream *s = gst_stream_collection_get_stream(collection, i);
			const auto t = gst_stream_get_stream_type(s);
			if (s == stream) index = t & GST_STREAM_TYPE_VIDEO ? videos : audios;
			if (t & GST_STREAM_TYPE_VIDEO) ++videos;
			else if (t & GST_STREAM_TYPE_AUDIO) {
				if (defaultAudio < 0 && gst_stream_get_stream_flags(s) & GST_STREAM_FLAG_SELECT) defaultAudio = audios;
				++audios;
			}
		}
		if (impl->noVideo.load()) video = -1;
		if (audio == PlayerSelection::DEFAULT_AUDIO) audio = std::max(defaultAudio, 0);
		// Out of range or nothing left to play: refused by selectStreams too.
		if (video >= videos || audio >= audios || (video < 0 && audio < 0)) return -1;
		return index == (type & GST_STREAM_TYPE_VIDEO ? video : audio);
	}

	static void onDeepElementAdded(GstBin *, GstBin *, GstElement *element, gpointer user_data) {
		auto *impl = static_cast<Impl *>(user_data);
		GstElementFactory *factory = gst_element_get_factory(element);
		if (const char *rawType = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : nullptr) {
			const std::string_view type(rawType);
			if (type == "subparse") {
				// Only HLS subtitles go through hlsdemux2's CRLF mangling.
				if (impl->hls.load()) {
					if (GstPad *pad = gst_element_get_static_pad(element, "sink")) {
						gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, fermata_join_cue_lines, nullptr, nullptr);
						gst_object_unref(pad);
					}
				}
			} else if (type == "multiqueue") {
				limitMultiqueue(element, impl->queueTime());
			} else if (type == "souphttpsrc") {
				fermata_set_http_headers(element, impl->headers);
			} else if (type == "hlsdemux2" || type == "dashdemux2") {
				// Unpinned, start at the highest allowed variant instead of the first listed; ABR may drop later.
				if (type == "hlsdemux2") impl->hls.store(true);
				impl->limitVariants(element);
				impl->post([demux = GstPtr<GstElement>(GST_ELEMENT(gst_object_ref(element))),
										gen = impl->loadGen.load()](Impl &i) mutable {
					if (gen != i.loadGen.load()) return;
					i.adaptiveDemux = std::move(demux);
					i.applyBitrate(); // pinned or capped meanwhile
				});
			}
		}
		// visqueue must retain enough audio for generated subtitle latency;
		// otherwise decodebin3's multiqueue can starve the video branch.
		if (const char *name = GST_OBJECT_NAME(element); name && g_str_has_prefix(name, "visqueue")) {
			g_object_set(element, "max-size-time", impl->queueTime(), "max-size-bytes", 0U, "max-size-buffers", 0U, nullptr);
		}
	}

	// Any thread. The pinned variant (HLS), else up to the cap; unpinned, starts at the highest allowed.
	void limitVariants(GstElement *demux) const {
		const auto set = [demux](const char *name, auto v) {
			if (g_object_class_find_property(G_OBJECT_GET_CLASS(demux), name)) g_object_set(demux, name, v, nullptr);
		};
		const bool isHls = hls.load();
		const guint pin = isHls ? hlsBitrate.load() : 0;
		const guint cap = maxBitrate.load();
		const guint max = pin ? pin : cap;
		set("start-bitrate", max ? max : G_MAXUINT);
		if (isHls) {
			set("single-video-codec", TRUE);
			set("min-bitrate", pin);
		}
		set("max-bitrate", max);
		set("max-video-width", pin ? 0 : maxVideoWidth.load());
		set("max-video-height", pin ? 0 : maxVideoHeight.load());
	}

	void applyBitrate() {
		if (adaptiveDemux) limitVariants(adaptiveDemux);
	}

	bool hasVariants() const { return hlsVariants.size() > 1; }

	// cur.videoTrack as an index into videoStreamIds.
	int videoStream() const {
		if (videoStreamIds.empty()) return -1;
		return hasVariants() ? std::min(cur.videoTrack, 0) : cur.videoTrack;
	}

	// Pins the variant picked by cur.videoTrack; adaptive (up to the cap) otherwise.
	void pinVariant() {
		const int k = hasVariants() ? cur.videoTrack : 0;
		hlsBitrate.store(k > 0 ? hlsVariants[k - 1] : 0);
		applyBitrate();
	}

	// Lists the variants of patch 0015's message; same bandwidth cannot be pinned apart, so one per bandwidth.
	// Re-applies the pick, which may predate them (prepare).
	void updateVariants(const GstStructure *details) {
		const GValue *list = gst_structure_get_value(details, "variants");
		if (!list || !GST_VALUE_HOLDS_LIST(list)) return;
		std::vector<std::pair<guint, int>> found; // bandwidth, height
		for (guint i = 0, n = gst_value_list_get_size(list); i < n; i++) {
			const GValue *v = gst_value_list_get_value(list, i);
			if (!GST_VALUE_HOLDS_STRUCTURE(v)) continue;
			const GstStructure *s = gst_value_get_structure(v);
			int bandwidth = 0, height = 0;
			if (!gst_structure_get_int(s, "bandwidth", &bandwidth) || bandwidth <= 0) continue;
			gst_structure_get_int(s, "height", &height);
			found.emplace_back(bandwidth, height);
		}
		std::ranges::sort(found, std::greater{});
		found.erase(std::ranges::unique(found, {}, &std::pair<guint, int>::first).begin(), found.end());
		std::vector<guint> bandwidths;
		std::vector<std::string> labels{"Auto"};
		for (const auto &[bandwidth, height] : found) {
			bandwidths.push_back(bandwidth);
			const guint tenths = (bandwidth + 50'000) / 100'000;
			std::string mbps = std::to_string(tenths / 10) + "." + std::to_string(tenths % 10) + " Mbps";
			labels.push_back(height > 0 ? std::to_string(height) + "p (" + mbps + ")" : std::move(mbps));
		}
		// A reload posts them again.
		if (bandwidths == hlsVariants) return;
		const bool hadVariants = hasVariants();
		hlsVariants = std::move(bandwidths);
		GST_INFO("%zu HLS variants", hlsVariants.size());
		if (!hasVariants()) {
			if (!hadVariants) return;
			cur.videoTracks = videoStreams;
			if (cur.videoTrack >= static_cast<int>(videoStreamIds.size())) cur.videoTrack = videoStreamIds.empty() ? -1 : 0;
			tracksChanged();
			pinVariant();
			return;
		}
		cur.videoTracks = std::move(labels);
		if (cur.videoTrack > static_cast<int>(hlsVariants.size())) cur.videoTrack = 0;
		tracksChanged();
		pinVariant();
	}

	GstClockTime queueTime() const {
		// shortcut: multiqueue holds compressed video for the whole lookahead, so
		// 100 Mbit/s 4K at 30 s is about 375 MB. Accepted: the user picks the slider.
		return lookahead + MIN_MULTIQUEUE_TIME;
	}

	// use-interleave sizes queues from observed interleave instead of
	// max-size-time, eventually starving audio after prolonged playback.
	static void limitMultiqueue(GstElement *mq, GstClockTime time) {
		if (g_object_class_find_property(G_OBJECT_GET_CLASS(mq), "sync-by-running-time"))
			g_object_set(mq, "sync-by-running-time", FALSE, nullptr);
		if (g_object_class_find_property(G_OBJECT_GET_CLASS(mq), "use-interleave"))
			g_object_set(mq, "use-interleave", FALSE, nullptr);
		g_object_set(mq, "max-size-time", time, "max-size-bytes", 0U, "max-size-buffers", 0U, nullptr);
	}

	void applyMultiqueueLimits() {
		forEachElement(gst_bin_iterate_all_by_element_factory_name(GST_BIN(playbin.get()), "multiqueue"),
									 [time = queueTime()](GstElement *mq) { limitMultiqueue(mq, time); });
	}

	void logPipeline() {
		GstElement *sink = nullptr;
		g_object_get(playbin, "video-sink", &sink, nullptr);
		if (sink) {
			GstElement *leaf = leafSink(sink);
			logVideoElement("video sink", leaf, "sink", GST_ELEMENT_NAME(sink));
			gst_object_unref(leaf);
			gst_object_unref(sink);
		}
		forEachElement(gst_bin_iterate_recurse(GST_BIN(playbin.get())), [](GstElement *e) {
			GstElementFactory *factory = gst_element_get_factory(e);
			if (!fermata::runtime::isVideoDecoder(factory)) return;
			logVideoElement("video decoder", e, "src", gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)));
		});
	}

	// -- transcription -------------------------------------------------------

	// model empty => disable transcription (element goes into passthrough). Never reloads, see applyLookahead.
	void configureTranscription(const std::string &model, const std::string &vad, const std::string &lang, bool useGpu,
															guint lookaheadMs) {
		if (!whisperElement) {
			if (!model.empty()) GST_WARNING("Ignoring transcription request on lean player");
			return;
		}
		const bool failed = !std::exchange(cur.subtitleError, {}).empty();
		if (model.empty()) {
			applyLookahead(0);
			return;
		}
		const GstClockTime next = std::clamp<GstClockTime>(lookaheadMs, 1, maxLookaheadSec * 1000) * GST_MSECOND;
		g_object_set(whisperElement, "model-path", model.c_str(), "vad-model-path", vad.c_str(), "use-gpu",
								 static_cast<gboolean>(useGpu), "lookahead-ms", static_cast<guint>(next / GST_MSECOND), nullptr);
		whisperLang = lang == "auto" ? "" : toWhisperLang(lang);
		applyLanguage();
		// The same model is loaded again only once toggled.
		if (failed && lookahead.load()) g_object_set(whisperElement, "enabled", FALSE, "enabled", TRUE, nullptr);
		applyLookahead(next);
	}

	// Explicit language, or the audio track's while auto.
	void applyLanguage() {
		std::string code = whisperLang;
		if (code.empty() && cur.audioTrack >= 0 && cur.audioTrack < static_cast<int>(cur.audioTracks.size()))
			code = toWhisperLang(cur.audioTracks[cur.audioTrack].lang);
		g_object_set(whisperElement, "language", code.empty() ? "auto" : code.c_str(), nullptr);
	}

	// -- streams -------------------------------------------------------------

	void dropStreams() {
		if (streams) g_signal_handlers_disconnect_by_data(streams, this);
		streams.reset();
	}

	int updateStreams(GstStreamCollection *collection) {
		int defaultAudio = -1;
		std::vector<Track> audio;
		std::vector<SubtitleTrack> subtitles;
		std::vector<std::string> videoIds;
		std::vector<std::string> videos;
		std::vector<std::string> audioIds;
		std::vector<std::string> subtitleIds;
		const bool isHls = hls.load();

		guint count = gst_stream_collection_get_size(collection);
		for (guint i = 0; i < count; i++) {
			GstStream *stream = gst_stream_collection_get_stream(collection, i);
			GstStreamType type = gst_stream_get_stream_type(stream);
			GstTagList *tags = gst_stream_get_tags(stream);
			const char *sid = gst_stream_get_stream_id(stream);
			gchar *lang = nullptr;
			gchar *codec = nullptr;
			gchar *title = nullptr;
			if (tags) {
				if (!gst_tag_list_get_string(tags, GST_TAG_LANGUAGE_CODE, &lang) && isHls)
					gst_tag_list_get_string(tags, GST_TAG_LANGUAGE_NAME, &lang);
				if (isHls && type & GST_STREAM_TYPE_TEXT) {
					gchar *str = gst_tag_list_to_string(tags);
					g_printerr("%s %s\n", sid, str);
					g_free(str);
				}
				gst_tag_list_get_string(tags, GST_TAG_AUDIO_CODEC, &codec);
				gst_tag_list_get_string(tags, GST_TAG_TITLE, &title);
				gst_tag_list_unref(tags);
			}

			if (type & GST_STREAM_TYPE_VIDEO) {
				videoIds.emplace_back(sid ? sid : "");
				GstCaps *caps = gst_stream_get_caps(stream);
				int width = 0, height = 0;
				if (caps && !gst_caps_is_empty(caps) && !gst_caps_is_any(caps)) {
					const GstStructure *structure = gst_caps_get_structure(caps, 0);
					gst_structure_get_int(structure, "width", &width);
					gst_structure_get_int(structure, "height", &height);
				}
				if (caps) gst_caps_unref(caps);
				videos.emplace_back(width > 0 && height > 0 ? std::to_string(width) + "x" + std::to_string(height)
																										: "Stream " + std::to_string(videos.size() + 1));
			} else if (type & GST_STREAM_TYPE_AUDIO) {
				if (defaultAudio < 0 && (gst_stream_get_stream_flags(stream) & GST_STREAM_FLAG_SELECT))
					defaultAudio = static_cast<int>(audio.size());
				std::string name = title ? title : "";
				if (isHls && sid) name = hlsRenditionName(sid, "/audio-", lang ? lang : "");
				audio.push_back({lang && *lang ? lang : "Audio", codec && *codec ? codec : "", std::move(name)});
				audioIds.emplace_back(sid ? sid : "");
			} else if (type & GST_STREAM_TYPE_TEXT) {
				GstCaps *caps = gst_stream_get_caps(stream);
				// Demuxers like hlsdemux2 announce subtitle streams with unknown or container
				// caps before parsing, so only known bitmap formats are treated as non-text.
				const char *name = caps && !gst_caps_is_empty(caps) && !gst_caps_is_any(caps)
															 ? gst_structure_get_name(gst_caps_get_structure(caps, 0))
															 : nullptr;
				const bool text = !name || (!g_str_has_prefix(name, "subpicture/") && !g_str_has_prefix(name, "video/"));
				if (caps) gst_caps_unref(caps);
				std::string trackName = title ? title : "";
				if (trackName.empty() && isHls && sid) trackName = hlsRenditionName(sid, "/text-", lang ? lang : "");
				subtitles.push_back({std::string(EMBEDDED) + std::to_string(subtitles.size()),
														 lang && *lang		 ? lang
														 : title && *title ? title
																							 : "Subtitle",
														 text, std::move(trackName)});
				subtitleIds.emplace_back(sid ? sid : "");
			}
			g_free(lang);
			g_free(codec);
			g_free(title);
		}
		if (defaultAudio < 0 && !audio.empty()) defaultAudio = 0;
		// Tag updates (e.g. VBR bitrate) mostly leave the tracks as they are.
		if (collected && audio == cur.audioTracks && audioIds == audioStreamIds && videos == videoStreams &&
				videoIds == videoStreamIds && subtitles == subtitleStreams && subtitleIds == subtitleStreamIds)
			return defaultAudio;
		cur.audioTracks = std::move(audio);
		{
			std::lock_guard<std::mutex> lock(cuesMutex);
			subtitleStreams = std::move(subtitles);
			subtitleStreamIds = std::move(subtitleIds);
		}
		collected = true;
		bitmapSub = isBitmap(slotTracks[0]);
		videoStreamIds = std::move(videoIds);
		videoStreams = std::move(videos);
		if (!hasVariants()) cur.videoTracks = videoStreams;
		audioStreamIds = std::move(audioIds);
		tracksChanged();
		// A late language tag relabels the playing track.
		if (whisperElement && lookahead.load()) applyLanguage();
		// Which of them actually plays arrives with STREAMS_SELECTED.
		return defaultAudio;
	}

	// The container's "default" flag is not what playbin ends up playing, so the
	// language hint must follow the stream that was really selected.
	void updateSelectedStreams(GstMessage *msg) {
		guint count = gst_message_streams_selected_get_size(msg);
		std::string selectedId;
		std::string selectedVideoId;
		for (guint i = 0; i < count; i++) {
			GstStream *stream = gst_message_streams_selected_get_stream(msg, i);
			if (!stream) continue;
			const GstStreamType type = gst_stream_get_stream_type(stream);
			if (const char *sid = gst_stream_get_stream_id(stream)) {
				if (type & GST_STREAM_TYPE_AUDIO) selectedId = sid;
				if (type & GST_STREAM_TYPE_VIDEO) selectedVideoId = sid;
			}
			gst_object_unref(stream);
		}
		// Streams without an id cannot be told apart; never match them.
		const auto indexOf = [](const std::vector<std::string> &ids, const std::string &id) {
			const auto it = id.empty() ? ids.end() : std::find(ids.begin(), ids.end(), id);
			return it == ids.end() ? -1 : static_cast<int>(it - ids.begin());
		};
		const int video = indexOf(videoStreamIds, selectedVideoId), audio = indexOf(audioStreamIds, selectedId);
		// Keep a held pick unless this is it.
		if (pickHeld) pickHeld = audio != cur.audioTrack || (!noVideo.load() && video != videoStream());
		if (!pickHeld) {
			// Windowless playback drops video only until a surface attaches: keep the pick.
			if (!noVideo.load()) {
				// A playing variant stream keeps the pick.
				cur.videoTrack = hasVariants() && video >= 0 ? std::max(cur.videoTrack, 0) : video;
			} else if (videoStreamIds.empty()) {
				cur.videoTrack = -1;
			} else if (!hasVariants() && cur.videoTrack >= static_cast<int>(videoStreamIds.size())) {
				cur.videoTrack = 0;
			}
			cur.audioTrack = audio;
		}
		// Not the old cur.audioTrack: setAudioStream already stored the request there.
		const int prevAudio = std::exchange(playingAudio, audio);
		GST_INFO("selected audio %d (%s), was %d", audio, selectedId.c_str(), prevAudio);
		if (audio < 0) endWarmup();
		if (!whisperElement || !lookahead.load()) return;
		applyLanguage();
		// The lookahead queue still holds the old track; flush it by seeking (fails on live sources).
		if (prevAudio >= 0 && audio >= 0 && audio != prevAudio) {
			gint64 pos = 0;
			if (gst_element_query_position(playbin, GST_FORMAT_TIME, &pos) && pos >= 0) {
				const bool queued = seeks.inFlight();
				requestSeek(seeks.targetMs().value_or(static_cast<uint64_t>(pos / GST_MSECOND)), true);
				if (!queued && !seeks.inFlight()) GST_DEBUG("Cannot flush audio after stream selection");
			}
		}
	}

	// select-streams replaces the whole selection, so every text stream is
	// listed too: subCombiner picks from all of them.
	// audio == -1 keeps audio deselected (e.g. nothing was selected before).
	// hold: while prerolling or seeking it waits for ASYNC_DONE, deselecting a stream then can block playsink forever.
	bool selectStreams(int video, int audio, bool hold = true) {
		pickHeld = false;
		if (video < -1 || video >= static_cast<int>(videoStreamIds.size())) return false;
		if (audio < -1 || audio >= static_cast<int>(audioStreamIds.size())) return false;
		std::vector<std::string> streams;
		const auto appendStreamId = [&streams](const std::vector<std::string> &ids, int index) {
			if (index >= 0 && index < static_cast<int>(ids.size()) && !ids[index].empty()) streams.push_back(ids[index]);
		};
		appendStreamId(videoStreamIds, noVideo.load() ? -1 : video);
		appendStreamId(audioStreamIds, audio);
		if (streams.empty()) return false;
		// The adaptive demuxer switches by itself.
		if (hold && !adaptiveDemux && (prerolling || seeks.inFlight())) return pickHeld = true;
		// shortcut: every text stream is selected so subCombiner can pick any;
		// cost: unused subtitle tracks are parsed too. Upgrade: select only the
		// routed ids and re-send on subtitle changes.
		std::copy_if(subtitleStreamIds.begin(), subtitleStreamIds.end(), std::back_inserter(streams),
								 [](const std::string &id) { return !id.empty(); });

		GList *ids = nullptr;
		for (const auto &stream : streams) ids = g_list_prepend(ids, g_strdup(stream.c_str()));
		ids = g_list_reverse(ids);
		// playbin3 forwards to the last collection's poster: decodebin3 reposts the demuxer's and, until it exposes
		// pads, drops the event it leaves to upstream (returning TRUE). The adaptive demuxer selects by itself.
		auto *target = adaptiveDemux ? adaptiveDemux.get() : playbin.get();
		if (video < 0 && !videoStreamIds.empty()) surface->suspend();
		const bool sent = gst_element_send_event(target, gst_event_new_select_streams(ids));
		g_list_free_full(ids, g_free);
		if (!sent) GST_WARNING("select-streams event rejected (video=%d audio=%d)", video, audio);
		return sent;
	}

	// -- commands ------------------------------------------------------------

	void prepare(std::string uri, std::vector<std::string> nextHeaders, int64_t token, OwnedFd fd, int64_t startMs,
							 std::string nextCuesKey, Selection selection) {
		++cur.epoch;
		wantPlaying = true;
		cur.speed = 1.f;
		speedZero = false;
		// The previous media reaches NULL before its source closes and the next one opens.
		if (playbin) reset();
		closeSource();
		sourceFd = std::move(fd);
		sourceToken = token;
		clearMedia();
		// Without a media identity: fd:// numbers are reused, never shared.
		static std::atomic<uint64_t> fdKeys{0};
		if (nextCuesKey.empty()) nextCuesKey = uri.starts_with("fd://") ? "fd#" + std::to_string(++fdKeys) : uri;
		bindCues(std::move(nextCuesKey));
		if (!playbin) {
			GST_ERROR("prepare() without a playbin (ctor failed earlier): %s", uri.c_str());
			cur.error = {ErrorDomain::Pipeline, 0, false, initError};
			return;
		}
		cur.videoTrack = selection.videoTrack;
		cur.audioTrack = selection.audioTrack == PlayerSelection::DEFAULT_AUDIO ? 0 : selection.audioTrack;
		selectSubtitles(std::move(selection.subPrimary), std::move(selection.subSecondary));
		applySubtitles();
		loadedUri = sourceFd.get() >= 0 ? "fd://" + std::to_string(sourceFd.get()) : std::move(uri);
		cur.uri = loadedUri;
		// No streaming thread reads them in NULL.
		headers = std::move(nextHeaders);
		// Prerolled paused at startMs, then played: never from 0 first (N3).
		if (startMs > 0) {
			deferredSeek = SeekRequest{static_cast<uint64_t>(startMs), true};
			lastPositionMs = startMs;
		}
		GST_INFO("load: uri=%s window=%d", loadedUri.c_str(), surface->hasWindow());
		pipelineLogged = false;
		// The stream collection applies a non-default initial selection.
		reselect = selection.audioTrack != PlayerSelection::DEFAULT_AUDIO;
		buffering.setWantPlaying(wantPlaying);
		applyOutput();
		g_object_set(playbin, "uri", loadedUri.c_str(), nullptr);
		startPipeline();
	}

	void play() {
		if (!playbin || loadedUri.empty() || !cur.error.empty()) return;
		speedZero = false; // plays at cur.speed, the pipeline's rate
		wantPlaying = true;
		buffering.setWantPlaying(true);
		if (ended) restart();
		else resume();
	}

	void pause() {
		wantPlaying = false;
		buffering.setWantPlaying(false);
		if (playbin && !loadedUri.empty() && !ended && cur.error.empty()) gst_element_set_state(playbin, GST_STATE_PAUSED);
	}

	void stop() {
		++cur.epoch;
		wantPlaying = false;
		speedZero = false;
		if (playbin) reset();
		closeSource();
		clearMedia();
		bindCues("");
		loadedUri.clear();
		cur.uri.clear();
		headers.clear();
	}

	void seekTo(uint64_t posMs, bool accurate) {
		// Pushed even if refused: the owner's optimistic target must settle.
		positionDirty = true;
		if (!playbin || loadedUri.empty() || !cur.error.empty()) return;
		// The keyframe nearest to a close target, e.g. of a 10 s step, may lie behind the position or on its other side.
		const auto from = static_cast<int64_t>(seekTargetMs().value_or(static_cast<uint64_t>(position())));
		accurate = accurate || std::abs(static_cast<int64_t>(posMs) - from) <= NEAR_SEEK_MS;
		if (ended) {
			// Prerolls paused at the target: a new epoch.
			deferredSeek = SeekRequest{posMs, accurate};
			restart();
		} else if (prerolling) {
			deferredSeek = SeekRequest{posMs, accurate};
		} else {
			requestSeek(posMs, accurate);
		}
		lastPositionMs = static_cast<int64_t>(posMs);
	}

	void setSpeed(float speed) {
		if (std::isnan(speed) || speed < 0 || speed > 5) return;
		speedZero = speed == 0;
		if (speedZero) {
			pause();
			return;
		}
		if (!playbin) return;
		// Not started, the next start applies it, see ASYNC_DONE.
		if (loadedUri.empty() || ended || !cur.error.empty() || prerolling || setRate(speed)) cur.speed = speed;
		positionDirty = true;
	}

	void setVideoStream(int index) {
		const bool variants = hasVariants();
		if (!playbin || loadedUri.empty() || index < -1) return;
		if (variants ? index > static_cast<int>(hlsVariants.size())
								 : collected && index >= static_cast<int>(videoStreamIds.size()))
			return;
		if (index == -1 && collected && audioStreamIds.empty()) return;
		const int prev = cur.videoTrack;
		cur.videoTrack = index;
		startVideo.store(index);
		if (variants) pinVariant();
		// Selected by the first stream collection.
		if (!collected) {
			if (index >= 0 && noVideo.load() && surface->hasWindow()) windowReload = true;
			return;
		}
		// Re-adding a deselected video stream stalls playbin; restart the pipeline
		// at the current position, reload() reselects the streams.
		if (index >= 0 && prev < 0) {
			if (!noVideo.load() || surface->hasWindow()) reload();
		} else if (!noVideo.load() && (!variants || index < 0)) {
			selectStreams(index, cur.audioTrack);
		}
	}

	void setAudioStream(int index) {
		if (!playbin || loadedUri.empty() || index < -1) return;
		if (collected && (index >= static_cast<int>(audioStreamIds.size()) || (index == -1 && videoStreamIds.empty())))
			return;
		// Requested before STREAMS_SELECTED confirms it: a reload may come first.
		cur.audioTrack = index;
		startAudio.store(index);
		if (collected) selectStreams(videoStream(), index);
		else reselect = true; // by the first stream collection
	}

	// Validates and stores the slots. Embedded tracks are checked once known (the stream collection reapplies the
	// selection), external ones may be added later.
	void selectSubtitles(std::string primary, std::string secondary) {
		std::array<std::string, 2> slots{std::move(primary), std::move(secondary)};
		const int n = collected ? static_cast<int>(subtitleStreams.size()) : INT_MAX;
		for (std::string &t : slots) {
			const int e = indexAfter(t, EMBEDDED);
			if (t != GENERATED && !t.starts_with(EXTERNAL) && !t.starts_with(TRANSLATED) && (e < 0 || e >= n)) t.clear();
		}
		// Bitmaps only playsink renders, alone.
		if (slots[0].empty() || slots[1] == slots[0] || isBitmap(slots[0]) || isBitmap(slots[1])) slots[1].clear();
		bitmapSub = isBitmap(slots[0]);
		{
			std::lock_guard<std::mutex> cues(cuesMutex);
			slotTracks = slots;
			for (const std::string &t : slots)
				if (auto it = externalSubs.find(t); it != externalSubs.end() && !it->second.loaded && !it->second.loading)
					it->second.loading = queueLoad(t, it->second.uri, it->second.headers);
		}
		cur.subTrack = slotTracks[0];
		cur.subTrack2 = slotTracks[1];
	}

	void setSubtitleStreams(std::string primary, std::string secondary) {
		if (!playbin) return;
		selectSubtitles(std::move(primary), std::move(secondary));
		// Whisper runs while the generated track or its translation is shown.
		const std::string genTr = std::string(TRANSLATED) + GENERATED + ':';
		if (std::ranges::none_of(slotTracks, [&](const std::string &t) { return t == GENERATED || t.starts_with(genTr); }))
			applyLookahead(0);
		applySubtitles();
		redrawPaused();
	}

	void addSubtitleStream(std::string id, std::string uri, std::vector<std::string> reqHeaders, std::string lang) {
		if (!id.starts_with(EXTERNAL)) return;
		{
			std::lock_guard<std::mutex> lock(cuesMutex);
			if (const auto it = externalSubs.find(id); it != externalSubs.end() && it->second.uri != uri && store)
				store->clearTrack(id);
			const bool selected = slotTracks[0] == id || slotTracks[1] == id;
			const bool loading = selected && queueLoad(id, uri, reqHeaders);
			externalSubs[std::move(id)] = {std::move(uri), std::move(reqHeaders), std::move(lang), false, loading};
		}
		tracksChanged();
	}

	void translate(const std::string &translator, const std::string &modelsDir, const std::string &lang,
								 const std::string &sourceTrack, const std::string &sourceLang) {
		cur.translationMissing.clear();
		const bool generated = sourceTrack == GENERATED;
		const bool embedded = sourceTrack.starts_with(EMBEDDED);
		if (whisperElement)
			fermata_whisper_set_translation(whisperElement, translator.c_str(), modelsDir.c_str(),
																			generated ? lang.c_str() : "");
		// Same-language cues bypass the queue, see storeCue.
		const bool queue = embedded && !lang.empty() && lang != sourceLang;
		{
			std::lock_guard<std::mutex> pushLock(translatePushMutex);
			// Before the source changes: a batch in flight belongs to the previous one's track.
			staticTranslator->configure(queue ? translator : "", queue ? modelsDir : "", queue ? lang : "");
			staticTranslator->clear();
			std::lock_guard<std::mutex> cues(cuesMutex);
			translateSrc = sourceTrack;
			translateSrcLang = sourceLang;
			// External sources are fed by addCues and setTrackFile; every pair has its own track.
			translateTargetLang = lang;
			translateGen++;
		}
		if (!playbin) return;
		if (!generated && slotTracks[0] != GENERATED && slotTracks[1] != GENERATED) applyLookahead(0);
		if (slotTracks[0].starts_with(TRANSLATED) || slotTracks[1].starts_with(TRANSLATED)) redrawPaused();
	}

	void setTrackFile(std::string id, std::string uri) {
		if (id.empty()) return;
		std::lock_guard<std::mutex> lock(cuesMutex);
		trackFiles[id] = uri;
		if (!uri.empty()) queueLoad(std::move(id), std::move(uri), {});
	}

	void setSubtitleScale(int scale) {
		if (!playbin) return;
		overlay.setScale(scale);
		if (std::exchange(subScale, scale) != scale) redrawPaused();
	}

	void setVideoScale(int scale) {
		if (!surface) return;
		videoScale = fermata::videoScaleFromInt(scale);
		surface->setVideoScale(videoScale, cur.videoWidth, cur.videoHeight);
	}
};

// ---------------------------------------------------------------------------
// Player facade: commands are queued on the actor; surface calls run on the caller's thread.
// ---------------------------------------------------------------------------

Player::Player(std::shared_ptr<Callback> callback) : impl(std::make_shared<Impl>(std::move(callback))) {
	impl->start();
}

Player::~Player() { impl->releaseAsync(); }

void Player::prepare(std::string uri, std::vector<std::string> headers, int64_t sourceToken, int64_t startMs,
										 std::string cuesKey, Selection selection) {
	OwnedFd fd;
#ifndef _WIN32
	// The pipeline reads its own duplicate, closed after NULL, so the owner may close N once the token is reported.
	if (const int n = fdOf(uri); n >= 0) {
		fd = OwnedFd(fcntl(n, F_DUPFD_CLOEXEC, 0));
		if (fd.get() < 0) GST_WARNING("fd %d: dup failed (%s), reading it directly", n, g_strerror(errno));
	}
#endif
	impl->post([uri = std::move(uri), headers = std::move(headers), sourceToken, fd = std::move(fd), startMs,
							cuesKey = std::move(cuesKey), selection = std::move(selection)](Impl &i) mutable {
		i.prepare(std::move(uri), std::move(headers), sourceToken, std::move(fd), startMs, std::move(cuesKey),
							std::move(selection));
	});
}

void Player::play() {
	impl->post([](Impl &i) { i.play(); });
}

void Player::pause() {
	impl->post([](Impl &i) { i.pause(); });
}

void Player::stop() {
	impl->post([](Impl &i) { i.stop(); });
}

void Player::seekTo(uint64_t posMs, bool accurate) {
	impl->post([=](Impl &i) { i.seekTo(posMs, accurate); });
}

void Player::setAudioDelay(int64_t delayNs) {
	impl->post([=](Impl &i) {
		if (!i.playbin) return;
		g_object_set(i.playbin, "av-offset", static_cast<gint64>(delayNs), nullptr);
		i.cur.audioDelayMs = delayNs / 1'000'000;
	});
}

void Player::setSpeed(float speed) {
	impl->post([=](Impl &i) { i.setSpeed(speed); });
}

void Player::setVolume(float volume) {
	impl->post([=](Impl &i) {
		if (!i.playbin) return;
		g_object_set(i.playbin, "volume", static_cast<double>(volume), nullptr);
		i.cur.volume = volume;
	});
}

void Player::setVideoStream(int index) {
	impl->post([=](Impl &i) { i.setVideoStream(index); });
}

void Player::setMaxBitrate(uint32_t bps) {
	impl->post([=](Impl &i) {
		i.maxBitrate.store(bps);
		i.applyBitrate();
	});
}

void Player::setMaxVideoSize(uint32_t width, uint32_t height) {
	impl->post([=](Impl &i) {
		i.maxVideoWidth.store(std::max(width, height));
		i.maxVideoHeight.store(std::min(width, height));
		i.applyBitrate();
	});
}

void Player::setAudioStream(int index) {
	impl->post([=](Impl &i) { i.setAudioStream(index); });
}

void Player::setSubtitleStreams(std::string primary, std::string secondary) {
	impl->post([primary = std::move(primary), secondary = std::move(secondary)](Impl &i) mutable {
		i.setSubtitleStreams(std::move(primary), std::move(secondary));
	});
}

void Player::setSubtitleScale(int scale) {
	impl->post([=](Impl &i) { i.setSubtitleScale(scale); });
}

void Player::setVideoScale(int scale) {
	impl->post([=](Impl &i) { i.setVideoScale(scale); });
}

void Player::addSubtitleStream(std::string id, std::string uri, std::vector<std::string> headers, std::string lang) {
	impl->post([id = std::move(id), uri = std::move(uri), headers = std::move(headers),
							lang = std::move(lang)](Impl &i) mutable {
		i.addSubtitleStream(std::move(id), std::move(uri), std::move(headers), std::move(lang));
	});
}

// modelPath empty disables transcription (element becomes passthrough).
void Player::transcribe(std::string modelPath, std::string vadModelPath, std::string lang, bool useGpu,
												guint lookaheadMs) {
	impl->post([=, model = std::move(modelPath), vad = std::move(vadModelPath), lang = std::move(lang)](Impl &i) {
		i.configureTranscription(model, vad, lang, useGpu, lookaheadMs);
	});
}

void Player::translate(std::string translator, std::string modelsDir, std::string lang, std::string sourceTrack,
											 std::string sourceLang) {
	impl->post([translator = std::move(translator), modelsDir = std::move(modelsDir), lang = std::move(lang),
							sourceTrack = std::move(sourceTrack), sourceLang = std::move(sourceLang)](Impl &i) {
		i.translate(translator, modelsDir, lang, sourceTrack, sourceLang);
	});
}

// Queued: they belong to the media opened before.
void Player::addCues(std::string id, std::vector<fermata::subs::Cue> cues) {
	impl->post([id = std::move(id), cues = std::move(cues)](Impl &i) mutable {
		if (!i.store || id.empty()) return;
		for (auto &c : cues)
			if (c.endMs > c.startMs) i.store->append(id, std::move(c));
	});
}

fermata::subs::CueSlice Player::readCues(const std::string &id, size_t fromIndex, uint64_t knownGeneration) const {
	std::shared_ptr<fermata::subs::CueStore> store;
	{
		std::lock_guard<std::mutex> lock(impl->cuesMutex);
		store = impl->store;
	}
	return store ? store->readFrom(id, fromIndex, knownGeneration) : fermata::subs::CueSlice{};
}

void Player::setTrackFile(std::string id, std::string uri) {
	impl->post(
			[id = std::move(id), uri = std::move(uri)](Impl &i) mutable { i.setTrackFile(std::move(id), std::move(uri)); });
}

void Player::attachSurface(uintptr_t handle) {
	if (!impl->surface) return;
	GST_INFO("attachSurface: %" G_GUINTPTR_FORMAT, handle);
	impl->surface->attach(handle);
	if (!handle) return;
	// Nothing redraws by itself while paused, or between frames of a low-framerate stream.
	if (!impl->noVideo.load()) {
		impl->surface->expose();
		return;
	}
	// Audio only: reload with video on the actor.
	impl->post([](Impl &i) {
		if (!i.noVideo.load() || !i.surface->hasWindow() || i.loadedUri.empty() || !i.cur.error.empty() ||
				i.cur.videoTrack < 0)
			return;
		if (i.prerolling || i.ended) i.windowReload = true;
		else i.reload();
	});
}

bool Player::detachSurface(uintptr_t expectedHandle, uintptr_t fallbackHandle, int64_t timeoutMs) {
	return !impl->surface || impl->surface->detach(expectedHandle, fallbackHandle, timeoutMs);
}

void Player::exposeSurface() {
	if (impl->surface && !impl->noVideo.load()) impl->surface->expose();
}

void Player::sync() {
	struct Barrier {
		std::mutex mutex;
		std::condition_variable cv;
		bool open = false;
	};
	const auto barrier = std::make_shared<Barrier>();
	// Opens once the task is gone: run, or dropped with its source.
	std::shared_ptr<void> guard(nullptr, [barrier](void *) {
		{
			std::lock_guard lock(barrier->mutex);
			barrier->open = true;
		}
		barrier->cv.notify_all();
	});
	impl->post([guard = std::move(guard)](Impl &i) {
		if (i.publishSource) i.publish();
	});
	std::unique_lock lock(barrier->mutex);
	while (!barrier->cv.wait_for(lock, std::chrono::milliseconds(50), [&] { return barrier->open; }))
		if (impl->actorStopped.load()) return;
}

void Player::releaseAsync() { impl->releaseAsync(); }

bool Player::awaitReleased(std::chrono::milliseconds timeout) { return impl->awaitReleased(timeout); }
