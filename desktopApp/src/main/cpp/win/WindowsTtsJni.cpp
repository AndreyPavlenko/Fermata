#ifndef NOMINMAX
#define NOMINMAX
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif

#include <jni.h>
#include <windows.h>

#include <roapi.h>
#include <unknwn.h>

#ifdef GetCurrentTime
#undef GetCurrentTime
#endif

#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Media.SpeechSynthesis.h>
#include <winrt/Windows.Storage.Streams.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <exception>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using winrt::Windows::Foundation::IAsyncInfo;
using winrt::Windows::Media::SpeechSynthesis::SpeechSynthesisStream;
using winrt::Windows::Media::SpeechSynthesis::SpeechSynthesizer;
using winrt::Windows::Media::SpeechSynthesis::VoiceInformation;
using winrt::Windows::Storage::Streams::DataReader;

constexpr uint64_t kMaxAudioBytes = 64ULL * 1024 * 1024;

struct Cancelled {};

struct RoScope {
	bool uninit = false;

	RoScope() {
		const HRESULT hr = RoInitialize(RO_INIT_MULTITHREADED);
		if (SUCCEEDED(hr)) {
			uninit = true;
		} else if (hr != RPC_E_CHANGED_MODE) {
			winrt::throw_hresult(hr);
		}
	}

	~RoScope() {
		if (uninit) RoUninitialize();
	}

	RoScope(RoScope const &) = delete;
	RoScope &operator=(RoScope const &) = delete;
};

template <typename T> struct CloseGuard {
	T &obj;
	~CloseGuard() {
		try {
			obj.Close();
		} catch (...) {}
	}
};

struct TtsState {
	std::atomic<jlong> stopSeq{0};
	std::mutex mutex;
	IAsyncInfo active{nullptr};
	jlong activeSeq = 0;

	bool stopped(jlong seq) const { return stopSeq.load(std::memory_order_acquire) >= seq; }

	void stop(jlong seq) {
		for (jlong s = stopSeq.load(std::memory_order_relaxed);
				 s < seq && !stopSeq.compare_exchange_weak(s, seq, std::memory_order_release, std::memory_order_relaxed);) {}
		IAsyncInfo op{nullptr};
		{
			std::lock_guard lock(mutex);
			if (active && activeSeq <= seq) {
				op = active;
				active = nullptr;
			}
		}
		if (op) {
			try {
				op.Cancel();
			} catch (...) {}
		}
	}

	template <typename Op> auto awaitOp(jlong seq, Op const &op) {
		const IAsyncInfo ref = op.template as<IAsyncInfo>();
		{
			std::lock_guard lock(mutex);
			if (stopped(seq)) {
				try {
					ref.Cancel();
				} catch (...) {}
				throw Cancelled{};
			}
			active = ref;
			activeSeq = seq;
		}
		struct Clear {
			TtsState &state;
			IAsyncInfo ref;
			~Clear() {
				std::lock_guard lock(state.mutex);
				if (state.active == ref) state.active = nullptr;
			}
		} clear{*this, ref};
		try {
			auto result = op.get();
			if (stopped(seq)) throw Cancelled{};
			return result;
		} catch (winrt::hresult_canceled const &) {
			throw Cancelled{};
		}
	}
};

TtsState &state() {
	// Intentionally leaked: COM/WinRT objects must not be destroyed during DLL_PROCESS_DETACH.
	static auto *s = new TtsState();
	return *s;
}

winrt::hstring toHString(JNIEnv *env, jstring s) {
	if (!s) return {};
	const jchar *chars = env->GetStringChars(s, nullptr);
	if (!chars) return {};
	const jsize len = env->GetStringLength(s);
	winrt::hstring result(reinterpret_cast<const wchar_t *>(chars), static_cast<uint32_t>(len));
	env->ReleaseStringChars(s, chars);
	return result;
}

jstring toJString(JNIEnv *env, winrt::hstring const &s) {
	return env->NewString(reinterpret_cast<const jchar *>(s.c_str()), static_cast<jsize>(s.size()));
}

void throwRuntime(JNIEnv *env, const std::string &msg) {
	if (!env->ExceptionCheck()) {
		if (jclass cls = env->FindClass("java/lang/RuntimeException")) env->ThrowNew(cls, msg.c_str());
	}
}

