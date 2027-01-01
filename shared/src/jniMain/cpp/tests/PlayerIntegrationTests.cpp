// Player against the real GStreamer build of depends/, headless: fakevideosink/fakeaudiosink (FERMATA_TEST_FAKE_SINKS),
// no Whisper model, translator or JNI (stubbed below). The fixture is generated into /tmp/kilo.

#include "TestHarness.h"
#include "ai/stt/TranscriberFactory.h"
#include "ai/stt/WhisperElement.h"
#include "ai/translate/Translator.h"
#include "base/Log.h"
#include "cast/CastPipeline.h"
#include "player/Player.h"
#include "subtitles/SubtitleOverlay.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <glib/gstdio.h>
#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/gst.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <functional>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

using namespace std::chrono_literals;
using fermata::policy::Status;

// -- stubs of the platform, logging, Whisper and translation ----------------------------------------------------------

extern "C" void fermata_platform_init_gstreamer() {
	g_unsetenv("GST_PLUGIN_PATH");
	g_unsetenv("GST_PLUGIN_PATH_1_0");
	g_setenv("GST_PLUGIN_SYSTEM_PATH_1_0", FERMATA_GST_PLUGIN_DIR, TRUE);
	g_setenv("GST_REGISTRY_1_0", "/tmp/kilo/fermata-integration-registry.bin", TRUE);
	g_setenv("GST_REGISTRY_FORK", "no", TRUE);
	gst_init(nullptr, nullptr);
}

namespace fermata::fs {
void registerElements() {}
} // namespace fermata::fs

namespace fermata::log {
bool enabled(Level) { return false; }
void write(Level, const char *, int, const char *, const char *) {}
void print(Level, const char *, int, const char *, ...) {}
} // namespace fermata::log

std::string toWhisperLang(std::string_view tag) { return std::string(tag); }

namespace {
std::atomic<int> asrBuilt{0}, asrReleased{0};
struct StubTranscriber final : Transcriber<> {
	StubTranscriber(size_t chunk, bool everyPass) : Transcriber(chunk), everyPass(everyPass) {}
	const bool everyPass; // a cue per pass, else the opening one only
	bool first = true;
	~StubTranscriber() override {
		stop();
		++asrReleased;
	}
	size_t process(RingBuffer<Sentence> &out, RingBuffer<float> &samples, size_t start, bool) override {
		const auto [begin, end] = samples.flatten(true);
		if (everyPass) {
			// Slower than a file is read.
			std::this_thread::sleep_for(std::chrono::milliseconds(150));
			Sentence cue{"cue", start, start + static_cast<size_t>(end - begin) / 16};
			out.write(&cue);
		} else if (std::exchange(first, false)) {
			std::this_thread::sleep_for(std::chrono::milliseconds(300));
			Sentence cue{"opening", start, start + 1000};
			out.write(&cue);
		}
		return 0;
	}
};
} // namespace

std::unique_ptr<Transcriber<>> createTranscriber(const char *model, const char *, const char *, bool, size_t chunk,
																								 size_t, bool) {
	if (!std::string_view(model).starts_with("/stub/")) throw std::runtime_error("no ASR in the integration tests");
	if (std::string_view(model) == "/stub/load") std::this_thread::sleep_for(25s);
	++asrBuilt;
	return std::make_unique<StubTranscriber>(chunk, std::string_view(model) == "/stub/every");
}

TranslationQueue::TranslationQueue(Output o, Missing m) : output(std::move(o)), missing(std::move(m)) {}
TranslationQueue::~TranslationQueue() = default;
void TranslationQueue::configure(const std::string &, const std::string &, const std::string &l) {
	std::lock_guard lock(mux);
	lang = l;
}
void TranslationQueue::push(Sentence s, unsigned) {
	std::unique_lock lock(mux);
	const std::string tgt = lang;
	lock.unlock();
	output(s, "translated", tgt);
}
void TranslationQueue::setProducer(unsigned) {}
void TranslationQueue::clear() {}

// -- NULL transitions of the players' playbin, through a tracer hook --------------------------------------------------

static std::atomic<int> nullTransitions{0}, pauses{0}, plays{0};

struct NullTracer {
	GstTracer parent;
};
struct NullTracerClass {
	GstTracerClass parent;
};

static void onStateChanged(GObject *, GstClockTime, GstElement *element, GstStateChange change, GstStateChangeReturn) {
	if (!g_str_equal(GST_OBJECT_NAME(element), "fermata-player")) return;
	if (change == GST_STATE_CHANGE_READY_TO_NULL) ++nullTransitions;
	else if (change == GST_STATE_CHANGE_PLAYING_TO_PAUSED) ++pauses;
	else if (change == GST_STATE_CHANGE_PAUSED_TO_PLAYING) ++plays;
}

// Delay of each buffer to a video decoder, in 10 ms; negative: held until changed, as by a wedged decoder.
static std::atomic<int> decodeDelay{0};

static void onPush(GObject *, GstClockTime, GstPad *pad, GstBuffer *) {
	if (!decodeDelay.load(std::memory_order_relaxed)) return;
	GstPad *peer = gst_pad_get_peer(pad);
	GstElement *element = peer ? gst_pad_get_parent_element(peer) : nullptr;
	const char *klass = element ? gst_element_get_metadata(element, GST_ELEMENT_METADATA_KLASS) : nullptr;
	if (klass && std::strstr(klass, "Decoder/Video"))
		for (int i = 0; decodeDelay < 0 || i < decodeDelay; i++) std::this_thread::sleep_for(10ms);
	if (element) gst_object_unref(element);
	if (peer) gst_object_unref(peer);
}

G_DEFINE_TYPE(NullTracer, null_tracer, GST_TYPE_TRACER)
static void null_tracer_class_init(NullTracerClass *) {}
static void null_tracer_init(NullTracer *self) {
	gst_tracing_register_hook(GST_TRACER(self), "pad-push-pre", G_CALLBACK(onPush));
	gst_tracing_register_hook(GST_TRACER(self), "element-change-state-post", G_CALLBACK(onStateChanged));
}

