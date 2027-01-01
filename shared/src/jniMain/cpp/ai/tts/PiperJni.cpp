#include <atomic>
#include <mutex>
#include <stdexcept>
#include <string>

#include <gst/app/gstappsrc.h>
#include <gst/gst.h>
#include <jni.h>
#include <piper.h>

#include "base/JniUtils.h"
#include "base/Log.h"
#include "base/Runtime.h"

namespace {
// espeak-ng state is global: voices load and phonemize one at a time, and each synthesis selects its voice.
std::mutex espeakMutex;

struct PiperVoice {
	piper_synthesizer *synth;
	std::atomic<jlong> stopSeq = 0; // speak(seq) stops once stopSeq >= seq.
	std::mutex mutex;								// Guards pipeline against stop().
	GstElement *pipeline = nullptr; // Written only by speak().

	PiperVoice(const std::string &model, const std::string &config, const std::string &espeakData) {
		{
			std::lock_guard lock(espeakMutex);
			synth = piper_create(model.c_str(), config.c_str(), espeakData.c_str());
		}
		if (!synth) throw std::runtime_error("Failed to load Piper voice " + model);
	}

	~PiperVoice() { piper_free(synth); }

	bool speak(jlong seq, const std::string &text, int speakerId, float lengthScale) {
		const auto stopped = [&] { return stopSeq >= seq; };
		if (stopped()) return false;
		auto options = piper_default_synthesize_options(synth);
		options.speaker_id = speakerId;
		// Relative to the voice's own pace.
		options.length_scale *= lengthScale;
		{
			std::lock_guard lock(espeakMutex);
			if (piper_synthesize_start(synth, text.c_str(), &options) != PIPER_OK)
				throw std::runtime_error("Piper failed to phonemize the text");
		}
		struct Release {
			PiperVoice *voice;
			~Release() { voice->release(); }
		} release{this};
		GstAppSrc *src = nullptr;
		piper_audio_chunk chunk{};
		guint64 samples = 0;
		int rate = 0;
		const auto push = [&](GstBuffer *buffer, size_t n) {
			GST_BUFFER_PTS(buffer) = gst_util_uint64_scale(samples, GST_SECOND, rate);
			samples += n;
			GST_BUFFER_DURATION(buffer) = gst_util_uint64_scale(samples, GST_SECOND, rate) - GST_BUFFER_PTS(buffer);
			gst_app_src_push_buffer(src, buffer);
		};
		const auto silence = [&](double sec) {
			const auto n = static_cast<size_t>(sec * rate);
			const auto bytes = n * sizeof(float);
			GstBuffer *buffer = gst_buffer_new_allocate(nullptr, bytes, nullptr);
			gst_buffer_memset(buffer, 0, 0, bytes);
			push(buffer, n);
		};
		for (int rc = PIPER_OK; rc == PIPER_OK && !stopped();) {
			rc = piper_synthesize_next(synth, &chunk);
			if (rc < 0) throw std::runtime_error("Piper synthesis failed");
			if (!chunk.num_samples) continue;
			if (!src) src = start(rate = chunk.sample_rate);
			if (samples) silence(kSentenceGapSec * lengthScale);
			push(gst_buffer_new_memdup(chunk.samples, chunk.num_samples * sizeof(float)), chunk.num_samples);
		}
		if (stopped()) return false;
		if (!src) return true; // Nothing to say.
		silence(kTailSec);
		gst_app_src_end_of_stream(src);
		// Polled: stop() sets the pipeline to NULL, which flushes the bus.
		while (!stopped()) {
			GstBus *bus = gst_element_get_bus(pipeline);
			GstMessage *msg =
					gst_bus_timed_pop_filtered(bus, 50 * GST_MSECOND, GstMessageType(GST_MESSAGE_EOS | GST_MESSAGE_ERROR));
			gst_object_unref(bus);
			if (!msg) continue;
			if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_EOS) {
				gst_message_unref(msg);
				return true;
			}
			GError *err = nullptr;
			gchar *debug = nullptr;
			gst_message_parse_error(msg, &err, &debug);
			LOG_E("TTS output error: %s (%s)", err->message, debug ? debug : "");
			const std::string message = err->message;
			g_error_free(err);
			g_free(debug);
			gst_message_unref(msg);
			throw std::runtime_error("TTS output error: " + message);
		}
		return false;
	}

	// libpiper, unlike the piper CLI, adds no silence between sentences.
	static constexpr double kSentenceGapSec = 0.2;
	// Teardown discards the sink's queued audio, so it must be silence.
	// shortcut: fixed 0.5 s; upgrade to waiting for sink drain if longer-latency outputs still clip.
	static constexpr double kTailSec = 0.5;

	// Unsynced: the device paces playback, so sentences synthesized slower than realtime are delayed, not dropped.
	GstAppSrc *start(int rate) {
		const std::string desc = "appsrc name=src format=time "
														 "caps=audio/x-raw,format=F32LE,layout=interleaved,channels=1,rate=" +
														 std::to_string(rate) + " ! audioconvert ! audioresample ! autoaudiosink sync=false";
		GError *error = nullptr;
		GstElement *p = gst_parse_launch(desc.c_str(), &error);
		{
			std::lock_guard lock(mutex);
			pipeline = p;
		}
		if (error) {
			const std::string message = error->message;
			g_error_free(error);
			throw std::runtime_error("Failed to create TTS output: " + message);
		}
		GstElement *src = gst_bin_get_by_name(GST_BIN(p), "src");
		gst_object_unref(src); // The pipeline keeps it.
		if (gst_element_set_state(p, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE)
			throw std::runtime_error("Failed to start TTS output");
		return GST_APP_SRC(src);
	}

	void release() {
		std::lock_guard lock(mutex);
		if (!pipeline) return;
		gst_element_set_state(pipeline, GST_STATE_NULL);
		gst_object_unref(pipeline);
		pipeline = nullptr;
	}

	void stop(jlong seq) {
		for (auto s = stopSeq.load(); s < seq && !stopSeq.compare_exchange_weak(s, seq);) {}
		std::lock_guard lock(mutex);
		if (pipeline) gst_element_set_state(pipeline, GST_STATE_NULL);
	}
};

PiperVoice &voice(jlong h) { return *reinterpret_cast<PiperVoice *>(h); }
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_player_PiperNative_nativeCreate(JNIEnv *env, jobject,
																																											 jstring model, jstring config,
																																											 jstring espeakData) {
	return jni::guard(env, [&] {
		fermata::runtime::init();
		return reinterpret_cast<jlong>(
				new PiperVoice(jni::toStdString(env, model), jni::toStdString(env, config), jni::toStdString(env, espeakData)));
	});
}

extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_player_PiperNative_nativeSpeak(JNIEnv *env, jobject, jlong h,
																																												 jlong seq, jstring text,
																																												 jint speakerId,
																																												 jfloat lengthScale) {
	return jni::guard(env, [&]() -> jboolean {
		return voice(h).speak(seq, jni::toStdString(env, text), speakerId, lengthScale) ? JNI_TRUE : JNI_FALSE;
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_PiperNative_nativeStop(JNIEnv *, jobject, jlong h,
																																										jlong seq) {
	voice(h).stop(seq);
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_PiperNative_nativeRelease(JNIEnv *, jobject, jlong h) {
	delete &voice(h);
}
