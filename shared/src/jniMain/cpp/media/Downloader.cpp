#include <algorithm>
#include <atomic>
#include <climits>
#include <cstring>
#include <functional>
#include <iterator>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

#include <gst/app/gstappsink.h>
#include <gst/base/gstaggregator.h>
#include <gst/gst.h>
#include <jni.h>

#include "ai/stt/TranscriberFactory.h"
#include "ai/translate/Translator.h"
#include "base/JniUtils.h"
#include "base/Log.h"
#include "base/Runtime.h"
#include "base/Utils.h"
#include "fs/Fs.h"
#include "subtitles/BurnIn.h"
#include "subtitles/SubtitleOverlay.h"

extern "C" GstPadProbeReturn fermata_join_cue_lines(GstPad *, GstPadProbeInfo *, gpointer);
void fermata_set_http_headers(GstElement *, const std::vector<std::string> &);

namespace {
using fermata::subs::CueStore;
using fermata::subs::SubtitleOverlay;

constexpr GstClockTime POLL = 100 * GST_MSECOND;
constexpr gint64 PROGRESS_US = 250 * G_TIME_SPAN_MILLISECOND;
constexpr gint64 PROBE_US = 20 * G_TIME_SPAN_SECOND;
constexpr gint64 GATE_US = 15 * G_TIME_SPAN_SECOND; // uridecodebin3 has no no-more-pads: bounds the wait for pads
constexpr GstClockTime GAP_LAG = GST_SECOND;
constexpr unsigned RATE = 16000;
// Whisper costs about the same per pass up to its 30 s window, so offline passes are longer than in playback.
constexpr size_t CHUNK_SEC = 10;

template <typename T> using Ref = std::unique_ptr<T, void (*)(gpointer)>;

// Kotlin passes a file path, a Fs.h URI or fd://N of a descriptor it keeps open during the call.
bool isFd(const std::string &file) { return file.rfind("fd://", 0) == 0; }

std::string uriOf(const std::string &file) {
	if (isFd(file) || fermata::fs::find(file)) return file;
	gchar *u = gst_filename_to_uri(file.c_str(), nullptr);
	std::string r = u ? u : "";
	g_free(u);
	return r;
}

const char *sinkFactory(const std::string &file) {
	return isFd(file) ? "fdsink" : fermata::fs::find(file) ? "fermatafssink" : "filesink";
}

// Sets the file of the sinkFactory element. A seekable fd lets matroskamux finalize the header.
void setFile(GstElement *sink, const std::string &file) {
	if (isFd(file)) g_object_set(sink, "fd", std::stoi(file.substr(5)), nullptr);
	else g_object_set(sink, "location", file.c_str(), nullptr);
}

// Caps of the sink pad templates of the factory.
GstCaps *sinkCaps(const char *factory) {
	GstCaps *caps = gst_caps_new_empty();
	if (GstElementFactory *f = gst_element_factory_find(factory)) {
		for (const GList *l = gst_element_factory_get_static_pad_templates(f); l; l = l->next)
			if (auto *t = static_cast<GstStaticPadTemplate *>(l->data); t->direction == GST_PAD_SINK)
				caps = gst_caps_merge(caps, gst_static_caps_get(&t->static_caps));
		gst_object_unref(f);
	}
	return caps;
}

// Subtitles convertible to SubRip.
const GstCaps *textCaps() {
	static GstCaps *const caps = gst_caps_merge(gst_caps_from_string("text/x-raw"), sinkCaps("subparse"));
	return caps;
}

// What uridecodebin3 exposes undecoded: Matroska formats (a parser fixes stream-format and alignment) and SubRip text.
const GstCaps *storable() {
	static GstCaps *const caps = [] {
		GstCaps *mkv = gst_caps_make_writable(sinkCaps("matroskamux"));
		for (guint i = 0; i < gst_caps_get_size(mkv); ++i)
			gst_structure_remove_fields(gst_caps_get_structure(mkv, i), "stream-format", "alignment", nullptr);
		return gst_caps_merge(mkv, gst_caps_ref(const_cast<GstCaps *>(textCaps())));
	}();
	return caps;
}

// storable() with the video decoded.
const GstCaps *burnable() {
	static GstCaps *const caps = [] {
		GstCaps *c = gst_caps_copy(storable());
		for (guint i = gst_caps_get_size(c); i-- > 0;)
			if (const char *n = gst_structure_get_name(gst_caps_get_structure(c, i));
					(g_str_has_prefix(n, "video/") || g_str_has_prefix(n, "image/")) && !g_str_equal(n, "video/x-raw"))
				gst_caps_remove_structure(c, i);
		return c;
	}();
	return caps;
}

GstCaps *padCaps(GstPad *pad) {
	GstCaps *caps = gst_pad_get_current_caps(pad);
	return caps ? caps : gst_pad_query_caps(pad, nullptr);
}

const char *mediaType(const GstCaps *caps) {
	return gst_caps_is_empty(caps) || gst_caps_is_any(caps) ? ""
																													: gst_structure_get_name(gst_caps_get_structure(caps, 0));
}

// Links pad to target through a parser keeping the media type, if any: h264parse, aacparse etc. turn demuxer output
// into the stream-format and alignment Matroska takes, and complete the caps and tags.
bool connect(GstBin *bin, GstPad *pad, const GstCaps *caps, GstPad *target) {
	GstElement *parser = nullptr;
	if (const char *type = mediaType(caps); *type) {
		GstCaps *same = gst_caps_new_empty_simple(type);
		GList *all = gst_element_factory_list_get_elements(GST_ELEMENT_FACTORY_TYPE_PARSER, GST_RANK_MARGINAL);
		GList *in = gst_element_factory_list_filter(all, caps, GST_PAD_SINK, FALSE);
		GList *fit = g_list_sort(gst_element_factory_list_filter(in, same, GST_PAD_SRC, FALSE),
														 gst_plugin_feature_rank_compare_func);
		if (fit) parser = gst_element_factory_create(GST_ELEMENT_FACTORY(fit->data), nullptr);
		gst_plugin_feature_list_free(fit);
		gst_plugin_feature_list_free(in);
		gst_plugin_feature_list_free(all);
		gst_caps_unref(same);
	}
	if (!parser) return gst_pad_link(pad, target) == GST_PAD_LINK_OK;
	gst_bin_add(bin, parser);
	GstPad *in = gst_element_get_static_pad(parser, "sink");
	GstPad *out = gst_element_get_static_pad(parser, "src");
	const bool ok = gst_pad_link(out, target) == GST_PAD_LINK_OK && gst_pad_link(pad, in) == GST_PAD_LINK_OK;
	gst_object_unref(in);
	gst_object_unref(out);
	gst_element_sync_state_with_parent(parser);
	return ok;
}

jobjectArray array(JNIEnv *env, const std::vector<std::string> &v) {
	jclass c = env->FindClass("java/lang/String");
	jobjectArray a = env->NewObjectArray(static_cast<jsize>(v.size()), c, nullptr);
	env->DeleteLocalRef(c);
	for (jsize i = 0; i < static_cast<jsize>(v.size()); ++i) {
		jstring s = jni::toJString(env, v[i]);
		env->SetObjectArrayElement(a, i, s);
		env->DeleteLocalRef(s);
	}
	return a;
}

// AtomicLongArray shared with Kotlin: [0] stop request, [1] percent, [2] bytes written.
struct Ctl {
	JNIEnv *const env;
	jobject values;
	jmethodID getId;
	jmethodID setId;