namespace {

constexpr int64_t DURATION_MS = 8000;
const std::string DIR = "/tmp/kilo/fermata-integration";
const std::string MEDIA = DIR + "/av.mkv";
const std::string SRT = DIR + "/subs.srt";
const std::string URI = "file://" + MEDIA;
const std::string HLS = DIR + "/hls";
const std::string OGG = DIR + "/audio.ogg";
constexpr int64_t LONG_MS = 40000;
// Beyond hlsdemux2's 30 s buffering: fragments still load once a variant is pinned.
constexpr int64_t HLS_DURATION_MS = 40000;
#define VIDEO_SRC "appsrc name=v format=time caps=video/x-raw,format=I420,width=160,height=120,framerate=10/1"

struct Sample {
	const char *name = nullptr;
	guint8 fill = 0;
	gsize size = 1600 * 2; // 100 ms of 16 kHz mono S16LE audio
};

// Runs desc to EOS, fed with durationMs of raw video by appsrc "v" and audio or text by the appsrcs named in
// samples (with their sample fill), tagging the appsrcs named in tags; appsrc, the build has no test sources.
bool render(const std::string &desc, int64_t durationMs, std::initializer_list<Sample> samples,
						std::initializer_list<std::pair<const char *, const char *>> tags = {}) {
	GError *error = nullptr;
	GstElement *pipeline = gst_parse_launch(desc.c_str(), &error);
	if (!pipeline || error) {
		std::fprintf(stderr, "fixture: %s\n", error ? error->message : "?");
		g_clear_error(&error);
		if (pipeline) gst_object_unref(pipeline);
		return false;
	}
	gst_element_set_state(pipeline, GST_STATE_PLAYING);
	for (const auto &[name, tag] : tags) {
		GstElement *src = gst_bin_get_by_name(GST_BIN(pipeline), name);
		gst_element_send_event(src, gst_event_new_tag(gst_tag_list_new_from_string(tag)));
		gst_object_unref(src);
	}
	const auto push = [pipeline](const char *name, gsize size, guint8 fill, GstClockTime pts, GstClockTime duration) {
		GstElement *src = gst_bin_get_by_name(GST_BIN(pipeline), name);
		GstBuffer *buffer = gst_buffer_new_allocate(nullptr, size, nullptr);
		gst_buffer_memset(buffer, 0, fill, size);
		GST_BUFFER_PTS(buffer) = pts;
		GST_BUFFER_DURATION(buffer) = duration;
		GstFlowReturn ret = GST_FLOW_OK;
		g_signal_emit_by_name(src, "push-buffer", buffer, &ret);
		gst_buffer_unref(buffer);
		gst_object_unref(src);
	};
	constexpr GstClockTime frame = 100 * GST_MSECOND;
	for (GstClockTime t = 0; t < durationMs * GST_MSECOND; t += frame) {
		push("v", 160 * 120 * 3 / 2, static_cast<guint8>(t / frame * 3), t, frame);
		for (const auto &s : samples) push(s.name, s.size, s.fill, t, frame);
	}
	const auto end = [pipeline](const char *name) {
		GstElement *src = gst_bin_get_by_name(GST_BIN(pipeline), name);
		GstFlowReturn ret = GST_FLOW_OK;
		g_signal_emit_by_name(src, "end-of-stream", &ret);
		gst_object_unref(src);
	};
	end("v");
	for (const auto &s : samples) end(s.name);
	GstBus *bus = gst_element_get_bus(pipeline);
	GstMessage *msg = gst_bus_timed_pop_filtered(bus, 30 * GST_SECOND,
																							 static_cast<GstMessageType>(GST_MESSAGE_EOS | GST_MESSAGE_ERROR));
	const bool eos = msg && GST_MESSAGE_TYPE(msg) == GST_MESSAGE_EOS;
	if (msg && !eos) {
		gst_message_parse_error(msg, &error, nullptr);
		std::fprintf(stderr, "fixture: %s\n", error->message);
		g_clear_error(&error);
	}
	if (msg) gst_message_unref(msg);
	gst_object_unref(bus);
	gst_element_set_state(pipeline, GST_STATE_NULL);
	gst_object_unref(pipeline);
	return eos;
}

// One raw video and two raw audio streams (a0, a1), so no decoder is needed.
bool makeMkv(const std::string &path, std::initializer_list<std::pair<const char *, const char *>> tags = {}) {
	if (g_file_test(path.c_str(), G_FILE_TEST_EXISTS)) return true;
	g_mkdir_with_parents(DIR.c_str(), 0755);
	const std::string tmp = path + ".tmp";
	return render("matroskamux name=mux ! filesink location=" + tmp +
										" " VIDEO_SRC
										" ! queue ! mux.video_0 appsrc name=a0 format=time caps=audio/x-raw,format=S16LE,rate=16000,"
										"channels=1,layout=interleaved ! queue ! mux.audio_0 appsrc name=a1 format=time"
										" caps=audio/x-raw,format=S16LE,rate=16000,channels=1,layout=interleaved ! queue ! mux.audio_1",
								DURATION_MS, {{"a0", 0x10}, {"a1", 0x20}}, tags) &&
				 std::rename(tmp.c_str(), path.c_str()) == 0;
}

bool makeFixture() {
	return makeMkv(MEDIA) && g_file_set_contents(SRT.c_str(),
																							 "1\n00:00:00,000 --> 00:00:04,000\nFirst line\n\n"
																							 "2\n00:00:04,000 --> 00:00:08,000\nSecond line\n",
																							 -1, nullptr);
}

// Ogg Vorbis of LONG_MS with pages of about 4 s.
bool makeOggFixture() {
	return g_file_test(OGG.c_str(), G_FILE_TEST_EXISTS) ||
				 (render(VIDEO_SRC " ! fakesink sync=false appsrc name=a format=time caps=audio/x-raw,format=S16LE,rate=16000,"
													 "channels=1,layout=interleaved ! audioconvert ! vorbisenc ! oggmux max-delay=4000000000"
													 " max-page-delay=4000000000 ! filesink location=" +
										 OGG + ".tmp",
								 LONG_MS, {{"a", 0x10}}) &&
					std::rename((OGG + ".tmp").c_str(), OGG.c_str()) == 0);
}

// Subtitles, Opus and H.264 of LONG_MS with one keyframe, at 0.
bool makeKeyframeFixture(const std::string &path, const std::string &mux) {
	return g_file_test(path.c_str(), G_FILE_TEST_EXISTS) ||
				 (render(mux + " name=mux ! filesink location=" + path +
										 ".tmp " VIDEO_SRC
										 " ! openh264enc gop-size=100000 scene-change-detection=false ! h264parse ! queue ! "
										 "mux.video_0 appsrc name=a format=time caps=audio/x-raw,format=S16LE,rate=16000,channels=1,"
										 "layout=interleaved ! opusenc ! queue ! mux.audio_0 appsrc name=sub format=time"
										 " caps=text/x-raw,format=utf8 ! queue ! mux.subtitle_0",
								 LONG_MS, {{"a", 0x10}, {"sub", 'A', 1}}) &&
					std::rename((path + ".tmp").c_str(), path.c_str()) == 0);
}

// 1 s fMP4 segments of one H.264 stream, listed by the master playlist as three variants (v1..v3, see HttpServer).
bool makeHlsFixture() {
	const std::string master = HLS + "/master.m3u8";
	if (g_file_test(master.c_str(), G_FILE_TEST_EXISTS)) return true;
	g_mkdir_with_parents(HLS.c_str(), 0755);
	return render(VIDEO_SRC " ! openh264enc gop-size=10 ! h264parse ! hlscmafsink playlist-type=vod target-duration=1"
													" sync=false location=" +
										HLS + "/seg%05d.m4s init-location=" + HLS + "/init%05d.mp4 playlist-location=" + HLS +
										"/playlist.m3u8",
								HLS_DURATION_MS, {}) &&
				 g_file_set_contents(master.c_str(),
														 "#EXTM3U\n"
														 "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=160x120\nv1/playlist.m3u8\n"
														 "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=640x480\nv3/playlist.m3u8\n"
														 "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=320x240\nv2/playlist.m3u8\n",
														 -1, nullptr);
}

// Loopback HTTP server of the HLS fixture, one request per connection: any path serves the file of its basename, so
// every variant plays the same media. Records the request paths.
struct HttpServer {
	int fd = socket(AF_INET, SOCK_STREAM, 0);
	int port = 0;
	std::mutex m;
	std::condition_variable cv;
	std::vector<std::string> paths;
	std::thread thread;

	HttpServer() {
		sockaddr_in addr{};
		addr.sin_family = AF_INET;
		addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
		socklen_t len = sizeof addr;
		if (bind(fd, reinterpret_cast<sockaddr *>(&addr), len) || listen(fd, 16) ||
				getsockname(fd, reinterpret_cast<sockaddr *>(&addr), &len))
			return;
		port = ntohs(addr.sin_port);
		thread = std::thread([this] {
			for (int c; (c = accept(fd, nullptr, nullptr)) >= 0; close(c)) serve(c);
		});
	}

	~HttpServer() {
		shutdown(fd, SHUT_RDWR); // wakes accept
		if (thread.joinable()) thread.join();
		close(fd);
	}

	void serve(int c) {
		const timeval timeout{2, 0};
		setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout);
		std::string req;
		char buf[1024];
		for (ssize_t n; req.find("\r\n\r\n") == std::string::npos && (n = recv(c, buf, sizeof buf, 0)) > 0;)
			req.append(buf, n);
		if (!req.starts_with("GET /")) return;
		const std::string path = req.substr(4, req.find(' ', 4) - 4);
		{
			std::lock_guard lock(m);
			paths.push_back(path);
		}
		cv.notify_all();
		gchar *body = nullptr;
		gsize size = 0;
		const bool found = g_file_get_contents((HLS + path.substr(path.rfind('/'))).c_str(), &body, &size, nullptr);
		const std::string head =
				found ? "HTTP/1.1 200 OK\r\nContent-Length: " + std::to_string(size) + "\r\nConnection: close\r\n\r\n"
							: "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
		send(c, head.data(), head.size(), MSG_NOSIGNAL);
		if (found) send(c, body, size, MSG_NOSIGNAL);
		g_free(body);
	}

	// A path with prefix requested after the first `from` ones.
	bool requested(std::string_view prefix, size_t from, std::chrono::milliseconds timeout) {
		std::unique_lock lock(m);
		return cv.wait_for(lock, timeout, [&] {
			return std::any_of(paths.begin() + static_cast<ptrdiff_t>(from), paths.end(),
												 [&](const std::string &p) { return p.starts_with(prefix); });
		});
	}

	size_t count() {
		std::lock_guard lock(m);
		return paths.size();
	}
};

struct Recorder : Callback {
	std::mutex m;
	std::condition_variable cv;
	std::vector<Player::Snapshot> all;

	void onSnapshot(const Player::Snapshot &s) override {
		{
			std::lock_guard lock(m);
			all.push_back(s);
		}
		cv.notify_all();
	}

	Player::Snapshot last() {
		std::lock_guard lock(m);
		return all.empty() ? Player::Snapshot{} : all.back();
	}

	// Waits for a snapshot after the first `from` ones to satisfy pred.
	bool waitFor(const std::function<bool(const Player::Snapshot &)> &pred, std::chrono::milliseconds timeout,
							 size_t from = 0) {
		std::unique_lock lock(m);
		return cv.wait_for(lock, timeout, [&] {
			for (size_t i = from; i < all.size(); i++)
				if (pred(all[i])) return true;
			return false;
		});
	}

	size_t count() {
		std::lock_guard lock(m);
		return all.size();
	}
};

struct Session {
	std::shared_ptr<Recorder> rec = std::make_shared<Recorder>();
	Player player{rec};

	~Session() {
		player.releaseAsync();
		player.awaitReleased(10s);
	}

	bool open(int64_t startMs = 0) {
		player.prepare(URI, {}, 0, startMs);
		return rec->waitFor([](const Player::Snapshot &s) { return s.status == Status::Playing; }, 15s);
	}
};

bool playing(const Player::Snapshot &s) { return s.status == Status::Playing && s.error.empty(); }

const std::string EXT = "ext:0123456789abcdef";

// Cues of track id once the loader stored them (up to 5 s).
size_t awaitCues(const Player &p, const std::string &id) {
	for (int i = 0; i < 50 && p.readCues(id, 0, 0).cues.empty(); i++) std::this_thread::sleep_for(100ms);
	return p.readCues(id, 0, 0).cues.size();
}

TEST(fixture) { REQUIRE(makeFixture()); }

