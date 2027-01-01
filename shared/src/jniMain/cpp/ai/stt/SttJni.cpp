#include <algorithm>
#include <array>
#include <cmath>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/gst.h>
#include <jni.h>

#include "SpeechRecognizer.h"
#include "base/JniUtils.h"
#include "base/Log.h"
#include "base/Runtime.h"

namespace {
#ifdef __ANDROID__
constexpr const char *micSource = "openslessrc preset=voice-recognition";
#else
constexpr const char *micSource = "autoaudiosrc";
#endif

struct SttSession {
	std::unique_ptr<SpeechRecognizer> recognizer;
	GstElement *pipeline = nullptr;
	GstAppSrc *src = nullptr;		// Borrowed from the pipeline; null for the platform source.
	GstElement *beep = nullptr; // Prerolled ready tone, so it plays without the sink startup delay.
	size_t samples = 0;					// Delivered to the recognizer, for its timestamps.
	size_t mute = 0;						// Sample position until which the ready tone echo is dropped.
	bool ready = false;

	SttSession(const std::string &modelPath, const std::string &vadPath, bool useGPU)
			: recognizer(createRecognizer(modelPath.c_str(), vadPath.c_str(), useGPU)) {}

	~SttSession() { stop(); }

	void start(std::string_view lang, std::vector<std::string> hints, int rate, int channels) {
		stop();
		recognizer->start(lang, std::move(hints));
		samples = 0;
		ready = false;
		std::string desc = rate > 0 ? "appsrc name=src is-live=true format=time do-timestamp=true "
																	"caps=audio/x-raw,format=S16LE,layout=interleaved,rate=" +
																			std::to_string(rate) + ",channels=" + std::to_string(channels)
																: micSource;
		desc += " ! audioconvert ! audioresample ! audio/x-raw,format=F32LE,rate=16000,channels=1 "
						"! appsink name=sink sync=false";
		GError *error = nullptr;
		pipeline = gst_parse_launch(desc.c_str(), &error);
		if (error) {
			const std::string message = error->message;
			g_error_free(error);
			stop();
			throw std::runtime_error("Failed to create audio capture: " + message);
		}
		if (rate > 0) {
			GstElement *appsrc = gst_bin_get_by_name(GST_BIN(pipeline), "src");
			src = GST_APP_SRC(appsrc);
			gst_object_unref(appsrc);
		}
		GstElement *sink = gst_bin_get_by_name(GST_BIN(pipeline), "sink");
		GstAppSinkCallbacks callbacks{};
		callbacks.new_sample = [](GstAppSink *sink, gpointer self) {
			return static_cast<SttSession *>(self)->onSample(sink);
		};
		gst_app_sink_set_callbacks(GST_APP_SINK(sink), &callbacks, this, nullptr);
		gst_object_unref(sink);
		// No main loop runs here: handle messages on the posting thread and drop them, so none pile up.
		GstBus *bus = gst_element_get_bus(pipeline);
		gst_bus_set_sync_handler(
				bus,
				[](GstBus *, GstMessage *msg, gpointer self) {
					if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_ERROR) {
						GError *err = nullptr;
						gchar *debug = nullptr;
						gst_message_parse_error(msg, &err, &debug);
						LOG_E("STT capture error: %s (%s)", err->message, debug ? debug : "");
						static_cast<SttSession *>(self)->recognizer->publish({'E', err->message});
						g_error_free(err);
						g_free(debug);
					}
					return GST_BUS_DROP;
				},
				this, nullptr);
		gst_object_unref(bus);
		// Before capture starts: onSample reads beep on the streaming thread.
		beep = gst_parse_launch(
				"appsrc name=src format=time caps=audio/x-raw,format=F32LE,layout=interleaved,rate=16000,channels=1 "
				"! audioconvert ! audioresample ! autoaudiosink",
				&error);
		if (error) {
			LOG_E("STT ready tone: %s", error->message);
			g_error_free(error);
		}
		if (beep && gst_element_set_state(beep, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) stopBeep();
		if (gst_element_set_state(pipeline, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE) {
			stop();
			throw std::runtime_error("Failed to start audio capture");
		}
	}

	void playBeep() {
		if (!beep) return;
		static const auto tone = [] {
			constexpr int count = WHISPER_SAMPLE_RATE * 150 / 1000;
			std::array<float, count> s{};
			for (int i = 0; i < count; ++i)
				s[i] = static_cast<float>(0.1f * std::sin(2 * 3.141592653589793 * 880 * i / WHISPER_SAMPLE_RATE) *
																	std::min({i, count - i, 160}) / 160);
			return s;
		}();
		const gsize size = sizeof(tone);
		GstBuffer *buffer = gst_buffer_new_wrapped_full(GST_MEMORY_FLAG_READONLY, const_cast<float *>(tone.data()), size, 0,
																										size, nullptr, nullptr);
		GstElement *src = gst_bin_get_by_name(GST_BIN(beep), "src");
		gst_app_src_push_buffer(GST_APP_SRC(src), buffer);
		gst_app_src_end_of_stream(GST_APP_SRC(src));
		gst_object_unref(src);
		mute = samples + WHISPER_SAMPLE_RATE * 300 / 1000; // Tone plus output latency.
	}

	void stopBeep() {
		if (!beep) return;
		gst_element_set_state(beep, GST_STATE_NULL);
		gst_object_unref(beep);
		beep = nullptr;
	}

	GstFlowReturn onSample(GstAppSink *sink) {
		GstSample *sample = gst_app_sink_pull_sample(sink);
		if (!sample) return GST_FLOW_EOS;
		GstBuffer *buffer = gst_sample_get_buffer(sample);
		if (GstMapInfo map; buffer && gst_buffer_map(buffer, &map, GST_MAP_READ)) {
			const size_t count = map.size / sizeof(float);
			const auto *audio = reinterpret_cast<const float *>(map.data);
			// Startup silence is a prefix, so the tail finds the first live buffer at once.
			if (!ready && std::any_of(std::make_reverse_iterator(audio + count), std::make_reverse_iterator(audio),
																[](float s) { return s != 0; })) {
				ready = true;
				recognizer->publish({'R', {}});
				playBeep();
			}
			if (samples >= mute) recognizer->addSamples(samples * 1000 / WHISPER_SAMPLE_RATE, audio, count);
			samples += count;
			gst_buffer_unmap(buffer, &map);
		}
		gst_sample_unref(sample);
		return GST_FLOW_OK;
	}

	void push(JNIEnv *env, jbyteArray data, jint len) const {
		if (!src || len <= 0) return;
		GstBuffer *buffer = gst_buffer_new_allocate(nullptr, static_cast<gsize>(len), nullptr);
		GstMapInfo map;
		if (!gst_buffer_map(buffer, &map, GST_MAP_WRITE)) {
			gst_buffer_unref(buffer);
			return;
		}
		env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte *>(map.data));
		gst_buffer_unmap(buffer, &map);
		if (env->ExceptionCheck()) gst_buffer_unref(buffer);
		else gst_app_src_push_buffer(src, buffer);
	}

