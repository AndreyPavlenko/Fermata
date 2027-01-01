#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <gst/app/gstappsink.h>
#include <gst/gst.h>
#include <jni.h>

#include "base/JniUtils.h"
#include "base/Runtime.h"

GST_DEBUG_CATEGORY_STATIC(fermata_meta_debug);
#define GST_CAT_DEFAULT fermata_meta_debug

namespace {
// Cancellation: Kotlin runs calls in runInterruptible, so Java thread interrupt aborts native waits.
struct Interrupt {
	JNIEnv *env;
	jobject thread;
	jmethodID isInterrupted;

	explicit Interrupt(JNIEnv *e) : env(e) {
		jclass c = env->FindClass("java/lang/Thread");
		thread = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "currentThread", "()Ljava/lang/Thread;"));
		isInterrupted = env->GetMethodID(c, "isInterrupted", "()Z");
		env->DeleteLocalRef(c);
	}

	bool operator()() const { return env->CallBooleanMethod(thread, isInterrupted); }
};

// uridecodebin instead of playbin: playbin decodes every stream, and a fakesink only discards
// decoded output. Here decoders are skipped (streams exposed parsed/compressed into fakesinks),
// except video decoders in screenshot mode. Audio-only files still preroll, so tags and duration work.
struct Pipeline {
	GstElement *bin = nullptr;
	std::atomic<GstElement *> shot{nullptr}; // screenshot sink bin, owned until linked to the first raw video pad
	GstElement *frame = nullptr;
	GstElement *check = nullptr;
	std::atomic<int> videos{0};
	std::atomic<bool> usedHw{false}; // a hardware video decoder was selected
	bool hw;
	Interrupt interrupted;
	std::string error;
	std::mutex capsLock;
	std::vector<std::string> caps; // exposed (compressed) stream caps, for the cast probe

	Pipeline(JNIEnv *env, jstring juri, bool screenshot = false, bool hw = true) : hw(hw), interrupted(env) {
		static std::once_flag init;
		std::call_once(init, [] {
			fermata::runtime::init();
			GST_DEBUG_CATEGORY_INIT(fermata_meta_debug, "fermata-meta", 0, "Fermata metadata retriever");
		});
		GstElement *src = gst_element_factory_make("uridecodebin", nullptr);
		if (!src) {
			error = "could not create uridecodebin";
			return;
		}
		bin = gst_pipeline_new(nullptr);
		fermata::runtime::shareGlDisplay(bin);
		gst_bin_add(GST_BIN(bin), src);
		if (screenshot) {
			GError *error = nullptr;
			GstElement *shot = gst_parse_bin_from_description(
					"tee name=t "
					"t. ! queue ! videoconvert ! videoscale ! video/x-raw,width=256,pixel-aspect-ratio=1/1 "
					"! jpegenc ! appsink name=frame sync=false max-buffers=1 drop=true "
					"t. ! queue ! videoconvert ! videoscale "
					"! video/x-raw,format=GRAY8,width=16,height=16 "
					"! appsink name=check sync=false max-buffers=1 drop=true",
					TRUE, &error);
			if (shot) this->shot = GST_ELEMENT(gst_object_ref_sink(shot));
			if (error) {
				this->error = error->message;
				g_clear_error(&error);
				reset();
				return;
			}
			if (!shot) {
				this->error = "could not create screenshot sink";
				reset();
				return;
			}
			frame = gst_bin_get_by_name(GST_BIN(shot), "frame");
			if (!frame) {
				this->error = "could not create screenshot appsink";
				reset();
				return;
			}
			check = gst_bin_get_by_name(GST_BIN(shot), "check");
			if (!check) {
				this->error = "could not create black-frame check appsink";
				reset();
				return;
			}
		}
		g_signal_connect(src, "autoplug-select", G_CALLBACK(select), this);
		g_signal_connect(src, "pad-added", G_CALLBACK(padAdded), this);
		g_object_set(src, "uri", jni::toStdString(env, juri).c_str(), nullptr);
		if (gst_element_set_state(bin, GST_STATE_PAUSED) == GST_STATE_CHANGE_FAILURE) {
			error = "could not pause pipeline";
			reset();
		}
	}

	~Pipeline() { reset(); }