TEST(subtitle_engine_switch_rebuilds_and_releases) {
	const int built = asrBuilt.load(), released = asrReleased.load();
	// Drive the streaming thread explicitly: the short VOD fixture can be fully buffered before a switch.
	auto *element = GST_ELEMENT(g_object_new(FERMATA_TYPE_WHISPER, "enabled", TRUE, nullptr));
	auto *sink = gst_element_factory_make("fakesink", nullptr);
	REQUIRE(sink && gst_element_link(element, sink));
	g_object_set(sink, "sync", FALSE, "async", FALSE, nullptr);
	gst_element_set_state(sink, GST_STATE_PLAYING);
	gst_element_set_state(element, GST_STATE_PLAYING);
	auto *pad = gst_element_get_static_pad(element, "sink");
	gst_pad_send_event(pad, gst_event_new_stream_start("switch"));
	auto *caps = gst_caps_from_string("audio/x-raw,format=F32LE,channels=1,rate=16000,layout=interleaved");
	gst_pad_send_event(pad, gst_event_new_caps(caps));
	gst_caps_unref(caps);
	GstSegment segment;
	gst_segment_init(&segment, GST_FORMAT_TIME);
	gst_pad_send_event(pad, gst_event_new_segment(&segment));
	const auto push = [&] {
		auto *buffer = gst_buffer_new_allocate(nullptr, 512 * sizeof(float), nullptr);
		gst_buffer_memset(buffer, 0, 0, gst_buffer_get_size(buffer));
		GST_BUFFER_PTS(buffer) = 0;
		CHECK(gst_pad_chain(pad, buffer) == GST_FLOW_OK);
	};
	g_object_set(element, "model-path", "/stub/ggml.bin", nullptr);
	push();
	CHECK(asrBuilt.load() == built + 1);
	g_object_set(element, "model-path", "/stub/parakeet", nullptr);
	for (int i = 0; i < 200 && asrReleased.load() < released + 1; ++i) {
		push();
		std::this_thread::sleep_for(5ms);
	}
	CHECK(asrBuilt.load() == built + 2 && asrReleased.load() == released + 1);
	g_object_set(element, "enabled", FALSE, nullptr);
	push();
	gst_element_set_state(element, GST_STATE_NULL);
	gst_element_set_state(sink, GST_STATE_NULL);
	gst_object_unref(pad);
	gst_object_unref(element);
	gst_object_unref(sink);
	for (int i = 0; i < 200 && asrReleased.load() < released + 2; ++i) std::this_thread::sleep_for(5ms);
	CHECK(asrReleased.load() == released + 2);
}

TEST(subtitles_lookahead_speed_without_reload) {
	Session s;
	REQUIRE(s.open());
	const int nulls = nullTransitions.load();
	s.player.addSubtitleStream(EXT, SRT, {}, "en");
	s.player.setSubtitleStreams(EXT);
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return v.subTrack == EXT; }, 5s));
	// The loader filled the store: the overlay draws it on the streaming thread.
	CHECK(awaitCues(s.player, EXT) == 2);
	std::this_thread::sleep_for(300ms);
	s.player.setSubtitleStreams("");
	s.player.setSubtitleScale(150);
	s.player.setSubtitleStreams(EXT);
	// Paused: the overlay change redraws through an accurate seek.
	s.player.pause();
	s.player.setSubtitleStreams("");
	s.player.play();
	s.player.transcribe("/nonexistent/model.bin", "", "auto", false, 1000);
	s.player.transcribe("/nonexistent/model.bin", "", "auto", false, 500);
	s.player.transcribe("", "", "", false, 0);
	s.player.setSpeed(1.5f);
	s.player.sync();
	const size_t from = s.rec->count();
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.speed == 1.5f; }, 10s, 0));
	CHECK(s.rec->waitFor(playing, 10s, from) || playing(s.rec->last()));
	CHECK(nullTransitions.load() == nulls);
	CHECK(s.rec->last().error.empty());
}

// As burnt into downloads: the secondary yellow above the primary white, blended into a raw frame. BGRx: subsampled
// chroma would whiten the edges of the yellow text.
TEST(overlay_burns_both_tracks) {
	constexpr int W = 640, H = 360;
	const auto store = std::make_shared<fermata::subs::CueStore>();
	store->append("first", {0, 1000, "primary"});
	store->append("second", {0, 1000, "secondary"});
	fermata::subs::SubtitleOverlay overlay;
	overlay.setTracks(store, "first", "second");
	GstElement *pipeline =
			gst_parse_launch("appsrc name=src format=time caps=video/x-raw,format=BGRx,width=640,height=360,framerate=1/1 "
											 "! overlaycomposition name=overlay ! appsink name=sink sync=false",
											 nullptr);
	REQUIRE(pipeline);
	const auto element = [&](const char *name) {
		GstElement *e = gst_bin_get_by_name(GST_BIN(pipeline), name);
		gst_object_unref(e); // the pipeline owns it
		return e;
	};
	overlay.connect(element("overlay"));
	gst_element_set_state(pipeline, GST_STATE_PLAYING);
	GstBuffer *black = gst_buffer_new_allocate(nullptr, W * H * 4, nullptr);
	gst_buffer_memset(black, 0, 0, W * H * 4);
	GST_BUFFER_PTS(black) = 0;
	gst_app_src_push_buffer(GST_APP_SRC(element("src")), black);
	GstSample *sample = gst_app_sink_try_pull_sample(GST_APP_SINK(element("sink")), 5 * GST_SECOND);
	int yellow = 0, white = 0, lastYellow = -1, firstWhite = H;
	GstMapInfo map;
	if (sample && gst_buffer_map(gst_sample_get_buffer(sample), &map, GST_MAP_READ)) {
		for (int y = 0; y < H; ++y)
			for (int x = 0; x < W; ++x) {
				const guint8 *p = map.data + (y * W + x) * 4;
				if (p[2] < 200 || p[1] < 200) continue;
				if (p[0] < 80) ++yellow, lastYellow = y;
				else if (p[0] > 200) ++white, firstWhite = std::min(firstWhite, y);
			}
		gst_buffer_unmap(gst_sample_get_buffer(sample), &map);
	}
	if (sample) gst_sample_unref(sample);
	gst_element_set_state(pipeline, GST_STATE_NULL);
	gst_object_unref(pipeline);
	CHECK(yellow > 0 && white > 0);
	CHECK(lastYellow < firstWhite);
}

TEST(lookahead_waits_for_opening_cue) {
	Session s;
	s.player.transcribe("/stub/slow", "", "de", false, 3000);
	s.player.translate("opusmt", "", "ru");
	s.player.prepare(URI, {}, 0, 0, "opening", {0, 0, "gen", "tr:gen:ru"});
	REQUIRE(s.rec->waitFor(playing, 10s));
	for (const char *id : {"gen", "tr:gen:ru"}) {
		const auto slice = s.player.readCues(id, 0, 0);
		REQUIRE(!slice.cues.empty());
		CHECK(slice.cues.front().startMs < 100);
	}
}

TEST(lookahead_grow_vod) {
	Session s;
	REQUIRE(s.open());
	const int nulls = nullTransitions.load(), paused = pauses.load(), played = plays.load();
	s.player.transcribe("/nonexistent/model.bin", "", "auto", false, 2000);
	// Warm-up: PAUSED until the lookahead queue filled, then playing on without starving. A local file fills it
	// before the Buffering snapshot gets pushed.
	for (int i = 0; i < 100 && plays.load() == played; i++) std::this_thread::sleep_for(50ms);
	CHECK(pauses.load() > paused);
	CHECK(plays.load() > played);
	s.player.sync();
	const size_t warm = s.rec->count() - 1;
	CHECK(s.rec->waitFor(playing, 10s, warm));
	const int64_t pos = s.rec->last().positionMs;
	CHECK(pos > 0);
	std::this_thread::sleep_for(1s);
	s.player.sync();
	CHECK(s.rec->waitFor([pos](const Player::Snapshot &v) { return v.positionMs > pos; }, 5s, warm));
	CHECK(nullTransitions.load() == nulls);
	CHECK(s.rec->last().error.empty());
}

TEST(rate_change_with_audio) {
	Session s;
	REQUIRE(s.open());
	REQUIRE(s.rec->last().audioTracks.size() == 2);
	const int nulls = nullTransitions.load();
	s.player.setSpeed(1.5f);
	s.player.sync();
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.speed == 1.5f; }, 5s));
	std::this_thread::sleep_for(500ms);
	s.player.sync();
	CHECK(s.rec->last().error.empty());
	CHECK(s.rec->last().speed == 1.5f);
	CHECK(nullTransitions.load() == nulls);
}

TEST(eos_then_next_open) {
	Session s;
	REQUIRE(s.open());
	s.player.seekTo(DURATION_MS - 500);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 10s));
	const int64_t ended = s.rec->last().epoch;
	const size_t from = s.rec->count();
	s.player.prepare(URI, {}, 0);
	CHECK(s.rec->waitFor([ended](const Player::Snapshot &v) { return playing(v) && v.epoch > ended; }, 15s, from));
	s.player.sync();
	int endedCount = 0;
	{
		std::lock_guard lock(s.rec->m);
		for (const auto &v : s.rec->all) endedCount += v.status == Status::Ended && v.epoch == ended;
	}
	CHECK(endedCount >= 1);
	CHECK(s.rec->last().durationMs > 0);
}

TEST(error_then_retry) {
	Session s;
	s.player.prepare("file://" + DIR + "/missing.mkv", {}, 0);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Error; }, 10s));
	const auto failed = s.rec->last();
	CHECK(!failed.error.empty());
	CHECK(failed.error.domain == fermata::policy::ErrorDomain::Source);
	s.player.play();
	s.player.pause();
	s.player.sync();
	CHECK(s.rec->last().status == Status::Error);
	const size_t from = s.rec->count();
	s.player.prepare(URI, {}, 0);
	CHECK(s.rec->waitFor([&](const Player::Snapshot &v) { return playing(v) && v.epoch > failed.epoch; }, 15s, from));
	CHECK(s.rec->last().error.empty());
}