	Ctl(JNIEnv *env, jobject values) : env(env), values(values) {
		jclass c = env->GetObjectClass(values);
		getId = env->GetMethodID(c, "get", "(I)J");
		setId = env->GetMethodID(c, "set", "(IJ)V");
		env->DeleteLocalRef(c);
	}

	[[nodiscard]] jlong get(jint i) const { return env->CallLongMethod(values, getId, i); }
	void set(jint i, jlong v) const { env->CallVoidMethod(values, setId, i, v); }
};

// What streaming threads may touch; destroying it stops them first.
struct Pipeline {
	GstElement *const bin = [] {
		fermata::runtime::init();
		return gst_pipeline_new(nullptr);
	}();
	std::atomic<bool> hls{false};
	guint bitrate = 0;													 // pins the HLS variant
	std::vector<std::string> headers;						 // HTTP request name/value pairs
	std::function<bool(GstStream *)> wanted;		 // streams to select, see Session::select
	std::mutex tagsLock;												 // guards tags
	std::map<std::string, Ref<GstTagList>> tags; // language and name of the HLS renditions by stream id

	~Pipeline() {
		gst_element_set_state(bin, GST_STATE_NULL);
		gst_object_unref(bin);
	}
};

// Pipeline reading uri with uridecodebin3. Kotlin calls in runInterruptible, so a thread interrupt aborts the waits.
struct Session : Pipeline {
	JNIEnv *const env;
	GstElement *const src = make("uridecodebin3");
	const Ref<GstBus> bus{gst_element_get_bus(bin), gst_object_unref};
	jobject thread;
	jmethodID isInterrupted;

	Session(JNIEnv *env, const std::string &uri) : env(env) {
		g_object_set(src, "uri", uri.c_str(), nullptr);
		g_signal_connect(bin, "deep-element-added", G_CALLBACK(+[](GstBin *, GstBin *, GstElement *e, Session *s) {
											 GstElementFactory *f = gst_element_get_factory(e);
											 const char *type = f ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(f)) : nullptr;
											 if (!g_strcmp0(type, "souphttpsrc")) fermata_set_http_headers(e, s->headers);
											 if (g_strcmp0(type, "hlsdemux2")) return;
											 s->hls = true;
											 if (s->bitrate)
												 g_object_set(e, "start-bitrate", s->bitrate, "min-bitrate", s->bitrate, "max-bitrate",
																			s->bitrate, nullptr);
										 }),
										 this);
		jclass c = env->FindClass("java/lang/Thread");
		thread = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "currentThread", "()Ljava/lang/Thread;"));
		isInterrupted = env->GetMethodID(c, "isInterrupted", "()Z");
		env->DeleteLocalRef(c);
	}

	GstElement *make(const char *factory) {
		GstElement *e = gst_element_factory_make(factory, nullptr);
		if (!e) throw std::runtime_error(std::string("Missing GStreamer element ") + factory);
		gst_bin_add(GST_BIN(bin), e);
		return e;
	}

	// decodebin3 keeps select-stream to itself when upstream selects: adaptive demuxers then pick one stream per type,
	// unless their collection message is answered synchronously. It is also the last moment for the tags of the HLS
	// renditions: decodebin3 replaces them with the data ones.
	void select(std::function<bool(GstStream *)> w) {
		wanted = std::move(w);
		gst_bus_set_sync_handler(
				bus.get(),
				[](GstBus *, GstMessage *m, gpointer data) {
					if (GST_MESSAGE_TYPE(m) != GST_MESSAGE_STREAM_COLLECTION) return GST_BUS_PASS;
					GstElement *e = GST_ELEMENT(GST_MESSAGE_SRC(m));
					GstQuery *q = gst_query_new_selectable();
					gboolean selectable = FALSE;
					if (gst_element_query(e, q)) gst_query_parse_selectable(q, &selectable);
					gst_query_unref(q);
					if (!selectable) return GST_BUS_PASS;
					auto *s = static_cast<Session *>(data);
					GstStreamCollection *c;
					gst_message_parse_stream_collection(m, &c);
					GList *ids = nullptr;
					{
						std::lock_guard l(s->tagsLock);
						for (guint i = 0, n = gst_stream_collection_get_size(c); i < n; ++i) {
							GstStream *st = gst_stream_collection_get_stream(c, i);
							const char *sid = gst_stream_get_stream_id(st);
							if (!sid || !s->wanted(st)) continue;
							ids = g_list_prepend(ids, const_cast<gchar *>(sid));
							if (!s->hls || s->tags.count(sid)) continue;
							GstTagList *t = gst_stream_get_tags(st);
							t = t ? gst_tag_list_make_writable(t) : gst_tag_list_new_empty();
							gchar *lang = nullptr;
							gst_tag_list_get_string(t, GST_TAG_LANGUAGE_CODE, &lang);
							// hlsdemux2 keeps the NAME of a rendition in its stream id only.
							if (const std::string_view name = hlsRenditionName(
											sid, std::string("/") + gst_stream_type_get_name(gst_stream_get_stream_type(st)) + "-",
											lang ? lang : "");
									!name.empty() && !gst_tag_list_get_tag_size(t, GST_TAG_TITLE))
								gst_tag_list_add(t, GST_TAG_MERGE_REPLACE, GST_TAG_TITLE, std::string(name).c_str(), nullptr);
							g_free(lang);
							if (gst_tag_list_is_empty(t)) gst_tag_list_unref(t);
							else s->tags.try_emplace(sid, t, [](gpointer t) { gst_tag_list_unref(static_cast<GstTagList *>(t)); });
						}
					}
					if (ids) gst_element_send_event(e, gst_event_new_select_streams(ids));
					g_list_free(ids);
					gst_object_unref(c);
					return GST_BUS_PASS;
				},
				this, nullptr);
	}

	// HLS rendition tags of the stream or null, kept until the pipeline is destroyed.
	GstTagList *renditionTags(const std::string &sid) {
		std::lock_guard l(tagsLock);
		const auto it = tags.find(sid);
		return it == tags.end() ? nullptr : it->second.get();
	}

	// Pops a bus message within timeout: its type, or UNKNOWN if none. Throws on an error or a thread interrupt.
	GstMessageType poll(GstClockTime timeout) {
		if (env->CallBooleanMethod(thread, isInterrupted)) {
			jclass c = env->FindClass("java/lang/InterruptedException");
			env->ThrowNew(c, nullptr);
			env->DeleteLocalRef(c);
			throw std::runtime_error("interrupted");
		}
		GstMessage *msg = gst_bus_timed_pop(bus.get(), timeout);
		if (!msg) return GST_MESSAGE_UNKNOWN;
		const GstMessageType type = GST_MESSAGE_TYPE(msg);
		if (type == GST_MESSAGE_ERROR) {
			GError *err = nullptr;
			gchar *debug = nullptr;
			gst_message_parse_error(msg, &err, &debug);
			const std::string text = err->message;
			LOG_E("%s: %s (%s)", GST_OBJECT_NAME(GST_MESSAGE_SRC(msg)), err->message, debug ? debug : "");
			g_error_free(err);
			g_free(debug);
			gst_message_unref(msg);
			throw std::runtime_error(text);
		}
		gst_message_unref(msg);
		return type;
	}

	GstStateChangeReturn start(GstState state) {
		const GstStateChangeReturn r = gst_element_set_state(bin, state);
		if (r != GST_STATE_CHANGE_FAILURE) return r;
		while (poll(0) != GST_MESSAGE_UNKNOWN) {}
		throw std::runtime_error("Failed to start the pipeline");
	}
};