std::string formatWinrtError(winrt::hresult_error const &e) {
	char hex[16];
	snprintf(hex, sizeof(hex), "0x%08X", static_cast<unsigned int>(e.code().value));
	const std::string msg = winrt::to_string(e.message());
	return msg.empty() ? std::string("WinRT error ") + hex : msg + " (" + hex + ")";
}
} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_WindowsTtsNative_nativeVoices(JNIEnv *env, jobject) {
	try {
		RoScope ro;
		winrt::hstring defaultId;
		try {
			if (const VoiceInformation def = SpeechSynthesizer::DefaultVoice()) defaultId = def.Id();
		} catch (...) {}

		const auto voices = SpeechSynthesizer::AllVoices();
		const uint32_t count = voices.Size();
		jclass strClass = env->FindClass("java/lang/String");
		if (!strClass) return nullptr;
		jobjectArray result = env->NewObjectArray(static_cast<jsize>(1 + count * 2), strClass, nullptr);
		if (!result) return nullptr;

		jstring defStr = toJString(env, defaultId);
		if (!defStr) return nullptr;
		env->SetObjectArrayElement(result, 0, defStr);
		env->DeleteLocalRef(defStr);

		jsize idx = 1;
		for (VoiceInformation const &v : voices) {
			jstring id = toJString(env, v.Id());
			jstring lang = id ? toJString(env, v.Language()) : nullptr;
			if (!id || !lang) {
				if (id) env->DeleteLocalRef(id);
				if (lang) env->DeleteLocalRef(lang);
				return nullptr;
			}
			env->SetObjectArrayElement(result, idx++, id);
			env->SetObjectArrayElement(result, idx++, lang);
			env->DeleteLocalRef(id);
			env->DeleteLocalRef(lang);
		}
		return result;
	} catch (winrt::hresult_error const &e) {
		throwRuntime(env, formatWinrtError(e));
	} catch (std::exception const &e) {
		throwRuntime(env, e.what());
	} catch (...) {
		throwRuntime(env, "Unknown Windows TTS error");
	}
	return nullptr;
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_me_aap_fermata_WindowsTtsNative_nativeSynthesize(JNIEnv *env, jobject,
																																															jlong seq, jstring text,
																																															jstring voiceId,
																																															jfloat volume) {
	try {
		const winrt::hstring wtext = toHString(env, text);
		const winrt::hstring wvoice = toHString(env, voiceId);
		if (env->ExceptionCheck()) return nullptr;

		TtsState &s = state();
		if (s.stopped(seq)) return nullptr;

		RoScope ro;
		SpeechSynthesizer synth;
		CloseGuard<SpeechSynthesizer> synthGuard{synth};

		if (!wvoice.empty()) {
			VoiceInformation chosen{nullptr};
			for (VoiceInformation const &v : SpeechSynthesizer::AllVoices()) {
				if (v.Id() == wvoice) {
					chosen = v;
					break;
				}
			}
			if (!chosen) throw std::runtime_error("Windows TTS voice not found");
			synth.Voice(chosen);
		}
		try {
			synth.Options().AudioVolume(std::clamp(static_cast<double>(volume), 0.0, 1.0));
		} catch (...) {}

		SpeechSynthesisStream stream = s.awaitOp(seq, synth.SynthesizeTextToStreamAsync(wtext));
		CloseGuard<SpeechSynthesisStream> streamGuard{stream};

		const uint64_t size = stream.Size();
		if (size == 0) return env->NewByteArray(0);
		if (size > kMaxAudioBytes) throw std::runtime_error("Synthesized audio exceeds limit");

		const auto total = static_cast<uint32_t>(size);
		DataReader reader(stream.GetInputStreamAt(0));
		CloseGuard<DataReader> readerGuard{reader};

		std::vector<uint8_t> bytes;
		bytes.reserve(total);
		while (bytes.size() < total) {
			const uint32_t remaining = total - static_cast<uint32_t>(bytes.size());
			const uint32_t loaded = s.awaitOp(seq, reader.LoadAsync(remaining));
			if (loaded == 0) break;
			const size_t offset = bytes.size();
			bytes.resize(offset + loaded);
			reader.ReadBytes(winrt::array_view<uint8_t>(bytes.data() + offset, loaded));
		}

		if (s.stopped(seq)) return nullptr;
		const auto len = static_cast<jsize>(bytes.size());
		jbyteArray out = env->NewByteArray(len);
		if (out && len > 0) env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte *>(bytes.data()));
		return out;
	} catch (Cancelled const &) {
		return nullptr;
	} catch (winrt::hresult_error const &e) {
		throwRuntime(env, formatWinrtError(e));
	} catch (std::exception const &e) {
		throwRuntime(env, e.what());
	} catch (...) {
		throwRuntime(env, "Unknown Windows TTS error");
	}
	return nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_WindowsTtsNative_nativeStop(JNIEnv *, jobject, jlong seq) {
	try {
		RoScope ro;
		state().stop(seq);
	} catch (...) {}
}