TEST(stop_resets_speed_zero_and_add_cues) {
	Session s;
	REQUIRE(s.open());
	s.player.setSpeed(0.f);
	s.player.sync();
	CHECK(s.rec->last().speed == 0.f);
	const uint64_t verBefore = s.rec->last().cuesVersion;
	s.player.addCues("tr:gen:en", {{0, 1000, "a"}, {2000, 1000, "invalid"}, {1000, 2000, "b"}});
	s.player.sync();
	CHECK(s.rec->last().cuesVersion > verBefore);
	CHECK(s.player.readCues("tr:gen:en", 0, 0).cues.size() == 2);
	s.player.stop();
	s.player.sync();
	CHECK(s.rec->last().status == Status::Idle);
	CHECK(s.rec->last().speed == 1.f);
}

TEST(paused_preroll_start_position) {
	Session s;
	constexpr int64_t start = 4000;
	REQUIRE(s.open(start));
	s.player.sync();
	// Never played from 0: every Playing snapshot is at the start position or later.
	std::lock_guard lock(s.rec->m);
	bool any = false;
	for (const auto &v : s.rec->all)
		if (v.status == Status::Playing) {
			any = true;
			CHECK(v.positionMs >= start - 200);
		}
	CHECK(any);
}

// Read from an fd as on Android: the demuxer runs in push mode, see patch 0023.
TEST(ogg_starts_at_position) {
	REQUIRE(makeOggFixture());
	for (const int64_t start : {1000, 3000, 7000, 13500, 22800, 35000}) {
		const int fd = ::open(OGG.c_str(), O_RDONLY);
		REQUIRE(fd >= 0);
		Session s;
		s.player.prepare("fd://" + std::to_string(fd), {}, 0, start);
		CHECK(s.rec->waitFor(playing, 10s));
		const int64_t pos = s.rec->last().positionMs;
		CHECK(pos >= start - 50 && pos < start + 1000);
		::close(fd);
	}
}

// A step of 10 s is exact, a far target snaps to the keyframe.
TEST(near_seek_is_exact) {
	for (const auto &[name, mux] : {std::pair{"/keyframe-subs.mkv", "matroskamux"}, {"/keyframe-subs.mp4", "mp4mux"}}) {
		const std::string path = DIR + name;
		REQUIRE(makeKeyframeFixture(path, mux));
		// Push mode as on Android; the subtitles bring a second copy of each seek to the demuxer, see patch 0024.
		const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
		REQUIRE(fd >= 0);
		for (const auto &uri : {"file://" + path, "fd://" + std::to_string(fd)}) {
			Session s;
			s.player.prepare(uri, {}, 0);
			REQUIRE(s.rec->waitFor(playing, 10s));
			const auto seek = [&s](int64_t ms) {
				bool sent = false;
				const size_t from = s.rec->count();
				s.player.seekTo(ms, false);
				CHECK(s.rec->waitFor(
						[&](const Player::Snapshot &v) {
							sent = sent || v.seekTargetMs == ms;
							return sent && v.seekTargetMs < 0;
						},
						10s, from));
				// The second copy may preroll again.
				std::this_thread::sleep_for(200ms);
				return s.rec->last().positionMs;
			};
			// Repeated: the two copies race.
			for (int i = 0; i < 11; i++) {
				const int64_t ms = i % 2 ? 20000 : 10000;
				const int64_t pos = seek(ms);
				CHECK(pos >= ms - 100 && pos < ms + 1000);
			}
			CHECK(seek(35000) < 1000);
		}
		::close(fd);
	}
}

// The lookahead queues the files to the end: nothing is read while the decoder or the load of the ASR model is slow.
TEST(slow_seek_and_model_are_not_stalls) {
	const std::string path = DIR + "/keyframe-subs.mkv";
	REQUIRE(makeKeyframeFixture(path, "matroskamux"));
	const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC), fd2 = ::open(MEDIA.c_str(), O_RDONLY | O_CLOEXEC);
	REQUIRE(fd >= 0 && fd2 >= 0);
	Session s, s2;
	s.player.transcribe("/stub/opening", "", "en", false, 30000);
	s.player.prepare("fd://" + std::to_string(fd), {}, 0);
	REQUIRE(s.rec->waitFor(playing, 20s));
	s2.player.prepare("fd://" + std::to_string(fd2), {}, 0);
	s2.player.transcribe("/stub/load", "", "en", false, 2000);
	decodeDelay = 17; // 200 frames from the keyframe, the last 130 once all is read
	const size_t from = s.rec->count();
	s.player.seekTo(20000, true);
	const auto settled = [](const Player::Snapshot &v) {
		return !v.error.empty() || (playing(v) && v.seekTargetMs < 0 && v.positionMs >= 19900);
	};
	CHECK(s.rec->waitFor(settled, 60s, from));
	decodeDelay = 0;
	CHECK(s.rec->last().error.empty());
	CHECK(s2.rec->waitFor(playing, 30s));
	CHECK(s2.rec->last().error.empty());
	::close(fd);
	::close(fd2);
}

// The guard against P17: a decoder that takes nothing ends the seek with an error.
TEST(wedged_decoder_fails) {
	const std::string path = DIR + "/keyframe-subs.mkv";
	REQUIRE(makeKeyframeFixture(path, "matroskamux"));
	const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
	REQUIRE(fd >= 0);
	Session s;
	s.player.prepare("fd://" + std::to_string(fd), {}, 0);
	REQUIRE(s.rec->waitFor(playing, 10s));
	decodeDelay = -1;
	s.player.seekTo(20000, true);
	// The error releases the pipeline: it waits for the held buffer.
	std::this_thread::sleep_for(25s);
	decodeDelay = 0;
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return !v.error.empty(); }, 5s));
	::close(fd);
}

TEST(start_past_end_plays_from_zero) {
	Session s;
	REQUIRE(s.open(DURATION_MS + 1000));
	CHECK(s.rec->last().positionMs < DURATION_MS / 2);
}

TEST(initial_selection_and_shared_cues) {
	Session s;
	// The external track is selected before it is added: loaded once added.
	s.player.prepare(URI, {}, 0, 0, "shared-media", {0, 1, EXT, ""});
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == 1; }, 15s));
	CHECK(s.rec->last().subTrack == EXT);
	s.player.addSubtitleStream(EXT, SRT, {}, "en");
	CHECK(awaitCues(s.player, EXT) == 2);
	// Another player of the same media reads the same store.
	Session other;
	other.player.prepare(URI, {}, 0, 0, "shared-media", {0, -1, "", ""});
	CHECK(other.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == -1; }, 15s));
	CHECK(other.player.readCues(EXT, 0, 0).cues.size() == 2);
}

// #898: matroskademux tags the streams after posting the collection.
TEST(mkv_audio_track_tags) {
	const std::string path = DIR + "/tagged.mkv";
	REQUIRE(makeMkv(path, {{"a0", "taglist, language-code=(string)deu, title=(string)Deu"},
												 {"a1", "taglist, language-code=(string)eng, title=(string)Eng"}}));
	// Android opens local files as fd://N.
	const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
	REQUIRE(fd >= 0);
	for (const auto &uri : {"file://" + path, "fd://" + std::to_string(fd)}) {
		Session s;
		s.player.prepare(uri, {}, 0);
		CHECK(s.rec->waitFor(
				[](const Player::Snapshot &v) {
					const auto &t = v.audioTracks;
					return t.size() == 2 && t[0].lang == "de" && t[0].name == "Deu" && t[1].lang == "en" && t[1].name == "Eng";
				},
				10s));
	}
	close(fd);
}

TEST(mkv_subtitle_track_tags) {
	const std::string path = DIR + "/subtitle-tags.mkv";
	REQUIRE(render("matroskamux name=mux ! filesink location=" + path +
										 " " VIDEO_SRC " ! queue ! mux.video_0 appsrc name=sub format=time"
										 " caps=text/x-raw,format=utf8 ! queue ! mux.subtitle_0",
								 4000, {{"sub", 'A', 1}}, {{"sub", "taglist, language-code=(string)eng, title=(string)Commentary"}}));
	Session s;
	s.player.prepare("file://" + path, {}, 0);
	CHECK(s.rec->waitFor(
			[](const Player::Snapshot &v) {
				const auto &t = v.subTracks;
				return t.size() == 1 && t[0].lang == "en" && t[0].name == "Commentary";
			},
			10s));
}

TEST(explicit_audio_zero_overrides_default) {
	gchar *ffmpeg = g_find_program_in_path("ffmpeg");
	if (!ffmpeg) {
		std::fprintf(stderr, "Skipping audio disposition fixture: ffmpeg not found\n");
		return;
	}
	g_free(ffmpeg);
	const std::string path = DIR + "/default-second.mka";
	const std::string cmd = "ffmpeg -nostdin -loglevel error -y -i " + MEDIA +
													" -map 0:a -c copy -disposition:a:1 default -disposition:a:0 0 " + path;
	gint status = 0;
	REQUIRE(g_spawn_command_line_sync(cmd.c_str(), nullptr, nullptr, &status, nullptr));
	REQUIRE(status == 0);
	const auto plays = [&](PlayerSelection selection, int expected) {
		Session s;
		s.player.prepare("file://" + path, {}, 0, 0, {}, std::move(selection));
		return s.rec->waitFor(
				[expected](const Player::Snapshot &v) {
					return playing(v) && v.audioTracks.size() == 2 && v.audioTrack == expected;
				},
				15s);
	};
	REQUIRE(plays({}, 1));
	CHECK(plays({0, 0, {}, {}}, 0));
}