struct Kind {
	GstStreamType type;
	const char *id;
	const char *codec;
};
constexpr Kind KINDS[]{{GST_STREAM_TYPE_VIDEO, "V", GST_TAG_VIDEO_CODEC},
											 {GST_STREAM_TYPE_AUDIO, "A", GST_TAG_AUDIO_CODEC},
											 {GST_STREAM_TYPE_TEXT, "S", GST_TAG_SUBTITLE_CODEC}};

bool media(GstStream *st) {
	return std::any_of(std::begin(KINDS), std::end(KINDS),
										 [st](const Kind &k) { return gst_stream_get_stream_type(st) & k.type; });
}

// Prerolls every stream, parsed but not decoded, into fakesinks.
struct Probe {
	std::mutex lock; // guards the state below, written by streaming threads
	Ref<GstStreamCollection> collection{nullptr, gst_object_unref};
	std::vector<std::pair<std::string, GstElement *>> sinks; // stream id, fakesink of the pipeline
	Session s;																							 // last: stops the streaming threads first

	Probe(JNIEnv *env, const std::string &uri) : s(env, uri) {
		g_object_set(s.src, "caps", storable(), nullptr);
		s.select(media);
		g_signal_connect(s.src, "select-stream",
										 G_CALLBACK(+[](GstElement *, GstStreamCollection *c, GstStream *, Probe *p) -> gint {
											 std::lock_guard l(p->lock);
											 if (p->collection.get() != c) p->collection.reset(GST_STREAM_COLLECTION(gst_object_ref(c)));
											 return 1;
										 }),
										 this);
		g_signal_connect(s.src, "pad-added", G_CALLBACK(+[](GstElement *, GstPad *pad, Probe *p) {
											 GstCaps *caps = padCaps(pad);
											 const char *type = mediaType(caps);
											 GstElement *sink = gst_element_factory_make("fakesink", nullptr);
											 // Sparse subtitles must not hold the preroll.
											 g_object_set(sink, "sync", FALSE, "async",
																		g_str_has_prefix(type, "video/") || g_str_has_prefix(type, "audio/"), nullptr);
											 gst_bin_add(GST_BIN(p->s.bin), sink);
											 gst_element_sync_state_with_parent(sink);
											 GstPad *in = gst_element_get_static_pad(sink, "sink");
											 connect(GST_BIN(p->s.bin), pad, caps, in);
											 gst_object_unref(in);
											 gst_caps_unref(caps);
											 gchar *sid = gst_pad_get_stream_id(pad);
											 std::lock_guard l(p->lock);
											 p->sinks.emplace_back(sid ? sid : "", sink);
											 g_free(sid);
										 }),
										 this);
	}

	GstElement *sink(const char *sid) const { // lock held
		const auto it = std::find_if(sinks.begin(), sinks.end(), [sid](const auto &s) { return s.first == sid; });
		return it == sinks.end() ? nullptr : it->second;
	}

	// Every audio and video stream reached its sink, so its caps and tags are final.
	bool ready() {
		std::lock_guard l(lock);
		if (!collection) return false;
		for (guint i = 0, n = gst_stream_collection_get_size(collection.get()); i < n; ++i) {
			GstStream *st = gst_stream_collection_get_stream(collection.get(), i);
			if (!(gst_stream_get_stream_type(st) & (GST_STREAM_TYPE_AUDIO | GST_STREAM_TYPE_VIDEO))) continue;
			const char *sid = gst_stream_get_stream_id(st);
			GstElement *e = sid ? sink(sid) : nullptr;
			GstSample *last = nullptr;
			if (e) g_object_get(e, "last-sample", &last, nullptr);
			if (!last) return false;
			gst_sample_unref(last);
		}
		return true;
	}