	void reset() {
		if (bin) {
			gst_element_set_state(bin, GST_STATE_NULL); // joins streaming threads before sinks are freed
			gst_object_unref(bin);
			bin = nullptr;
		}
		if (check) {
			gst_object_unref(check);
			check = nullptr;
		}
		if (frame) {
			gst_object_unref(frame);
			frame = nullptr;
		}
		if (GstElement *s = shot.exchange(nullptr)) gst_object_unref(s);
	}

	// GstAutoplugSelectResult (not in public headers): 0 = TRY, 1 = EXPOSE, 2 = SKIP.
	static gint select(GstElement *, GstPad *, GstCaps *caps, GstElementFactory *f, Pipeline *p) {
		const gchar *klass = gst_element_factory_get_metadata(f, GST_ELEMENT_METADATA_KLASS);
		if (!klass || !strstr(klass, "Decoder")) return 0;
		const bool video = g_str_has_prefix(gst_structure_get_name(gst_caps_get_structure(caps, 0)), "video/");
		if (!p->frame || !video) return 1;
		// amc video decoders emit Surface-backed frames that never reach the system-memory screenshot branch.
		if (g_str_equal(gst_plugin_feature_get_plugin_name(GST_PLUGIN_FEATURE(f)), "androidmedia")) return 2;
		if (!strstr(klass, "Hardware")) return 0;
		if (!p->hw) return 2;
		p->usedHw = true;
		return 0;
	}

	// Screenshot bin needs system-memory frames; HW memory (e.g. AHardwareBuffer) is not-negotiated in videoconvert.
	static bool sysRaw(GstCaps *caps) {
		static GstCaps *raw = gst_caps_new_empty_simple("video/x-raw");
		return gst_caps_can_intersect(caps, raw);
	}

	static void padAdded(GstElement *, GstPad *pad, Pipeline *p) {
		GstCaps *caps = gst_pad_get_current_caps(pad);
		if (!caps) caps = gst_pad_query_caps(pad, nullptr);
		const gchar *name = gst_caps_is_empty(caps) ? "" : gst_structure_get_name(gst_caps_get_structure(caps, 0));
		const bool video = g_str_has_prefix(name, "video/");
		GstElement *sink = sysRaw(caps) ? p->shot.exchange(nullptr) : nullptr;
		if (video && !sink) {
			gchar *text = gst_caps_to_string(caps);
			GST_WARNING("screenshot: video pad not system-memory raw, caps=%s", text);
			g_free(text);
		}
		if (video) ++p->videos;
		if (gchar *text = gst_caps_to_string(caps)) {
			std::lock_guard<std::mutex> lock(p->capsLock);
			p->caps.emplace_back(text);
			g_free(text);
		}
		if (!sink) {
			sink = gst_element_factory_make("fakesink", nullptr);
			g_object_set(sink, "sync", FALSE, nullptr);
			gst_object_ref_sink(sink);
		}
		gst_bin_add(GST_BIN(p->bin), sink);
		gst_object_unref(sink);
		GstPad *sinkPad = gst_element_get_static_pad(sink, "sink");
		if (gst_pad_link(pad, sinkPad) != GST_PAD_LINK_OK) GST_WARNING("could not link %s pad", name);
		gst_object_unref(sinkPad);
		gst_caps_unref(caps);
		gst_element_sync_state_with_parent(sink);
	}

	// Waits for preroll, merging bus tags into `tags`. False on error, 10s timeout or interrupt.
	bool settle(GstTagList *tags = nullptr) {
		if (!bin) {
			if (error.empty()) error = "pipeline unavailable";
			return false;
		}
		GstBus *bus = gst_element_get_bus(bin);
		const gint64 deadline = g_get_monotonic_time() + 10 * G_TIME_SPAN_SECOND;
		bool ok = false;
		while (!interrupted() && g_get_monotonic_time() < deadline) {
			GstMessage *msg = gst_bus_timed_pop_filtered(
					bus, 50 * GST_MSECOND, GstMessageType(GST_MESSAGE_ASYNC_DONE | GST_MESSAGE_ERROR | GST_MESSAGE_TAG));
			if (!msg) continue;
			const GstMessageType type = GST_MESSAGE_TYPE(msg);
			if (type == GST_MESSAGE_TAG && tags) {
				GstTagList *t;
				gst_message_parse_tag(msg, &t);
				gst_tag_list_insert(tags, t, GST_TAG_MERGE_KEEP);
				gst_tag_list_unref(t);
			}
			if (type == GST_MESSAGE_ERROR) {
				GError *gstError = nullptr;
				gchar *debug = nullptr;
				gst_message_parse_error(msg, &gstError, &debug);
				error = gstError ? gstError->message : "GStreamer pipeline error";
				if (debug && *debug) error += std::string(" (") + debug + ")";
				g_clear_error(&gstError);
				g_free(debug);
			}
			gst_message_unref(msg);
			if (type == GST_MESSAGE_TAG) continue;
			ok = type == GST_MESSAGE_ASYNC_DONE;
			break;
		}
		gst_object_unref(bus);
		if (!ok && error.empty()) error = interrupted() ? "interrupted" : "pipeline timeout";
		return ok;
	}