// audio.m3u8: the variant carries the default Russian audio, German is a separate rendition.
bool makeHlsAudioFixture() {
	if (!makeHlsFixture()) return false;
	const std::string hls = " -t 20 -c:a aac -f hls -hls_time 1 -hls_playlist_type vod " + HLS;
	const std::string cmd = "ffmpeg -nostdin -loglevel error -y -i " + HLS +
													"/playlist.m3u8 -f lavfi -i sine=440 -f lavfi -i sine=880"
													" -map 0:v -map 1:a -c:v copy" +
													hls + "/rus.m3u8 -map 2:a -hls_segment_filename " + HLS + "/ger-%d.ts" + hls + "/ger.m3u8";
	gint status = 0;
	return g_spawn_command_line_sync(cmd.c_str(), nullptr, nullptr, &status, nullptr) && status == 0 &&
				 g_file_set_contents(
						 (HLS + "/audio.m3u8").c_str(),
						 "#EXTM3U\n"
						 "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Russian\",LANGUAGE=\"rus\",DEFAULT=YES,AUTOSELECT=YES\n"
						 "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"German\",LANGUAGE=\"ger\",AUTOSELECT=YES,URI=\"ger.m3u8\"\n"
						 "#EXT-X-STREAM-INF:BANDWIDTH=800000,CODECS=\"avc1.42e01e,mp4a.40.2\",AUDIO=\"a\"\nrus.m3u8\n",
						 -1, nullptr);
}

int germanTrack(const std::vector<Player::Track> &tracks) {
	return static_cast<int>(std::find_if(tracks.begin(), tracks.end(), [](const auto &t) { return t.lang == "ger"; }) -
													tracks.begin());
}

bool haveHlsFfmpeg() {
	gchar *ffmpeg = g_find_program_in_path("ffmpeg");
	if (!ffmpeg) {
		std::fprintf(stderr, "Skipping HLS fixture: ffmpeg not found\n");
		return false;
	}
	g_free(ffmpeg);
	return true;
}

// A rendition picked as soon as the tracks are known (PlaybackService.restoreTracks) must be the one that plays:
// playbin3 hands select-streams to decodebin3 once it reposts hlsdemux2's collection, and decodebin3 dropped it
// until it had pads, keeping the default rendition while the snapshot showed the pick.
TEST(hls_audio_on_first_collection) {
	if (!haveHlsFfmpeg()) return;
	REQUIRE(makeHlsAudioFixture());
	HttpServer server;
	REQUIRE(server.port > 0);
	Session s;
	s.player.prepare("http://127.0.0.1:" + std::to_string(server.port) + "/audio.m3u8", {}, 0);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.audioTracks.size() == 2; }, 10s));
	const int ger = germanTrack(s.rec->last().audioTracks);
	REQUIRE(ger < 2);
	s.player.setAudioStream(ger);
	REQUIRE(server.requested("/ger-", 0, 10s));
	// The codec tag arrives with the data decodebin3 receives: German really plays.
	CHECK(s.rec->waitFor(
			[ger](const Player::Snapshot &v) {
				return playing(v) && !v.videoTracks.empty() && v.audioTracks.size() == 2 && v.audioTrack == ger &&
							 !v.audioTracks[ger].codec.empty();
			},
			10s));
}

void hlsSubtitles(bool split) {
	if (!haveHlsFfmpeg()) return;
	REQUIRE(makeHlsAudioFixture());
	const std::vector<std::string> langs{"en", "de-DE", "ja", "pt-BR", "es-419"};
	const auto write = [](const std::string &name, const std::string &body) {
		return g_file_set_contents((HLS + "/" + name).c_str(), body.c_str(), -1, nullptr);
	};
	std::string master = "#EXTM3U\n";
	const std::string header = "WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:126000\n\n";
	for (const auto &lang : langs) {
		master += "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"vtt\",NAME=\"Track " + lang + "\",LANGUAGE=\"" + lang +
							"\",DEFAULT=NO,AUTOSELECT=YES,URI=\"" + lang + ".m3u8\"\n";
		const auto first = "00:00:01.000 --> 00:00:09.000\n" + lang + "\n\n";
		const auto last = "00:00:10.000 --> 00:00:19.000\n" + lang + " later\n\n";
		const auto segments = split ? "10\n#EXTINF:10,\n" + lang + ".vtt\n#EXTINF:10,\n" + lang + "-2.vtt"
																: "600\n#EXTINF:20,\n" + lang + ".vtt";
		REQUIRE(write(lang + ".m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:" + segments + "\n#EXT-X-ENDLIST\n"));
		REQUIRE(write(lang + ".vtt", header + first + (split ? "" : last)));
		if (split) REQUIRE(write(lang + "-2.vtt", header + last));
	}
	REQUIRE(write("subs.m3u8", master + "#EXT-X-STREAM-INF:BANDWIDTH=800000,CODECS=\"avc1.42e01e,mp4a.40.2\","
																			"SUBTITLES=\"vtt\"\nrus.m3u8\n"));
	HttpServer server;
	REQUIRE(server.port > 0);
	Session s;
	Player::Selection selection;
	if (split) selection.subPrimary = "emb:2";
	s.player.prepare("http://127.0.0.1:" + std::to_string(server.port) + "/subs.m3u8", {}, 0, 0, {}, selection);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.positionMs >= 2500; }, 10s));
	const auto tracks = s.rec->last().subTracks;
	REQUIRE(tracks.size() == langs.size());
	const auto check = [&](int a, int b, bool later) {
		const auto ready = [&](int index, uint64_t pos) {
			const auto slice = s.player.readCues(tracks[index].id, 0, 0);
			const auto text = langs[index] + (later ? " later" : "");
			return std::ranges::any_of(
					slice.cues, [&](const auto &cue) { return cue.text == text && cue.startMs <= pos && pos < cue.endMs; });
		};
		const size_t from = s.rec->count();
		const auto pos = s.rec->last().positionMs;
		const std::string second = b < 0 ? "" : tracks[b].id;
		if (!split || a != 2) s.player.setSubtitleStreams(tracks[a].id, second);
		CHECK(s.rec->waitFor(
				[&](const Player::Snapshot &v) {
					return playing(v) && v.subtitleError.empty() && v.subTrack == tracks[a].id && v.subTrack2 == second &&
								 v.positionMs > pos && ready(a, v.positionMs) && (b < 0 || ready(b, v.positionMs));
				},
				3s, from));
	};
	const int paused = pauses.load();
	if (split) check(2, -1, false);
	else check(0, 1, false);
	for (size_t i = 0; i < tracks.size(); ++i) {
		const auto slice = s.player.readCues(tracks[i].id, 0, 0);
		std::fprintf(stderr, "%s %s %s fetched=%d cues=%zu\n", tracks[i].id.c_str(), tracks[i].name.c_str(),
								 tracks[i].lang.c_str(), server.requested("/" + langs[i] + ".vtt", 0, 0ms), slice.cues.size());
		for (const auto &cue : slice.cues) std::fprintf(stderr, "%s %lu-%lu\n", cue.text.c_str(), cue.startMs, cue.endMs);
		CHECK(tracks[i].lang == langs[i]);
	}
	check(3, 4, false);
	CHECK(pauses.load() == paused);
	s.player.seekTo(12'000);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.positionMs >= 12'500; }, 5s));
	check(1, 0, true);
	for (const auto &t : tracks) {
		const auto slice = s.player.readCues(t.id, 0, 0);
		for (const auto &cue : slice.cues)
			std::fprintf(stderr, "seek %s %lu-%lu\n", cue.text.c_str(), cue.startMs, cue.endMs);
	}
}

TEST(hls_subtitle_renditions) { hlsSubtitles(false); }

TEST(hls_subtitle_segments) { hlsSubtitles(true); }

TEST(hls_mixed_codecs) {
	if (!haveHlsFfmpeg()) return;
	REQUIRE(makeHlsFixture());
	const std::string hls = " -f hls -hls_time 1 -hls_playlist_type vod ";
	const std::string cmd =
			"ffmpeg -nostdin -loglevel error -y -i " + HLS + "/playlist.m3u8 -f lavfi -i sine=440 -map 0:v -c:v copy" + hls +
			HLS + "/avc.m3u8 -map 0:v -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -g 10" + hls +
			"-hls_segment_type fmp4 -hls_fmp4_init_filename vp-init.mp4 " + HLS + "/vp.m3u8 -map 1:a -t " +
			std::to_string(HLS_DURATION_MS / 1000) + " -c:a aac" + hls + HLS + "/tone.m3u8";
	gint status = 0;
	REQUIRE(g_spawn_command_line_sync(cmd.c_str(), nullptr, nullptr, &status, nullptr) && status == 0);
	REQUIRE(g_file_set_contents(
			(HLS + "/mixed.m3u8").c_str(),
			"#EXTM3U\n"
			"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English\",LANGUAGE=\"eng\",DEFAULT=YES,URI=\"a/tone.m3u8\"\n"
			"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"b\",NAME=\"German\",LANGUAGE=\"ger\",DEFAULT=YES,URI=\"b/tone.m3u8\"\n"
			"#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"vp9,mp4a.40.2\",AUDIO=\"b\"\nlo/vp.m3u8\n"
			"#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS=\"vp09.00.10.08,mp4a.40.2\",AUDIO=\"b\"\nhi/"
			"vp.m3u8\n"
			"#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,FRAME-RATE=1,CODECS=\"vp09.00.10.08,mp4a.40.2\","
			"AUDIO=\"b\"\nslow/vp.m3u8\n"
			"#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS=\"avc1.42e01e,mp4a.40.2\",AUDIO=\"a\"\nlo/"
			"avc.m3u8\n"
			"#EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160,CODECS=\"avc1.42e01e,mp4a.40.2\",AUDIO=\"a\"\nhi/"
			"avc.m3u8\n",
			-1, nullptr));
	HttpServer server;
	REQUIRE(server.port > 0);
	const auto uri = "http://127.0.0.1:" + std::to_string(server.port) + "/mixed.m3u8";
	{
		Session s;
		s.player.setMaxVideoSize(1280, 720);
		s.player.prepare(uri, {}, 0);
		CHECK(s.rec->waitFor(playing, 15s));
		const auto v = s.rec->last();
		const std::vector<std::string> vp{"Auto", "720p (2.0 Mbps)", "360p (0.8 Mbps)"};
		CHECK(v.videoTracks == vp);
		CHECK(v.audioTracks.size() == 1);
		CHECK(server.requested("/b/tone", 0, 0ms));
		CHECK(!server.requested("/a/tone", 0, 0ms));
		CHECK(!server.requested("/slow/", 0, 0ms));
	}
	const auto start = server.count();
	Session s;
	s.player.prepare(uri, {}, 0);
	REQUIRE(s.rec->waitFor(playing, 15s));
	const auto v = s.rec->last();
	const std::vector<std::string> avc{"Auto", "2160p (8.0 Mbps)", "1080p (4.0 Mbps)"};
	CHECK(v.videoTracks == avc);
	CHECK(v.audioTracks.size() == 1);
	CHECK(server.requested("/a/tone", start, 0ms));
	CHECK(!server.requested("/b/tone", start, 0ms));
	REQUIRE(v.videoTracks.size() >= 3);
	for (int index : {1, static_cast<int>(v.videoTracks.size()) - 1}) {
		const auto from = index == 1 ? start : server.count();
		s.player.setVideoStream(index);
		REQUIRE(server.requested(index == 1 ? "/hi/avc" : "/lo/", from, 15s));
		const auto pos = s.rec->last().positionMs;
		CHECK(s.rec->waitFor(
				[&](const Player::Snapshot &p) { return playing(p) && p.videoTrack == index && p.positionMs > pos + 1000; },
				5s));
		CHECK(s.rec->last().error.empty());
	}
}