	// Appends id, kind, lang, codec, name, width, height, bitrate and text of every stream; false without streams.
	bool describe(std::vector<std::string> &out) {
		std::lock_guard l(lock);
		if (!collection) return false;
		for (guint i = 0, n = gst_stream_collection_get_size(collection.get()); i < n; ++i) {
			GstStream *st = gst_stream_collection_get_stream(collection.get(), i);
			const GstStreamType type = gst_stream_get_stream_type(st);
			const char *sid = gst_stream_get_stream_id(st);
			const auto kind =
					std::find_if(std::begin(KINDS), std::end(KINDS), [type](const Kind &k) { return type & k.type; });
			if (!sid || kind == std::end(KINDS)) continue;
			GstElement *e = sink(sid);
			GstPad *pad = e ? gst_element_get_static_pad(e, "sink") : nullptr;
			GstCaps *caps = pad ? gst_pad_get_current_caps(pad) : nullptr;
			if (!caps) caps = gst_stream_get_caps(st);
			GstTagList *tags = gst_stream_get_tags(st);
			tags = tags ? gst_tag_list_make_writable(tags) : gst_tag_list_new_empty();
			for (guint j = 0; GstEvent *ev = pad ? gst_pad_get_sticky_event(pad, GST_EVENT_TAG, j) : nullptr; ++j) {
				GstTagList *t;
				gst_event_parse_tag(ev, &t);
				gst_tag_list_insert(tags, t, GST_TAG_MERGE_KEEP);
				gst_event_unref(ev);
			}
			if (const GstTagList *r = s.renditionTags(sid)) gst_tag_list_insert(tags, r, GST_TAG_MERGE_REPLACE);
			const auto tag = [tags](const char *name) {
				const gchar *v = nullptr;
				return std::string(gst_tag_list_peek_string_index(tags, name, 0, &v) && v ? v : "");
			};
			const GstStructure *format = caps && *mediaType(caps) ? gst_caps_get_structure(caps, 0) : nullptr;
			const std::string lang = tag(GST_TAG_LANGUAGE_CODE);
			std::string codec = tag(kind->codec);
			if (codec.empty()) codec = tag(GST_TAG_CODEC);
			if (codec.empty() && format) codec = gst_structure_get_name(format);
			const std::string name = tag(GST_TAG_TITLE);
			gint width = 0, height = 0;
			guint bitrate = 0;
			if (format) {
				gst_structure_get_int(format, "width", &width);
				gst_structure_get_int(format, "height", &height);
			}
			if (!gst_tag_list_get_uint(tags, GST_TAG_BITRATE, &bitrate))
				gst_tag_list_get_uint(tags, GST_TAG_NOMINAL_BITRATE, &bitrate);
			// Demuxers may announce subtitles before their caps are known, which are mostly text.
			const bool text = kind->type == GST_STREAM_TYPE_TEXT && (!format || gst_caps_can_intersect(caps, textCaps()));
			out.insert(out.end(), {sid, kind->id, lang, codec, name, std::to_string(width), std::to_string(height),
														 std::to_string(bitrate), text ? "1" : "0"});
			gst_tag_list_unref(tags);
			if (caps) gst_caps_unref(caps);
			if (pad) gst_object_unref(pad);
		}
		return true;
	}
};

// Remuxes the selected streams, text subtitles to SubRip. Burning remuxes every stream, the video decoded with the
// cues rendered as the player renders them and encoded as for casting.
struct Remux {
	const std::set<std::string> ids;
	const std::map<std::string, std::string> subs; // stream id: SubRip file
	const bool video;															 // any video stream: hlsdemux2 picks the variant by bitrate
	SubtitleOverlay *const burn;									 // set to burn, outlives the pipeline
	std::mutex lock;															 // guards the state below, used by streaming threads
	Ref<GstStreamCollection> collection{nullptr, gst_object_unref};
	gint64 since = 0;		 // when the collection arrived
	size_t expected = 0; // selected streams of the collection
	// Linked decodebin3 pads, with the probe holding their data until all are linked: the Matroska header is
	// written on the first data and cannot take later tracks.
	struct Held {
		Ref<GstPad> pad;
		gulong probe;
		std::string sid;
	};
	std::vector<Held> pads;
	bool open = false; // the probes are removed
	// Muxed subtitle pads and the running time of their last gap. matroskamux waits for data on every pad, while the
	// demuxer may emit the next cue or gap of such a sparse stream only beyond what decodebin3's multiqueue lets it read.
	struct Sparse {
		GstAggregatorPad *pad;
		GstClockTime gap;
	};
	std::vector<Sparse> sparse;
	Session s; // last: stops the streaming threads first
	GstElement *const mux = s.make("matroskamux");
	GstElement *const out;