	[[nodiscard]] std::string busError() const {
		GstBus *bus = gst_element_get_bus(bin);
		GstMessage *msg = gst_bus_pop_filtered(bus, GST_MESSAGE_ERROR);
		gst_object_unref(bus);
		if (!msg) return {};
		GError *gstError = nullptr;
		gchar *debug = nullptr;
		gst_message_parse_error(msg, &gstError, &debug);
		std::string result = gstError ? gstError->message : "GStreamer pipeline error";
		if (debug && *debug) result += std::string(" (") + debug + ")";
		g_clear_error(&gstError);
		g_free(debug);
		gst_message_unref(msg);
		return result;
	}
};

jbyteArray bytes(JNIEnv *env, GstSample *sample) {
	GstBuffer *buf = sample ? gst_sample_get_buffer(sample) : nullptr;
	GstMapInfo map;
	if (!buf || !gst_buffer_map(buf, &map, GST_MAP_READ)) return nullptr;
	jbyteArray a = env->NewByteArray(static_cast<jsize>(map.size));
	if (a) env->SetByteArrayRegion(a, 0, static_cast<jsize>(map.size), reinterpret_cast<const jbyte *>(map.data));
	gst_buffer_unmap(buf, &map);
	return a;
}

// Raw UTF-8: NewStringUTF rejects non-BMP characters (modified UTF-8).
jbyteArray tag(JNIEnv *env, const GstTagList *tags, const char *name) {
	const gchar *v = nullptr;
	if (!gst_tag_list_peek_string_index(tags, name, 0, &v) || !v) return nullptr;
	const auto len = static_cast<jsize>(strlen(v));
	jbyteArray a = env->NewByteArray(len);
	if (a) env->SetByteArrayRegion(a, 0, len, reinterpret_cast<const jbyte *>(v));
	return a;
}
} // namespace

// Returns [title, artist, album] (UTF-8 byte[]), [durationMs, videoStreams], cover byte[].
extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_media_GstMetadataRetriever_nativeMeta(JNIEnv *env,
																																																		jobject,
																																																		jstring uri) {
	return jni::boundary(
			[&]() -> jobjectArray {
				Pipeline p(env, uri);
				GstTagList *tags = gst_tag_list_new_empty();
				jobjectArray r = nullptr;
				if (p.settle(tags)) {
					gint64 dur = 0;
					gst_element_query_duration(p.bin, GST_FORMAT_TIME, &dur);
					const gint video = p.videos;
					jclass obj = env->FindClass("java/lang/Object");
					r = env->NewObjectArray(5, obj, nullptr);
					env->DeleteLocalRef(obj);
					const char *names[]{GST_TAG_TITLE, GST_TAG_ARTIST, GST_TAG_ALBUM};
					for (jsize i = 0; i < 3; i++) env->SetObjectArrayElement(r, i, tag(env, tags, names[i]));
					jlongArray nums = env->NewLongArray(2);
					const jlong v[]{dur > 0 ? dur / GST_MSECOND : 0, video};
					env->SetLongArrayRegion(nums, 0, 2, v);
					env->SetObjectArrayElement(r, 3, nums);
					GstSample *img = nullptr;
					if (gst_tag_list_get_sample(tags, GST_TAG_IMAGE, &img) ||
							gst_tag_list_get_sample(tags, GST_TAG_PREVIEW_IMAGE, &img)) {
						env->SetObjectArrayElement(r, 4, bytes(env, img));
						gst_sample_unref(img);
					}
				}
				gst_tag_list_unref(tags);
				return r;
			},
			[](const char *error) { GST_ERROR("Metadata retrieval failed: %s", error); });
}