// Patch 0015's variant list through souphttpsrc ! hlsdemux2; a pick pins its bitrate without a reload.
TEST(hls_variants) {
	REQUIRE(makeHlsFixture());
	HttpServer server;
	REQUIRE(server.port > 0);
	Session s;
	s.player.prepare("http://127.0.0.1:" + std::to_string(server.port) + "/master.m3u8", {}, 0);
	const std::vector<std::string> variants{"Auto", "480p (5.0 Mbps)", "240p (2.5 Mbps)", "120p (0.8 Mbps)"};
	REQUIRE(s.rec->waitFor([&](const Player::Snapshot &v) { return playing(v) && v.videoTracks == variants; }, 15s));
	CHECK(s.rec->last().videoTrack == 0);
	const int nulls = nullTransitions.load();
	// Unpinned, hlsdemux2 starts at the highest variant; pinned to the lowest, it loads v1 from the next fragment.
	const size_t requests = server.count();
	CHECK(!server.requested("/v1/", 0, 0ms));
	s.player.setVideoStream(3);
	s.player.sync();
	CHECK(s.rec->last().videoTrack == 3);
	CHECK(server.requested("/v1/", requests, 15s));
	s.player.sync();
	const auto last = s.rec->last();
	CHECK(last.error.empty());
	CHECK(last.videoTrack == 3);
	CHECK(last.videoTracks == variants);
	CHECK(nullTransitions.load() == nulls);
}

// Patch 0030: no boundary to snap to past the middle of the last segment, no segment at the end.
TEST(hls_seek_to_end) {
	REQUIRE(makeHlsFixture());
	HttpServer server;
	REQUIRE(server.port > 0);
	for (const int64_t left : {200, 0}) {
		Session s;
		s.player.prepare("http://127.0.0.1:" + std::to_string(server.port) + "/master.m3u8", {}, 0);
		REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.durationMs > 0; }, 15s));
		s.player.seekTo(s.rec->last().durationMs - left, false);
		CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 10s));
	}
}

// Patch 0016's max-video-width/height caps adaptive HLS selection from segment 0; an explicit pin overrides it.
TEST(hls_max_video_size) {
	REQUIRE(makeHlsFixture());
	HttpServer server;
	REQUIRE(server.port > 0);
	Session s;
	s.player.setMaxVideoSize(320, 240);
	s.player.prepare("http://127.0.0.1:" + std::to_string(server.port) + "/master.m3u8", {}, 0);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.videoTracks.size() == 4; }, 15s));
	CHECK(server.requested("/v2/", 0, 15s));
	CHECK(!server.requested("/v3/", 0, 0ms));
	// Pinning the 480p variant overrides the display size cap.
	size_t requests = server.count();
	s.player.setVideoStream(1);
	CHECK(server.requested("/v3/", requests, 15s));
	// Returning to adaptive with a cap smaller than every variant falls back to the lowest variant.
	requests = server.count();
	s.player.setMaxVideoSize(100, 100);
	s.player.setVideoStream(0);
	CHECK(server.requested("/v1/", requests, 15s));
}

struct WindowedFakeSinks {
	WindowedFakeSinks() { g_setenv("FERMATA_TEST_FAKE_SINKS", "window", TRUE); }
	~WindowedFakeSinks() { g_setenv("FERMATA_TEST_FAKE_SINKS", "1", TRUE); }
};

// Playback started without a window plays audio only; attaching a surface reloads and selects the video stream (#904).
TEST(windowless_start_attaches_video) {
	REQUIRE(makeFixture());
	WindowedFakeSinks guard;
	Session s;
	s.player.prepare(URI, {});
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTracks.size() == 2; }, 10s));
	auto snap = s.rec->last();
	CHECK(snap.videoTracks.size() == 1);
	CHECK(snap.videoTrack == 0);
	CHECK(snap.videoWidth == 0);
	CHECK(snap.videoHeight == 0);

	s.player.setAudioStream(1);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == 1; }, 10s));

	const int nulls = nullTransitions.load();
	s.player.attachSurface(1);
	REQUIRE(s.rec->waitFor(
			[](const Player::Snapshot &v) { return playing(v) && v.videoWidth == 160 && v.videoHeight == 120; }, 10s));
	snap = s.rec->last();
	CHECK(snap.error.empty());
	CHECK(snap.videoTrack == 0);
	CHECK(snap.audioTrack == 1);
	CHECK(nullTransitions.load() == nulls + 1);
}

// Explicit video off while windowless is preserved across attachSurface; re-enabling video reloads with video.
TEST(windowless_video_off_stays_off_until_selected) {
	REQUIRE(makeFixture());
	WindowedFakeSinks guard;
	Session s;
	s.player.prepare(URI, {}, 0, 0, "", Player::Selection{-1, 0, "", ""});
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.videoTracks.size() == 1; }, 10s));
	CHECK(s.rec->last().videoTrack == -1);
	CHECK(s.rec->last().videoWidth == 0);

	const int nulls = nullTransitions.load();
	s.player.attachSurface(1);
	s.player.sync();
	CHECK(nullTransitions.load() == nulls);
	CHECK(s.rec->last().videoTrack == -1);
	CHECK(s.rec->last().videoWidth == 0);

	s.player.setVideoStream(0);
	REQUIRE(s.rec->waitFor(
			[](const Player::Snapshot &v) { return playing(v) && v.videoWidth == 160 && v.videoHeight == 120; }, 10s));
	CHECK(s.rec->last().videoTrack == 0);
	CHECK(nullTransitions.load() == nulls + 1);
}

// The restart after EOS plays the picked track, not the container's default.
TEST(replay_after_end_keeps_audio_track) {
	Session s;
	REQUIRE(s.open());
	s.player.setAudioStream(1);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == 1; }, 10s));
	s.player.seekTo(DURATION_MS - 500);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 10s));
	const size_t from = s.rec->count();
	s.player.play();
	REQUIRE(s.rec->waitFor(playing, 10s, from));
	std::this_thread::sleep_for(500ms);
	s.player.sync();
	CHECK(s.rec->last().audioTrack == 1);
}

// A pick before the stream collection (a preview adopted while opening) is applied once the streams are known.
TEST(selection_before_collection) {
	const auto plays = [](Player::Selection initial, void (*pick)(Player &), int video, int audio) {
		Session s;
		s.player.prepare(URI, {}, 0, 0, "", std::move(initial));
		pick(s.player);
		REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && !v.audioTracks.empty(); }, 10s));
		std::this_thread::sleep_for(500ms);
		s.player.sync();
		CHECK(s.rec->last().videoTrack == video);
		CHECK(s.rec->last().audioTrack == audio);
	};
	plays({0, -1, "", ""}, [](Player &p) { p.setAudioStream(0); }, 0, 0);
	plays({}, [](Player &p) { p.setAudioStream(-1); }, 0, -1);
	plays({}, [](Player &p) { p.setVideoStream(-1); }, -1, 0);
}

// A pick while the replay, from the start or a seek target, prerolls; the tracks of the previous run still known.
TEST(selection_while_restarting) {
	const auto replays = [](bool seek, std::chrono::milliseconds delay, void (*pick)(Player &), int video, int audio) {
		Session s;
		REQUIRE(s.open());
		s.player.seekTo(DURATION_MS - 300);
		REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 10s));
		const size_t from = s.rec->count();
		if (seek) s.player.seekTo(1000);
		s.player.play();
		std::this_thread::sleep_for(delay);
		pick(s.player);
		REQUIRE(s.rec->waitFor(playing, 10s, from));
		std::this_thread::sleep_for(500ms);
		s.player.sync();
		CHECK(playing(s.rec->last()));
		CHECK(s.rec->last().videoTrack == video);
		CHECK(s.rec->last().audioTrack == audio);
	};
	for (const bool seek : {false, true}) {
		for (const auto delay : {0ms, 2ms, 5ms, 10ms, 20ms}) {
			replays(seek, delay, [](Player &p) { p.setAudioStream(1); }, 0, 1);
			replays(seek, delay, [](Player &p) { p.setAudioStream(-1); }, 0, -1);
			replays(seek, delay, [](Player &p) { p.setVideoStream(-1); }, -1, 0);
		}
	}
}