	Remux(JNIEnv *env, const std::string &uri, std::set<std::string> ids, std::map<std::string, std::string> subs,
				guint bitrate, const std::string &mkv, SubtitleOverlay *burn = nullptr)
			: ids(std::move(ids)), subs(std::move(subs)), video(bitrate), burn(burn), s(env, uri),
				out(s.make(sinkFactory(mkv))) {
		s.bitrate = bitrate;
		g_object_set(s.src, "caps", burn ? burnable() : storable(), nullptr);
		setFile(out, mkv);
		if (!gst_element_link(mux, out)) throw std::runtime_error("Failed to link matroskamux");
		// The audio and video pads queue up to 2 * GAP_LAG, so their data reaches the mux ahead of the subtitle gaps they
		// send, GAP_LAG behind them: the demuxer has emitted every cue before that.
		g_object_set(mux, "latency", 2 * GAP_LAG, nullptr);
		g_signal_connect(mux, "pad-added", G_CALLBACK(+[](GstElement *, GstPad *pad, Remux *r) { // from link: lock held
											 if (g_str_has_prefix(GST_PAD_NAME(pad), "subtitle_"))
												 r->sparse.push_back({GST_AGGREGATOR_PAD(pad), 0});
											 else
												 gst_pad_add_probe(
														 pad, GST_PAD_PROBE_TYPE_BUFFER,
														 [](GstPad *pad, GstPadProbeInfo *info, gpointer data) {
															 auto *r = static_cast<Remux *>(data);
															 std::unique_lock l(r->lock);
															 if (r->sparse.empty()) return GST_PAD_PROBE_OK;
															 const auto running = [](GstAggregatorPad *p, GstClockTime t, bool to) {
																 GST_OBJECT_LOCK(p);
																 const GstClockTime v =
																		 p->segment.format != GST_FORMAT_TIME ? GST_CLOCK_TIME_NONE
																		 : to ? gst_segment_to_running_time(&p->segment, GST_FORMAT_TIME, t)
																					: gst_segment_position_from_running_time(&p->segment, GST_FORMAT_TIME, t);
																 GST_OBJECT_UNLOCK(p);
																 return v;
															 };
															 const GstClockTime t =
																	 running(GST_AGGREGATOR_PAD(pad),
																					 GST_BUFFER_DTS_OR_PTS(GST_PAD_PROBE_INFO_BUFFER(info)), true);
															 if (!GST_CLOCK_TIME_IS_VALID(t) || t <= GAP_LAG) return GST_PAD_PROBE_OK;
															 std::vector<std::pair<GstPad *, GstClockTime>> gaps;
															 for (Sparse &sp : r->sparse) {
																 if (sp.gap >= t - GAP_LAG || gst_aggregator_pad_has_buffer(sp.pad) ||
																		 gst_aggregator_pad_is_eos(sp.pad))
																	 continue;
																 const GstClockTime pos = running(sp.pad, t - GAP_LAG, false);
																 // Sent with the pad's stream lock, unless its streaming thread holds it, maybe blocked
																 // in the mux: the next buffer retries. The gap is queued by the mux without waiting.
																 if (!GST_CLOCK_TIME_IS_VALID(pos) || !GST_PAD_STREAM_TRYLOCK(sp.pad)) continue;
																 sp.gap = t - GAP_LAG;
																 gaps.emplace_back(GST_PAD(sp.pad), pos);
															 }
															 l.unlock();
															 for (const auto &[p, pos] : gaps) {
																 GstEvent *gap = gst_event_new_gap(pos, 0);
																 gst_event_set_gap_flags(gap, GST_GAP_FLAG_MISSING_DATA); // not written to the file
																 gst_pad_send_event(p, gap);
																 GST_PAD_STREAM_UNLOCK(p);
															 }
															 return GST_PAD_PROBE_OK;
														 },
														 r, nullptr);
										 }),
										 this);
		s.select([this](GstStream *st) { return wanted(st); });
		g_signal_connect(s.src, "select-stream",
										 G_CALLBACK(+[](GstElement *, GstStreamCollection *c, GstStream *st, Remux *r) -> gint {
											 std::lock_guard l(r->lock);
											 if (r->collection.get() != c) {
												 r->collection.reset(GST_STREAM_COLLECTION(gst_object_ref(c)));
												 r->since = g_get_monotonic_time();
												 r->expected = 0;
												 for (guint i = 0, n = gst_stream_collection_get_size(c); i < n; ++i) {
													 GstStream *w = gst_stream_collection_get_stream(c, i);
													 if (!r->wanted(w)) continue;
													 ++r->expected;
													 // decodebin3 would decode it, refused below, or drop it if it has no decoder: fail now.
													 GstCaps *caps = gst_stream_get_caps(w);
													 if (const char *type = caps ? mediaType(caps) : "";
															 *type && gst_caps_is_fixed(caps) && !(r->burn && g_str_has_prefix(type, "video/")) &&
															 !gst_caps_can_intersect(caps, storable()))
														 GST_ELEMENT_ERROR(r->mux, STREAM, FORMAT, ("Cannot remux %s", type), (nullptr));
													 if (caps) gst_caps_unref(caps);
												 }
											 }
											 return r->wanted(st);
										 }),
										 this);
		g_signal_connect(s.src, "pad-added", G_CALLBACK(+[](GstElement *, GstPad *pad, Remux *r) {
											 std::lock_guard l(r->lock);
											 // Late streams, e.g. from a later HLS collection, cannot join the written header.
											 if (r->open) {
												 GstElement *sink = gst_element_factory_make("fakesink", nullptr);
												 g_object_set(sink, "sync", FALSE, "async", FALSE, nullptr);
												 gst_bin_add(GST_BIN(r->s.bin), sink);
												 gst_element_sync_state_with_parent(sink);
												 GstPad *in = gst_element_get_static_pad(sink, "sink");
												 gst_pad_link(pad, in);
												 gst_object_unref(in);
												 return;
											 }
											 // Pads of HLS renditions get their caps, which pick the link, after being added.
											 const gulong hold = gst_pad_add_probe(
													 pad, GstPadProbeType(GST_PAD_PROBE_TYPE_BLOCK | GST_PAD_PROBE_TYPE_DATA_DOWNSTREAM),
													 [](GstPad *pad, GstPadProbeInfo *info, gpointer data) {
														 if (!(info->type & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM)) return GST_PAD_PROBE_OK;
														 auto *r = static_cast<Remux *>(data);
														 std::lock_guard l(r->lock);
														 if (gst_pad_is_linked(pad)) return GST_PAD_PROBE_PASS;
														 if (GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info)) == GST_EVENT_CAPS)
															 r->link(*std::find_if(r->pads.begin(), r->pads.end(),
																										 [pad](const Held &h) { return h.pad.get() == pad; }));
														 return GST_PAD_PROBE_DROP; // sticky events stay pending until linked
													 },
													 r, nullptr);
											 gchar *sid = gst_pad_get_stream_id(pad);
											 r->pads.push_back(
													 {Ref<GstPad>(GST_PAD(gst_object_ref(pad)), gst_object_unref), hold, sid ? sid : ""});
											 g_free(sid);
											 if (gst_pad_has_current_caps(pad)) r->link(r->pads.back());
										 }),
										 this);
		// decodebin3 decodes what Matroska cannot store, remuxing must not re-encode it but the burnt video. hlsdemux2 and
		// the SubRip writers decode WebVTT with subparse.
		g_signal_connect(s.bin, "deep-element-added", G_CALLBACK(+[](GstBin *, GstBin *parent, GstElement *e, Remux *r) {
											 GstElementFactory *f = gst_element_get_factory(e);
											 if (!f) return;
											 GstElementFactory *pf = gst_element_get_factory(GST_ELEMENT(parent));
											 const bool sub = r->s.hls && g_str_equal(GST_OBJECT_NAME(f), "subparse");
											 const char *klass = gst_element_factory_get_metadata(f, GST_ELEMENT_METADATA_KLASS);
											 if (!sub && !(pf && g_str_equal(GST_OBJECT_NAME(pf), "decodebin3") && strstr(klass, "Decoder") &&
																		 !(r->burn && strstr(klass, "Video"))))
												 return;
											 GstPad *pad = gst_element_get_static_pad(e, "sink");
											 if (sub)
												 gst_pad_add_probe(pad, GST_PAD_PROBE_TYPE_BUFFER, fermata_join_cue_lines, nullptr, nullptr);
											 else
												 gst_pad_add_probe(
														 pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
														 [](GstPad *pad, GstPadProbeInfo *info, gpointer) {
															 GstEvent *ev = GST_PAD_PROBE_INFO_EVENT(info);
															 if (GST_EVENT_TYPE(ev) != GST_EVENT_CAPS) return GST_PAD_PROBE_OK;
															 GstCaps *caps;
															 gst_event_parse_caps(ev, &caps);
															 GST_ELEMENT_ERROR(GST_PAD_PARENT(pad), STREAM, CODEC_NOT_FOUND,
																								 ("Matroska cannot store %s", mediaType(caps)), (nullptr));
															 return GST_PAD_PROBE_DROP;
														 },
														 nullptr, nullptr);
											 gst_object_unref(pad);
										 }),
										 this);
	}

	bool wanted(GstStream *st) const {
		const char *sid = gst_stream_get_stream_id(st);
		return (burn && media(st)) || (video && gst_stream_get_stream_type(st) & GST_STREAM_TYPE_VIDEO) ||
					 (sid && ids.count(sid));
	}

	void release() { // lock held
		for (Held &h : pads) gst_pad_remove_probe(h.pad.get(), h.probe);
		open = true;
	}

	// Opens the gate once the collection had time to expose its streams; throws if a selected one is missing.
	void checkGate() {
		std::lock_guard l(lock);
		if (open || !collection || g_get_monotonic_time() - since < GATE_US) return;
		std::string missing;
		for (guint i = 0, n = gst_stream_collection_get_size(collection.get()); i < n; ++i) {
			GstStream *st = gst_stream_collection_get_stream(collection.get(), i);
			const char *sid = gst_stream_get_stream_id(st);
			if (sid && wanted(st) && std::none_of(pads.begin(), pads.end(), [sid](const Held &h) {
						return h.sid == sid && gst_pad_is_linked(h.pad.get());
					}))
				missing += (missing.empty() ? "" : ", ") + std::string(sid);
		}
		if (!missing.empty()) throw std::runtime_error("No data for the streams " + missing);
		release();
	}

	// Links the held pad by its caps; opens the gate once the selected streams are linked. Lock held.
	void link(const Held &h) {
		GstPad *pad = h.pad.get();
		GstCaps *caps = padCaps(pad);
		const char *type = mediaType(caps);
		const auto sub = subs.find(h.sid);
		GstPad *target = nullptr;
		const char *fail = "Cannot remux";
		bool markup = false; // relabelled utf8
		if (burn && g_str_has_prefix(type, "video/")) {
			fail = "Cannot decode";
			if (g_str_equal(type, "video/x-raw")) {
				fail = "No H.264 encoder for";
				GstElement *filter = gst_element_factory_make("capsfilter", nullptr);
				GstElement *overlay = gst_element_factory_make("overlaycomposition", nullptr);
				std::vector<GstElement *> chain{filter, overlay, gst_element_factory_make("queue", nullptr)};
				const H264Chain h264 = makeH264Chain(gst_caps_get_structure(caps, 0), INT_MAX);
				chain.insert(chain.end(), h264.elements.begin(), h264.elements.end());
				for (GstElement *e : chain)
					if (e) gst_bin_add(GST_BIN(s.bin), e);
				if (std::find(chain.begin(), chain.end(), nullptr) == chain.end()) {
					GstCaps *system = gst_caps_new_empty_simple("video/x-raw"); // the overlay blends in system memory
					g_object_set(filter, "caps", system, nullptr);
					gst_caps_unref(system);
					burn->connect(overlay);
					chain.push_back(mux);
					if (std::adjacent_find(chain.begin(), chain.end(),
																 [](GstElement *a, GstElement *b) { return !gst_element_link(a, b); }) == chain.end()) {
						std::for_each(chain.rbegin() + 1, chain.rend(), gst_element_sync_state_with_parent);
						target = gst_element_get_static_pad(filter, "sink");
					}
				}
			}
		} else if (sub == subs.end()) {
			target = gst_element_request_pad_simple(mux, g_str_has_prefix(type, "video/")		? "video_%u"
																									 : g_str_has_prefix(type, "audio/") ? "audio_%u"
																																											: "subtitle_%u");
			if (GstTagList *t = s.renditionTags(h.sid)) {
				// Upstream tag events replace the stored one: they get the tags merged.
				GstEvent *ev = gst_event_new_tag(gst_tag_list_ref(t));
				gst_pad_store_sticky_event(pad, ev);
				gst_event_unref(ev);
				gst_pad_add_probe(
						pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
						[](GstPad *, GstPadProbeInfo *info, gpointer own) {
							GstEvent *ev = GST_PAD_PROBE_INFO_EVENT(info);
							GstTagList *t;
							if (GST_EVENT_TYPE(ev) != GST_EVENT_TAG) return GST_PAD_PROBE_OK;
							gst_event_parse_tag(ev, &t);
							if (gst_tag_list_get_scope(t) != GST_TAG_SCOPE_STREAM) return GST_PAD_PROBE_OK;
							GST_PAD_PROBE_INFO_DATA(info) =
									gst_event_new_tag(gst_tag_list_merge(t, static_cast<GstTagList *>(own), GST_TAG_MERGE_KEEP));
							gst_event_unref(ev);
							return GST_PAD_PROBE_OK;
						},
						t, nullptr);
			}
			// Demuxers mark SubRip-like text pango-markup; Matroska stores it as is, as srtenc does.
			if ((markup = g_str_equal(type, "text/x-raw") &&
										g_strcmp0(gst_structure_get_string(gst_caps_get_structure(caps, 0), "format"), "utf8")))
				gst_pad_add_probe(
						pad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
						[](GstPad *, GstPadProbeInfo *info, gpointer) {
							if (GST_EVENT_TYPE(GST_PAD_PROBE_INFO_EVENT(info)) != GST_EVENT_CAPS) return GST_PAD_PROBE_OK;
							gst_event_unref(GST_PAD_PROBE_INFO_EVENT(info));
							GstCaps *utf8 = gst_caps_new_simple("text/x-raw", "format", G_TYPE_STRING, "utf8", nullptr);
							GST_PAD_PROBE_INFO_DATA(info) = gst_event_new_caps(utf8);
							gst_caps_unref(utf8);
							return GST_PAD_PROBE_OK;
						},
						nullptr, nullptr);
		} else if (GstElement *srt = gst_parse_bin_from_description(
									 (std::string(g_str_equal(type, "text/x-raw") ? "" : "subparse ! ") + "srtenc name=enc ! " +
										sinkFactory(sub->second) + " name=file async=false")
											 .c_str(),
									 TRUE, nullptr)) {
			gst_bin_add(GST_BIN(s.bin), srt);
			const auto child = [srt](const char *name) { return gst_bin_get_by_name(GST_BIN(srt), name); };
			GstElement *file = child("file");
			setFile(file, sub->second);
			gst_base_sink_set_drop_out_of_segment(GST_BASE_SINK(file), FALSE); // the PTS become running times below
			gst_object_unref(file);
			GstElement *enc = child("enc");
			GstPad *in = gst_element_get_static_pad(enc, "sink");
			// srtenc writes the PTS, Matroska the running time.
			gst_pad_add_probe(
					in, GST_PAD_PROBE_TYPE_BUFFER,
					[](GstPad *pad, GstPadProbeInfo *info, gpointer) {
						GstEvent *e = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0);
						if (!e) return GST_PAD_PROBE_DROP;
						const GstSegment *segment;
						gst_event_parse_segment(e, &segment);
						GstBuffer *buf = gst_buffer_make_writable(GST_PAD_PROBE_INFO_BUFFER(info));
						GST_BUFFER_PTS(buf) = gst_segment_to_running_time(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buf));
						gst_event_unref(e);
						GST_PAD_PROBE_INFO_DATA(info) = buf;
						return GST_CLOCK_TIME_IS_VALID(GST_BUFFER_PTS(buf)) ? GST_PAD_PROBE_OK : GST_PAD_PROBE_DROP;
					},
					nullptr, nullptr);
			gst_object_unref(in);
			gst_object_unref(enc);
			gst_element_sync_state_with_parent(srt);
			target = gst_element_get_static_pad(srt, "sink");
		}
		if (!target || !(markup ? gst_pad_link_full(pad, target, GST_PAD_LINK_CHECK_HIERARCHY) == GST_PAD_LINK_OK
														: connect(GST_BIN(s.bin), pad, caps, target)))
			GST_ELEMENT_ERROR(mux, STREAM, FORMAT, ("%s %s", fail, type), (nullptr));
		if (target) gst_object_unref(target);
		gst_caps_unref(caps);
		if (static_cast<size_t>(std::count_if(pads.begin(), pads.end(),
																					[](const Held &h) { return gst_pad_is_linked(h.pad.get()); })) >= expected)
			release();
	}

	// Ends every stream, so that the muxer and the SubRip writers finalize their files.
	void finish() {
		std::vector<Ref<GstPad>> peers;
		{
			std::lock_guard l(lock);
			for (const Held &h : pads) peers.emplace_back(gst_pad_get_peer(h.pad.get()), gst_object_unref);
		}
		if (peers.empty()) throw std::runtime_error("Stopped before any stream started");
		for (const auto &p : peers)
			if (p) gst_pad_send_event(p.get(), gst_event_new_eos());
	}

	void run(const Ctl &ctl) {
		const Ref<GstPad> written{gst_element_get_static_pad(out, "sink"), gst_object_unref};
		s.start(GST_STATE_PLAYING);
		gint64 next = 0;
		for (bool stopping = false; s.poll(POLL) != GST_MESSAGE_EOS;) {
			if (!stopping && (stopping = ctl.get(0) != 0)) finish();
			if (const gint64 now = g_get_monotonic_time(); now >= next) {
				next = now + PROGRESS_US;
				checkGate();
				gint64 pos = -1, duration = -1, bytes = 0;
				gst_element_query_position(mux, GST_FORMAT_TIME, &pos);
				gst_element_query_duration(s.bin, GST_FORMAT_TIME, &duration);
				gst_pad_query_position(written.get(), GST_FORMAT_BYTES, &bytes);
				ctl.set(1, duration > 0 && pos >= 0 ? std::min<gint64>(pos * 100 / duration, 100) : -1);
				ctl.set(2, bytes);
			}
		}
	}
};