	void stop() {
		if (pipeline) {
			gst_element_set_state(pipeline, GST_STATE_NULL);
			gst_object_unref(pipeline);
			pipeline = nullptr;
			src = nullptr;
		}
		stopBeep();
		mute = 0;
		recognizer->reset();
	}
};

SttSession &session(jlong h) { return *reinterpret_cast<SttSession *>(h); }

using jni::guard;
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_player_subtitles_SttNative_nativeCreate(JNIEnv *env, jobject,
																																															 jstring modelPath,
																																															 jstring vadPath,
																																															 jboolean useGpu) {
	return guard(env, [&] {
		fermata::runtime::init();
		return reinterpret_cast<jlong>(
				new SttSession(jni::toStdString(env, modelPath), jni::toStdString(env, vadPath), useGpu));
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_subtitles_SttNative_nativeStart(JNIEnv *env, jobject,
																																														 jlong h, jstring lang,
																																														 jobjectArray hints,
																																														 jint rate, jint channels) {
	guard(env, [&] { session(h).start(jni::toStdString(env, lang), jni::strings(env, hints), rate, channels); });
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_subtitles_SttNative_nativePush(JNIEnv *env, jobject,
																																														jlong h, jbyteArray data,
																																														jint len) {
	session(h).push(env, data, len);
}

extern "C" JNIEXPORT jstring JNICALL Java_me_aap_fermata_player_subtitles_SttNative_nativePoll(JNIEnv *env, jobject,
																																															 jlong h,
																																															 jint timeoutMs) {
	return guard(env, [&]() -> jstring {
		auto result = session(h).recognizer->poll(timeoutMs);
		if (!result) return nullptr;
		result->text.insert(result->text.begin(), result->kind);
		return jni::toJString(env, result->text);
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_subtitles_SttNative_nativeStop(JNIEnv *env, jobject,
																																														jlong h) {
	guard(env, [&] { session(h).stop(); });
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_subtitles_SttNative_nativeRelease(JNIEnv *, jobject,
																																															 jlong h) {
	delete &session(h);
}