// The container's default audio is not the first one and there is a video stream.
TEST(default_audio_with_video) {
	gchar *ffmpeg = g_find_program_in_path("ffmpeg");
	if (!ffmpeg) {
		std::fprintf(stderr, "Skipping default audio fixture: ffmpeg not found\n");
		return;
	}
	g_free(ffmpeg);
	const std::string path = DIR + "/default-second.mkv";
	const std::string cmd = "ffmpeg -nostdin -loglevel error -y -i " + MEDIA +
													" -map 0 -c copy -disposition:a:1 default -disposition:a:0 0 " + path;
	gint status = 0;
	REQUIRE(g_spawn_command_line_sync(cmd.c_str(), nullptr, nullptr, &status, nullptr));
	REQUIRE(status == 0);
	for (int i = 0; i < 20; i++) {
		Session s;
		s.player.prepare("file://" + path, {}, 0);
		REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == 1; }, 10s));
	}
}

// The PMT adds an audio track midway: the new collection keeps the track picked while playing, not the initial one.
TEST(new_collection_keeps_picked_audio) {
	gchar *ffmpeg = g_find_program_in_path("ffmpeg");
	if (!ffmpeg) {
		std::fprintf(stderr, "Skipping growing TS fixture: ffmpeg not found\n");
		return;
	}
	g_free(ffmpeg);
	REQUIRE(makeHlsFixture());
	const auto part = [](const char *audio, const char *out) {
		return "ffmpeg -nostdin -loglevel error -y -i " + HLS + "/playlist.m3u8 -f lavfi -i sine=440 -map 0:v" + audio +
					 " -c:v copy -c:a aac -t 12 -f mpegts" + out;
	};
	const std::string path = DIR + "/growing.ts", a = path + ".a", b = path + ".b";
	const std::string cmd =
			"sh -c '" + part(" -map 1:a -map 1:a", (" " + a).c_str()) + " && " +
			part(" -map 1:a -map 1:a -map 1:a", (" -tables_version 1 -output_ts_offset 12 " + b).c_str()) + " && cat " + a +
			" " + b + " > " + path + "'";
	gint status = 0;
	REQUIRE(g_spawn_command_line_sync(cmd.c_str(), nullptr, nullptr, &status, nullptr));
	REQUIRE(status == 0);
	Session s;
	s.player.prepare("file://" + path, {}, 0, 0, "", {0, 1, "", ""});
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == 1; }, 10s));
	CHECK(s.rec->last().audioTracks.size() == 2);
	s.player.setAudioStream(0);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == 0; }, 10s));
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.audioTracks.size() == 3; }, 20s));
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.positionMs > 14'000; }, 20s));
	CHECK(s.rec->last().audioTrack == 0);
}

// Opened to play: the NO_PREROLL of the live source must not get lost.
TEST(live_source_detected) {
	Session s;
	s.player.prepare("udp://127.0.0.1:0", {}, 0);
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return v.live; }, 5s));
	CHECK(s.rec->last().error.empty());
}

// Without audio nothing fills the lookahead queue: no warm-up.
TEST(transcribe_without_audio_plays_on) {
	const std::string path = DIR + "/video-only.mkv";
	REQUIRE(render("matroskamux name=mux ! filesink location=" + path + " " VIDEO_SRC " ! queue ! mux.video_0",
								 DURATION_MS, {}));
	Session s;
	s.player.prepare("file://" + path, {}, 0);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.audioTrack == -1; }, 10s));
	s.player.transcribe("/nonexistent/model.bin", "", "auto", false, 2000);
	std::this_thread::sleep_for(1s);
	s.player.sync();
	CHECK(playing(s.rec->last()));
}

TEST(transcribe_clears_subtitle_error) {
	Session s;
	REQUIRE(s.open());
	s.player.transcribe("/nonexistent/model.bin", "", "auto", false, 1000);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return !v.subtitleError.empty(); }, 10s));
	s.player.transcribe("", "", "", false, 0);
	s.player.sync();
	CHECK(s.rec->last().subtitleError.empty());
}

// Requested again with nothing but the language changed: loads again instead of just hiding the error.
TEST(transcribe_retries_failed_model) {
	Session s;
	REQUIRE(s.open());
	const auto failed = [](const Player::Snapshot &v) { return !v.subtitleError.empty(); };
	s.player.transcribe("/nonexistent/model.bin", "", "en", false, 1000);
	REQUIRE(s.rec->waitFor(failed, 10s));
	const size_t from = s.rec->count();
	s.player.transcribe("/nonexistent/model.bin", "", "de", false, 1000);
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return v.subtitleError.empty(); }, 5s, from));
	std::this_thread::sleep_for(1s);
	s.player.sync();
	CHECK(failed(s.rec->last()));
}

// The EOS queued before a seek back belongs to the old position.
TEST(seek_back_over_queued_eos) {
	struct Blocking : Recorder {
		std::atomic<bool> blocked{false}, open{false};
		void onSnapshot(const Player::Snapshot &s) override {
			Recorder::onSnapshot(s);
			if (s.seekTargetMs != DURATION_MS - 500) return;
			blocked.store(true);
			while (!open.load()) std::this_thread::sleep_for(10ms);
		}
	};
	const auto rec = std::make_shared<Blocking>();
	Player player{rec};
	player.prepare(URI, {}, 0);
	CHECK(rec->waitFor(playing, 15s));
	const int64_t epoch = rec->last().epoch;
	player.seekTo(DURATION_MS - 500);
	for (int i = 0; i < 500 && !rec->blocked.load(); i++) std::this_thread::sleep_for(10ms);
	CHECK(rec->blocked.load());
	// The actor is stuck while the pipeline plays to the end.
	std::this_thread::sleep_for(2s);
	const size_t from = rec->count();
	player.seekTo(1000);
	rec->open.store(true);
	CHECK(rec->waitFor(
			[](const Player::Snapshot &v) { return playing(v) && v.positionMs >= 1500 && v.positionMs < 4000; }, 10s, from));
	CHECK(!rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 0ms, from));
	CHECK(rec->last().epoch == epoch);
	// The real end is still reported.
	player.seekTo(DURATION_MS - 300);
	CHECK(rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 10s, from));
	player.releaseAsync();
	player.awaitReleased(10s);
}

// A window attached after the end: the replay starts with video at once, without a second restart.
TEST(replay_with_window_attached_after_end) {
	WindowedFakeSinks guard;
	Session s;
	REQUIRE(s.open());
	s.player.seekTo(DURATION_MS - 500);
	REQUIRE(s.rec->waitFor([](const Player::Snapshot &v) { return v.status == Status::Ended; }, 10s));
	const int nulls = nullTransitions.load();
	s.player.attachSurface(1);
	s.player.play();
	CHECK(s.rec->waitFor([](const Player::Snapshot &v) { return playing(v) && v.videoWidth == 160; }, 10s));
	CHECK(nullTransitions.load() == nulls);
}

// -- cast sessions ----------------------------------------------------------------------------------------------------

const std::string CAST_MEDIA = DIR + "/cast.mp4", CAST_MKV = DIR + "/cast.mkv";
const std::string CAST_SRT = DIR + "/cast.srt";
constexpr int CAST_WINDOW = 13; // segments ahead of the receiver at which the producer pauses