using jni::guard;
using jni::strings;
} // namespace

// [durationMs, live, hls, then id, kind (V, A, S), lang, codec, name, width, height, bitrate, text per stream].
extern "C" JNIEXPORT jobjectArray JNICALL
Java_me_aap_fermata_download_GstDownloadEngine_nativeProbe(JNIEnv *env, jobject, jstring uri, jobjectArray headers) {
	return guard(env, [&]() -> jobjectArray {
		Probe p(env, jni::toStdString(env, uri));
		p.s.headers = strings(env, headers);
		const bool noPreroll = p.s.start(GST_STATE_PAUSED) == GST_STATE_CHANGE_NO_PREROLL;
		if (noPreroll) p.s.start(GST_STATE_PLAYING);
		for (const gint64 end = g_get_monotonic_time() + PROBE_US; !p.ready() && g_get_monotonic_time() < end;)
			p.s.poll(POLL);
		gint64 duration = 0;
		gst_element_query_duration(p.s.bin, GST_FORMAT_TIME, &duration);
		const gint64 ms = duration > 0 ? duration / GST_MSECOND : 0;
		std::vector<std::string> out{std::to_string(ms), noPreroll || !ms ? "1" : "0", p.s.hls ? "1" : "0"};
		if (!p.describe(out)) throw std::runtime_error("Timed out waiting for the streams");
		return array(env, out);
	});
}