// [container-format tag or "", caps of every stream...], null on failure.
extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_media_GstMetadataRetriever_nativeProbe(JNIEnv *env,
																																																		 jobject,
																																																		 jstring uri) {
	return jni::boundary(
			[&]() -> jobjectArray {
				Pipeline p(env, uri);
				GstTagList *tags = gst_tag_list_new_empty();
				jobjectArray r = nullptr;
				if (p.settle(tags)) {
					const gchar *container = nullptr;
					gst_tag_list_peek_string_index(tags, GST_TAG_CONTAINER_FORMAT, 0, &container);
					std::lock_guard<std::mutex> lock(p.capsLock);
					jclass str = env->FindClass("java/lang/String");
					r = env->NewObjectArray(static_cast<jsize>(p.caps.size() + 1), str, nullptr);
					env->DeleteLocalRef(str);
					jsize i = 0;
					auto put = [&](const char *s) {
						jstring js = jni::toJString(env, s);
						env->SetObjectArrayElement(r, i++, js);
						env->DeleteLocalRef(js);
					};
					put(container ? container : "");
					for (const std::string &s : p.caps) put(s.c_str());
				}
				gst_tag_list_unref(tags);
				return r;
			},
			[](const char *error) { GST_ERROR("Probe failed: %s", error); });
}

// JPEG frame at duration/2 (first frame if unseekable), 256px wide.
// Failure: null if a HW decoder was used (caller retries with hw=false), else empty array (final).
extern "C" JNIEXPORT jbyteArray JNICALL Java_me_aap_fermata_media_GstMetadataRetriever_nativeScreenshot(JNIEnv *env,
																																																				jobject,
																																																				jstring uri,
																																																				jboolean hw) {
	return jni::boundary(
			[&]() -> jbyteArray {
				const std::string uriText = jni::toStdString(env, uri);
				Pipeline p(env, uri, true, hw);
				auto fail = [&](const char *reason) -> jbyteArray {
					GST_ERROR("Screenshot (%s) failed for %s: %s", hw ? "HW" : "SW", uriText.c_str(), reason);
					return p.usedHw ? nullptr : env->NewByteArray(0);
				};

				if (!p.settle()) return fail(p.error.c_str());
				if (p.shot) return fail(p.videos ? "no decodable video stream" : "no video stream");
				gint64 dur = 0;
				if (gst_element_query_duration(p.bin, GST_FORMAT_TIME, &dur) && dur > 0 &&
						gst_element_seek_simple(p.bin, GST_FORMAT_TIME, GstSeekFlags(GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_KEY_UNIT),
																		dur / 2) &&
						!p.settle())
					return fail(p.error.c_str());
				if (gst_element_set_state(p.bin, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE)
					return fail("could not start pipeline after seek");
				GstSample *sample = gst_app_sink_try_pull_sample(GST_APP_SINK(p.frame), GST_SECOND);
				if (!sample) {
					const std::string error = p.busError();
					return fail(error.empty() ? "no decoded sample within 1 second" : error.c_str());
				}
				GstSample *check = gst_app_sink_try_pull_sample(GST_APP_SINK(p.check), GST_SECOND);
				if (!check) {
					gst_sample_unref(sample);
					return fail("no downsampled frame for black-frame check");
				}
				GstBuffer *checkBuffer = gst_sample_get_buffer(check);
				GstMapInfo checkMap;
				if (!checkBuffer || !gst_buffer_map(checkBuffer, &checkMap, GST_MAP_READ)) {
					gst_sample_unref(check);
					gst_sample_unref(sample);
					return fail("could not map downsampled frame");
				}
				guint dark = 0;
				guint sum = 0;
				for (gsize i = 0; i < checkMap.size; ++i) {
					const guint value = checkMap.data[i];
					sum += value;
					if (value < 12) ++dark;
				}
				const gsize pixels = checkMap.size;
				gst_buffer_unmap(checkBuffer, &checkMap);
				gst_sample_unref(check);
				if (pixels && dark * 100 >= pixels * 98 && sum / pixels < 8) {
					gst_sample_unref(sample);
					GST_INFO("Screenshot for %s: decoded frame is nearly all black", uriText.c_str());
					return env->NewByteArray(0);
				}
				jbyteArray a = bytes(env, sample);
				gst_sample_unref(sample);
				if (!a) return fail("could not map or copy sample");
				return a;
			},
			[](const char *error) { GST_ERROR("Screenshot failed: %s", error); });
}