// 2 min of H.264 with a keyframe every 4 s and AAC.
bool makeCastMedia(const char *mux, const std::string &path) {
	if (g_file_test(path.c_str(), G_FILE_TEST_EXISTS)) return true;
	const std::string tmp = path + ".tmp";
	return render(std::string(mux) + " name=mux ! filesink location=" + tmp +
										" " VIDEO_SRC " ! openh264enc gop-size=40 scene-change-detection=false ! h264parse ! queue"
										" ! mux.video_0 appsrc name=a0 format=time caps=audio/x-raw,format=S16LE,rate=16000,channels=1,"
										"layout=interleaved ! audioconvert ! avenc_aac ! aacparse ! queue ! mux.audio_0",
								120'000, {{"a0", 0x10}}) &&
				 std::rename(tmp.c_str(), path.c_str()) == 0;
}

// The media in both containers; a cue at 9 s.
bool makeCastFixture() {
	g_mkdir_with_parents(DIR.c_str(), 0755);
	if (!g_file_set_contents(CAST_SRT.c_str(), "1\n00:00:09,000 --> 00:00:11,000\nNinth\n", -1, nullptr)) return false;
	return makeCastMedia("mp4mux", CAST_MEDIA) && makeCastMedia("matroskamux", CAST_MKV);
}

std::string readFile(const std::string &path) {
	gchar *data = nullptr;
	gsize size = 0;
	if (!g_file_get_contents(path.c_str(), &data, &size, nullptr)) return {};
	std::string s(data, size);
	g_free(data);
	return s;
}

struct CastSession : fermata::cast::CastCallback {
	std::mutex m;
	std::condition_variable cv;
	bool probed = false;
	fermata::cast::Probe probe;
	std::string ready, error;
	const std::string dir;
	std::shared_ptr<fermata::cast::CastPipeline> cast;

	explicit CastSession(const char *name) : dir(DIR + "/" + name) {
		g_mkdir_with_parents(dir.c_str(), 0755);
		for (const char *sub : {"video", "audio", "subs"}) g_unlink((dir + '/' + sub + "/playlist.m3u8").c_str());
		g_unlink((dir + "/master.m3u8").c_str());
		cast = std::make_shared<fermata::cast::CastPipeline>(
				std::shared_ptr<fermata::cast::CastCallback>(std::shared_ptr<void>(), this));
	}

	~CastSession() override {
		cast->releaseAsync();
		cast->awaitReleased(10s);
	}

	void onProbed(int64_t, const fermata::cast::Probe &p) override {
		set([&] {
			probe = p;
			probed = true;
		});
	}
	void onEvent(int64_t, fermata::cast::CastEvent type, const std::string &text) override {
		if (type == fermata::cast::CastEvent::Ready) set([&] { ready = text; });
	}
	void onError(int64_t, const fermata::policy::PlayerError &e) override {
		set([&] { error = e.message; });
	}

	template <typename F> void set(F &&f) {
		{
			std::lock_guard lock(m);
			f();
		}
		cv.notify_all();
	}

	bool open(const std::string &key, const std::string &uri = "file://" + CAST_MEDIA, int audio = 0) {
		cast->open(1, uri, {}, 0, key, {0, audio, "", ""}, {});
		std::unique_lock lock(m);
		return cv.wait_for(lock, 10s, [this] { return probed || !error.empty(); }) && error.empty();
	}

	void produce(int64_t startMs, const std::string &sub, int audio = 0) {
		cast->produce(2, {1, dir, startMs, {0, audio, sub, ""}});
	}

	bool awaitReady(std::chrono::milliseconds timeout) {
		std::unique_lock lock(m);
		return cv.wait_for(lock, timeout, [this] { return !ready.empty() || !error.empty(); }) && error.empty();
	}

	std::string playlist(const std::string &rendition) { return readFile(dir + '/' + rendition + "/playlist.m3u8"); }

	// Seconds the rendition lists.
	double listed(const std::string &rendition) {
		static constexpr std::string_view TAG = "#EXTINF:";
		const std::string p = playlist(rendition);
		double sum = 0;
		for (size_t i = p.find(TAG); i != std::string::npos; i = p.find(TAG, i + 1))
			sum += g_ascii_strtod(p.c_str() + i + TAG.size(), nullptr);
		return sum;
	}

	// Until the rendition lists segment n.
	bool awaitSegment(const std::string &rendition, int n, std::chrono::milliseconds timeout) {
		char name[32];
		g_snprintf(name, sizeof name, "segment%05d.", n);
		for (const auto end = std::chrono::steady_clock::now() + timeout; std::chrono::steady_clock::now() < end;
				 std::this_thread::sleep_for(20ms))
			if (playlist(rendition).find(name) != std::string::npos) return true;
		return false;
	}
};

TEST(cast_fixture) { REQUIRE(makeCastFixture()); }

// The receiver has not started yet when the producer pauses: every rendition must still list the start.
TEST(cast_renditions_share_the_window) {
	CastSession s("cast-window");
	REQUIRE(s.open("cast-window"));
	s.cast->addSubtitleStream(EXT, CAST_SRT, {}, "de");
	s.produce(10'000, EXT);
	REQUIRE(s.awaitReady(20s));
	REQUIRE(s.awaitSegment("video", CAST_WINDOW - 2, 20s));
	std::this_thread::sleep_for(1500ms); // paused by now, the subtitles follow each second
	const auto line = [](const std::string &p, const char *tag) {
		const size_t i = p.find(tag);
		return i == std::string::npos ? std::string() : p.substr(i, p.find('\n', i) - i);
	};
	for (const char *r : {"video", "audio", "subs"}) {
		const std::string p = s.playlist(r);
		CHECK(p.find("segment00000.") != std::string::npos);
		CHECK(line(p, "#EXT-X-TARGETDURATION") == "#EXT-X-TARGETDURATION:6");
	}
}

// Passed through video can only start at a keyframe: so does the session, without frames before its start.
TEST(cast_resumes_at_the_keyframe) {
	CastSession s("cast-resume");
	REQUIRE(s.open("cast-resume"));
	s.cast->addSubtitleStream(EXT, CAST_SRT, {}, "de");
	s.produce(10'000, EXT);
	REQUIRE(s.awaitReady(20s));
	CHECK(s.ready == "8000");
	CHECK(readFile(s.dir + "/subs/segment00000.vtt").find("00:00:01.000 --> 00:00:03.000") != std::string::npos);
	const std::string p = s.playlist("video"), segment = readFile(s.dir + "/video/segment00000.m4s");
	const size_t inf = p.find("#EXTINF:"), trun = segment.find("trun");
	REQUIRE(inf != std::string::npos && trun != std::string::npos && trun + 12 <= segment.size());
	const auto samples = GST_READ_UINT32_BE(segment.data() + trun + 8);
	CHECK(samples == std::lround(g_ascii_strtod(p.c_str() + inf + 8, nullptr) * 10));
}

// Matroska stores no DTS.
TEST(cast_passes_matroska_through) {
	CastSession s("cast-matroska");
	REQUIRE(s.open("cast-matroska", "file://" + CAST_MKV));
	s.cast->addSubtitleStream(EXT, CAST_SRT, {}, "de");
	s.produce(10'000, EXT);
	REQUIRE(s.awaitReady(20s));
	CHECK(s.ready == "8000");
}

// As hls_audio_on_first_collection: the picked rendition is cast, by a new pipeline and by the reused probed one.
void castHlsAudio(int64_t startMs) {
	if (!haveHlsFfmpeg()) return;
	REQUIRE(makeHlsAudioFixture());
	HttpServer server;
	REQUIRE(server.port > 0);
	const std::string uri = "http://127.0.0.1:" + std::to_string(server.port) + "/audio.m3u8";
	for (int audio : {1, 0}) {
		const size_t from = server.count();
		CastSession s("cast-hls-audio");
		REQUIRE(s.open("cast-hls-audio", uri, audio));
		REQUIRE(s.probe.audioTracks.size() == 2);
		const int ger = germanTrack(s.probe.audioTracks);
		REQUIRE(ger < 2);
		if (audio != ger) CHECK(!server.requested("/ger-", from, 0ms));
		s.produce(startMs, "", ger);
		REQUIRE(s.awaitReady(8s));
		CHECK(s.ready == std::to_string(startMs));
		CHECK(server.requested("/ger-", from, 0ms));
		CHECK(s.listed("audio") > 0);
		CHECK(s.listed("video") > 0);
	}
}

TEST(cast_hls_audio) { castHlsAudio(0); }

// hlsdemux2 reports selection before all pads are exposed: a resume seek must not deadlock with pad-added.
TEST(cast_hls_resumes_mid_stream) { castHlsAudio(10'000); }

TEST(cast_waits_for_generated_cues) {
	CastSession s("cast-generated");
	s.cast->transcribe("/stub/every", "", "de", false, 3000);
	REQUIRE(s.open("cast-generated"));
	s.produce(0, "gen");
	REQUIRE(s.awaitReady(20s));
	REQUIRE(s.awaitSegment("subs", 8, 30s));
	for (int i = 0; i < 9; i++)
		CHECK(readFile(s.dir + "/subs/segment0000" + std::to_string(i) + ".vtt").find("cue") != std::string::npos);
}

// The receiver joins at the end of the longest playlist: the audio, slowed down by its transcription, must be there.
// Decoded AV1 runs ahead of it, unlike passed through video.
TEST(cast_video_waits_for_transcribed_audio) {
	const std::string path = DIR + "/cast-av1.webm";
	if (!g_file_test(path.c_str(), G_FILE_TEST_EXISTS)) {
		const std::string cmd = "ffmpeg -nostdin -loglevel error -y -f lavfi -i testsrc2=s=160x120:r=30"
														" -f lavfi -i sine=440 -t 60 -c:v libsvtav1 -preset 12 -g 120 -c:a libopus -f webm " +
														path + ".tmp";
		gint status = 0;
		if (!g_spawn_command_line_sync(cmd.c_str(), nullptr, nullptr, &status, nullptr) || status) {
			std::fprintf(stderr, "Skipping the AV1 cast: no ffmpeg with libsvtav1\n");
			return;
		}
		REQUIRE(std::rename((path + ".tmp").c_str(), path.c_str()) == 0);
	}
	CastSession s("cast-lead");
	s.cast->transcribe("/stub/every", "", "de", false, 3000);
	REQUIRE(s.open("cast-lead", "file://" + path));
	s.produce(0, "gen");
	double lead = 0, audio = 0;
	for (const auto end = std::chrono::steady_clock::now() + 20s; audio < 24 && std::chrono::steady_clock::now() < end;
			 std::this_thread::sleep_for(20ms)) {
		const double video = s.listed("video");
		audio = s.listed("audio");
		lead = std::max(lead, video - audio);
	}
	CHECK(audio >= 23);
	CHECK(lead <= 13); // a target duration and the segment being written
	for (int i = 0; i < 2; i++)
		CHECK(readFile(s.dir + "/subs/segment0000" + std::to_string(i) + ".vtt").find("cue") != std::string::npos);
}

TEST(cast_waits_for_translated_cues) {
	CastSession s("cast-translated");
	const std::string track = "tr:" + EXT + ":ru";
	REQUIRE(s.open("cast-translated"));
	s.produce(0, track);
	CHECK(!s.awaitReady(1500ms));
	s.cast->addCues(track, {{1000, 2000, "early"}, {13'000, 14'000, "late"}});
	REQUIRE(s.awaitReady(5s));
	CHECK(readFile(s.dir + "/subs/segment00000.vtt").find("early") != std::string::npos);
}

} // namespace

int main() {
	g_setenv("FERMATA_TEST_FAKE_SINKS", "1", TRUE);
	fermata_platform_init_gstreamer(); // the players' runtime init calls it again: gst_init is then a no-op
	// Kept for the process lifetime: the hook holds it.
	g_object_new(null_tracer_get_type(), nullptr);
	std::erase_if(test::cases(), [](const auto &c) { return !g_str_has_prefix(c.name, "hls_subtitle"); });
	return test::run();
}