// subs: SubRip file of each of ids, empty to mux the stream. bitrate: the HLS variant, 0 for none.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_download_GstDownloadEngine_nativeRemux(
		JNIEnv *env, jobject, jstring uri, jobjectArray headers, jobjectArray ids, jobjectArray subs, jlong bitrate,
		jstring mkv, jobject values) {
	guard(env, [&] {
		const std::vector<std::string> all = strings(env, ids);
		const std::vector<std::string> files = strings(env, subs);
		std::map<std::string, std::string> srt;
		for (size_t i = 0; i < all.size(); ++i)
			if (!files[i].empty()) srt.emplace(all[i], files[i]);
		Remux r(env, jni::toStdString(env, uri), {all.begin(), all.end()}, std::move(srt), static_cast<guint>(bitrate),
						jni::toStdString(env, mkv));
		r.s.headers = strings(env, headers);
		r.run(Ctl(env, values));
	});
}

// subs: the primary and optionally the secondary subtitle file. scale: their font size percent.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_download_GstDownloadEngine_nativeBurn(
		JNIEnv *env, jobject, jstring file, jobjectArray subs, jint scale, jstring mkv, jobject values) {
	guard(env, [&] {
		const std::vector<std::string> files = strings(env, subs);
		if (files.empty() || files.size() > 2) throw std::invalid_argument("One or two subtitle files expected");
		const auto store = std::make_shared<CueStore>();
		for (const std::string &f : files) {
			std::pair track{store.get(), &f};
			Session s(env, uriOf(f)); // last: stops the streaming thread first
			GstElement *sink = s.make("fakesink");
			g_object_set(sink, "sync", FALSE, nullptr);
			GstPad *in = gst_element_get_static_pad(sink, "sink");
			gst_pad_add_probe(
					in, GST_PAD_PROBE_TYPE_BUFFER,
					[](GstPad *pad, GstPadProbeInfo *info, gpointer data) {
						const auto &[store, key] = *static_cast<decltype(track) *>(data);
						if (auto cue = padCue(pad, GST_PAD_PROBE_INFO_BUFFER(info)); cue && !cue->text.empty())
							store->append(*key, {cue->start / GST_MSECOND, cue->end / GST_MSECOND, subcues::plain(cue->text)});
						return GST_PAD_PROBE_OK;
					},
					&track, nullptr);
			g_signal_connect(s.src, "pad-added",
											 G_CALLBACK(+[](GstElement *, GstPad *pad, GstPad *in) { gst_pad_link(pad, in); }), in);
			gst_object_unref(in); // owned by the sink
			s.start(GST_STATE_PLAYING);
			while (s.poll(POLL) != GST_MESSAGE_EOS) {}
		}
		SubtitleOverlay overlay;
		overlay.setTracks(store, files[0], files.size() > 1 ? files[1] : "");
		overlay.setScale(scale);
		Remux(env, uriOf(jni::toStdString(env, file)), {}, {}, 0, jni::toStdString(env, mkv), &overlay)
				.run(Ctl(env, values));
	});
}

// [startMs, endMs, lang, text] per cue.
extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_download_GstDownloadEngine_nativeTranscribe(
		JNIEnv *env, jobject, jstring file, jstring model, jstring vad, jstring lang, jboolean gpu, jobject values) {
	return guard(env, [&]() -> jobjectArray {
		auto transcriber =
				createTranscriber(jni::toStdString(env, model).c_str(), toWhisperLang(jni::toStdString(env, lang)).c_str(),
													jni::toStdString(env, vad).c_str(), gpu, CHUNK_SEC, 0, true);
		auto &t = *transcriber;
		std::atomic<int> audio{-1};													// whether the collection has an audio stream
		Session s(env, uriOf(jni::toStdString(env, file))); // after the transcriber and audio: stops using them first
		g_signal_connect(
				s.src, "select-stream",
				G_CALLBACK(+[](GstElement *, GstStreamCollection *c, GstStream *st, std::atomic<int> *found) -> gint {
					for (guint i = 0, n = gst_stream_collection_get_size(c); i < n; ++i)
						if (GstStream *a = gst_stream_collection_get_stream(c, i);
								gst_stream_get_stream_type(a) & GST_STREAM_TYPE_AUDIO) {
							*found = 1;
							return a == st;
						}
					*found = 0;
					return 0;
				}),
				&audio);
		GstElement *chain = gst_parse_bin_from_description(
				"audioconvert ! audioresample ! audio/x-raw,format=F32LE,layout=interleaved,rate=16000,channels=1 "
				"! appsink name=sink sync=false max-buffers=8",
				TRUE, nullptr);
		if (!chain) throw std::runtime_error("Failed to create the audio converter");
		gst_bin_add(GST_BIN(s.bin), chain);
		g_signal_connect(s.src, "pad-added", G_CALLBACK(+[](GstElement *, GstPad *pad, GstElement *chain) {
											 GstPad *in = gst_element_get_static_pad(chain, "sink");
											 gst_pad_link(pad, in);
											 gst_object_unref(in);
										 }),
										 chain);
		const Ref<GstElement> sinkRef{gst_bin_get_by_name(GST_BIN(chain), "sink"), gst_object_unref};
		auto *sink = GST_APP_SINK(sinkRef.get());
		const Ctl ctl(env, values);
		s.start(GST_STATE_PLAYING);

		std::vector<Sentence> cues;
		auto collect = [&cues](const Sentence &c) { cues.push_back(c); };
		const auto drain = [&] {
			while (s.poll(0) != GST_MESSAGE_UNKNOWN) {}
			if (!audio) throw std::runtime_error("No audio stream");
			t.collectSentences(collect);
		};
		// Transcriber drops audio it has no room for: feed one chunk per pass, so its ring holds at most two.
		size_t done = t.processedCount(), fed = 0;
		GstClockTime pos = 0;
		gint64 duration = 0;
		jlong percent = -1;
		while (!gst_app_sink_is_eos(sink)) {
			drain();
			if (const size_t n = t.processedCount(); n != done) {
				done = n;
				fed = 0;
			}
			if (fed >= CHUNK_SEC * RATE) {
				t.waitProcessed(done, std::chrono::milliseconds(POLL / GST_MSECOND));
				continue;
			}
			GstSample *sample = gst_app_sink_try_pull_sample(sink, POLL);
			if (!sample) continue;
			GstBuffer *buf = gst_sample_get_buffer(sample);
			if (GstMapInfo map; buf && gst_buffer_map(buf, &map, GST_MAP_READ)) {
				const size_t count = map.size / sizeof(float);
				const GstClockTime ts =
						gst_segment_to_stream_time(gst_sample_get_segment(sample), GST_FORMAT_TIME, GST_BUFFER_PTS(buf));
				if (GST_CLOCK_TIME_IS_VALID(ts)) pos = ts;
				t.addSamples(pos / GST_MSECOND, reinterpret_cast<const float *>(map.data), count);
				pos += count * GST_SECOND / RATE;
				fed += count;
				gst_buffer_unmap(buf, &map);
			}
			gst_sample_unref(sample);
			if (duration <= 0) gst_element_query_duration(s.bin, GST_FORMAT_TIME, &duration);
			if (const jlong p = duration > 0 ? std::min<jlong>(static_cast<jlong>(pos) * 100 / duration, 100) : -1;
					p != percent)
				ctl.set(1, percent = p);
		}
		// A pass in flight may precede the flush; the last one takes what a full window left in the ring.
		for (int i = 0; i < 3; ++i) {
			const size_t before = t.processedCount();
			t.requestProcess(true);
			while (t.processedCount() == before) {
				t.waitProcessed(before, std::chrono::milliseconds(POLL / GST_MSECOND));
				drain();
			}
		}
		drain();
		ctl.set(1, 100);
		std::vector<std::string> out;
		out.reserve(cues.size() * 4);
		for (const Sentence &c : cues)
			out.insert(out.end(), {std::to_string(c.start), std::to_string(c.end), c.lang, c.text});
		return array(env, out);
	});
}

namespace {
// Reused by consecutive batches while impl and modelsDir stay the same; Kotlin releases it when idle.
std::mutex translatorLock;
std::unique_ptr<Translator> translator;
std::pair<std::string, std::string> translatorKey;
} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_download_GstDownloadEngine_nativeTranslate(
		JNIEnv *env, jobject, jstring impl, jstring modelsDir, jobjectArray texts, jstring src, jstring tgt,
		jobjectArray before) {
	return guard(env, [&]() -> jobjectArray {
		const std::vector<std::string> in = strings(env, texts);
		std::vector<std::string> flat = strings(env, before); // source, translation, ...
		std::vector<TranslatedLine> context;
		for (size_t i = 1; i < flat.size(); i += 2) context.emplace_back(std::move(flat[i - 1]), std::move(flat[i]));
		const std::string from = jni::toStdString(env, src), to = jni::toStdString(env, tgt);
		std::pair k(jni::toStdString(env, impl), jni::toStdString(env, modelsDir));
		std::lock_guard lock(translatorLock);
		if (!translator || k != translatorKey) {
			translator.reset(); // one model set in memory
			translator = createTranslator(k.first, k.second);
			if (!translator) throw std::runtime_error("Unknown translator " + k.first);
			translatorKey = std::move(k);
		}
		const std::vector<std::string> out = translator->translate(in, from, to, context);
		if (out.size() != in.size()) throw std::runtime_error("No " + from + "-" + to + " translation model");
		return array(env, out);
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_download_GstDownloadEngine_nativeReleaseTranslator(JNIEnv *,
																																																				 jobject) {
	std::lock_guard lock(translatorLock);
	translator.reset();
}
