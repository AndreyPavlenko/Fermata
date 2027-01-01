#include "Player.h"
#include "ai/stt/whisper/WhisperTranscriber.h"
#include "base/JniUtils.h"
#include "base/Log.h"
#include "base/Runtime.h"
#include "cast/CastPipeline.h"

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <initializer_list>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#include <gst/gst.h>
#include <jni.h>

extern "C" int OPENSSL_init_crypto(uint64_t opts, const void *settings);
// <openssl/crypto.h> is not on the include path.
constexpr uint64_t OPENSSL_INIT_NO_ATEXIT = 0x00080000UL;

namespace {
struct JniCache {
	JavaVM *vm = nullptr;
	jclass playerClass = nullptr;
	jclass listClass = nullptr;
	jclass audioTrackClass = nullptr;
	jclass subTrackClass = nullptr;
	jmethodID onSnapshot = nullptr;
	jmethodID onStalled = nullptr;
	jmethodID onSourceClosed = nullptr;
	jmethodID onReleased = nullptr;
	jmethodID listCtor = nullptr;
	jmethodID listAdd = nullptr;
	jmethodID audioTrackCtor = nullptr;
	jmethodID subTrackCtor = nullptr;
	jclass castClass = nullptr; // NativeCastProducer
	jmethodID castProbed = nullptr;
	jmethodID castEvent = nullptr;
	jmethodID castError = nullptr;
	jmethodID castCues = nullptr;
	jmethodID castSourceClosed = nullptr;
	jmethodID castReleased = nullptr;
	std::mutex mutex;
};

JniCache cache;

// Attaches a native thread once, until it exits, as a daemon so it doesn't hold up the JVM exit.
// The env is not cached: another library may detach the thread meanwhile.
JNIEnv *attachedEnv() {
	JavaVM *vm = cache.vm;
	JNIEnv *env = nullptr;
	if (!vm) return nullptr;
	const jint result = vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
	if (result == JNI_OK) return env;
#ifdef __ANDROID__
	if (result != JNI_EDETACHED || vm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) return nullptr;
#else
	if (result != JNI_EDETACHED || vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), nullptr) != JNI_OK)
		return nullptr;
#endif
	// Runs before the pthread key destructors, so ahead of ART's check for threads exiting attached.
	thread_local const struct Detach {
		~Detach() {
			if (JavaVM *vm = cache.vm) vm->DetachCurrentThread();
		}
	} detach;
	return env;
}

template <typename T = jobject> struct LocalRef {
	JNIEnv *env;
	T value;
	~LocalRef() {
		if (value) env->DeleteLocalRef(value);
	}
};
template <typename T> LocalRef(JNIEnv *, T) -> LocalRef<T>;

bool checkJni(JNIEnv *env) { return env->ExceptionCheck(); }

// A Kotlin callback threw: the actor keeps running.
void dropException(JNIEnv *env, const char *what) {
	if (!env->ExceptionCheck()) return;
	env->ExceptionClear();
	LOG_E("Kotlin %s callback threw", what);
}

template <typename Tracks, typename Create> jobject trackList(JNIEnv *env, const Tracks &tracks, Create create) {
	jobject list = env->NewObject(cache.listClass, cache.listCtor);
	if (!list || checkJni(env)) return nullptr;
	for (size_t i = 0; i < tracks.size(); ++i) {
		LocalRef item{env, create(i)};
		if (!item.value || checkJni(env)) break;
		env->CallBooleanMethod(list, cache.listAdd, item.value);
		if (checkJni(env)) break;
	}
	return list;
}

jobject audioTrackList(JNIEnv *env, const std::vector<Player::Track> &tracks) {
	return trackList(env, tracks, [&](size_t i) -> jobject {
		LocalRef lang{env, jni::toJString(env, tracks[i].lang)};
		LocalRef codec{env, jni::toJString(env, tracks[i].codec)};
		LocalRef name{env, jni::toJString(env, tracks[i].name)};
		return lang.value && codec.value && name.value
							 ? env->NewObject(cache.audioTrackClass, cache.audioTrackCtor, static_cast<jint>(i), lang.value,
																codec.value, name.value)
							 : nullptr;
	});
}

jobject subtitleTrackList(JNIEnv *env, const std::vector<Player::SubtitleTrack> &tracks) {
	return trackList(env, tracks, [&](size_t i) -> jobject {
		LocalRef id{env, jni::toJString(env, tracks[i].id)};
		LocalRef lang{env, jni::toJString(env, tracks[i].lang)};
		LocalRef name{env, jni::toJString(env, tracks[i].name)};
		return id.value && lang.value && name.value
							 ? env->NewObject(cache.subTrackClass, cache.subTrackCtor, id.value, lang.value,
																static_cast<jboolean>(tracks[i].text), name.value)
							 : nullptr;
	});
}

jobject videoTrackList(JNIEnv *env, const std::vector<std::string> &tracks) {
	return trackList(env, tracks, [&](size_t i) -> jobject { return jni::toJString(env, tracks[i]); });
}

jstring optionalString(JNIEnv *env, const std::string &s) { return s.empty() ? nullptr : jni::toJString(env, s); }

std::string optionalString(JNIEnv *env, jstring s) { return s ? jni::toStdString(env, s) : std::string(); }

// Owns the Kotlin player's global ref. Called on the actor thread, attached once from onActorStart to onActorStop,
// except onStalled from the stall monitor thread.
struct JniCallback : Callback {
	explicit JniCallback(jobject kotlinPlayer) : target(kotlinPlayer) {}

	void onActorStart() override {
		vm = cache.vm;
		if (!vm) return;
		JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char *>("Fermata player"), nullptr};
#ifdef __ANDROID__
		if (vm->AttachCurrentThreadAsDaemon(&env, &args) != JNI_OK) env = nullptr;
#else
		if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), &args) != JNI_OK) env = nullptr;
#endif
	}

	void onActorStop() override {
		jobject player;
		{
			std::lock_guard lock(mutex);
			player = std::exchange(target, nullptr);
		}
		// The start's attach failed: one more try, so the release still reaches Kotlin.
		JNIEnv *e = env ? env : attachedEnv();
		if (!e) return;
		if (player) {
			e->CallVoidMethod(player, cache.onReleased);
			dropException(e, "release");
			e->DeleteGlobalRef(player);
		}
		if (!env) return; // attachedEnv detaches at thread exit
		vm->DetachCurrentThread();
		env = nullptr;
	}

	void onSnapshot(const Player::Snapshot &s) override {
		if (!env || !target) return;
		// Tracks are marshalled only when they changed; null keeps Kotlin's.
		const bool tracks = s.tracksVersion != sentTracks;
		LocalRef video{env, tracks ? videoTrackList(env, s.videoTracks) : nullptr};
		LocalRef audio{env, tracks ? audioTrackList(env, s.audioTracks) : nullptr};
		LocalRef subs{env, tracks ? subtitleTrackList(env, s.subTracks) : nullptr};
		LocalRef error{env, s.error.empty() ? nullptr : jni::toJString(env, s.error.message)};
		LocalRef subtitleError{env, optionalString(env, s.subtitleError)};
		LocalRef translationMissing{env, optionalString(env, s.translationMissing)};
		LocalRef subTrack{env, optionalString(env, s.subTrack)};
		LocalRef subTrack2{env, optionalString(env, s.subTrack2)};
		if (checkJni(env) || (tracks && (!video.value || !audio.value || !subs.value))) {
			dropException(env, "snapshot marshal");
			return;
		}
		env->CallVoidMethod(
				target, cache.onSnapshot, static_cast<jlong>(s.epoch), static_cast<jint>(s.status),
				static_cast<jlong>(s.positionMs), static_cast<jfloat>(s.speed), static_cast<jfloat>(s.volume),
				static_cast<jlong>(s.audioDelayMs), static_cast<jlong>(s.durationMs), static_cast<jboolean>(s.seekable),
				static_cast<jboolean>(s.live), static_cast<jlong>(s.seekTargetMs), static_cast<jint>(s.bufferingPct),
				video.value, static_cast<jint>(s.videoTrack), audio.value, static_cast<jint>(s.audioTrack), subs.value,
				subTrack.value, subTrack2.value, static_cast<jint>(s.error.domain), static_cast<jint>(s.error.code),
				static_cast<jboolean>(s.error.recoverable), error.value, subtitleError.value, translationMissing.value,
				static_cast<jlong>(s.cuesVersion), static_cast<jint>(s.videoWidth), static_cast<jint>(s.videoHeight),
				static_cast<jboolean>(s.stalled));
		if (checkJni(env)) dropException(env, "snapshot");
		else if (tracks) sentTracks = s.tracksVersion;
	}

	void onStalled(bool stalled) override {
		JNIEnv *e = attachedEnv();
		if (!e) return;
		jobject player;
		{
			std::lock_guard lock(mutex);
			player = target ? e->NewLocalRef(target) : nullptr;
		}
		if (!player) return;
		e->CallVoidMethod(player, cache.onStalled, static_cast<jboolean>(stalled));
		dropException(e, "stalled");
		e->DeleteLocalRef(player);
	}

	void onSourceClosed(int64_t sourceToken) override {
		if (!env || !target) return;
		env->CallVoidMethod(target, cache.onSourceClosed, static_cast<jlong>(sourceToken));
		dropException(env, "source closed");
	}

	std::mutex mutex;			// target against the stall monitor thread
	jobject target;				// global ref; written by the actor only
	JavaVM *vm = nullptr; // the actor's, attached from onActorStart to onActorStop
	JNIEnv *env = nullptr;
	uint64_t sentTracks = 0; // Kotlin starts without tracks
};

std::mutex handlesMutex;
std::unordered_map<jlong, std::shared_ptr<Player>> handles;
jlong lastHandle = 0;

// Keeps the player alive for the call even if released meanwhile.
std::shared_ptr<Player> playerOf(jlong id) {
	std::lock_guard<std::mutex> lock(handlesMutex);
	const auto it = handles.find(id);
	return it == handles.end() ? nullptr : it->second;
}

// Commands only enqueue: a failure here is an allocation failure, logged.
template <typename Fn> void command(jlong id, Fn &&fn) {
	jni::boundary(
			[&] {
				if (const auto p = playerOf(id)) fn(*p);
			},
			[](const char *message) { LOG_E("player command failed: %s", message); });
}

// The track id and cues of Kotlin's (track, {start0, end0, ...}, texts); none if malformed or on a JNI exception.
std::optional<std::pair<std::string, std::vector<fermata::subs::Cue>>> cuesOf(JNIEnv *env, jstring track,
																																							jlongArray times, jobjectArray texts) {
	if (!track || !times || !texts) return std::nullopt;
	auto trackId = jni::toStdString(env, track);
	const jsize n = env->GetArrayLength(texts);
	if (env->GetArrayLength(times) < 2 * n) return std::nullopt;
	std::vector<jlong> t(2 * static_cast<size_t>(n));
	env->GetLongArrayRegion(times, 0, 2 * n, t.data());
	if (checkJni(env)) return std::nullopt;
	std::vector<fermata::subs::Cue> cues;
	cues.reserve(n);
	for (jsize i = 0; i < n; i++) {
		LocalRef text{env, env->GetObjectArrayElement(texts, i)};
		if (checkJni(env)) return std::nullopt;
		if (t[2 * i] < 0 || t[2 * i + 1] <= t[2 * i]) continue;
		cues.push_back({static_cast<uint64_t>(t[2 * i]), static_cast<uint64_t>(t[2 * i + 1]),
										// NOLINTNEXTLINE(cppcoreguidelines-pro-type-static-cast-downcast)
										jni::toStdString(env, static_cast<jstring>(text.value))});
		if (checkJni(env)) return std::nullopt;
	}
	return std::pair{std::move(trackId), std::move(cues)};
}

// {long[] {generation, nextIndex, start0, end0, ...}, String[] texts} of the cues of track that source (a Player or
// CastPipeline) stored from fromIndex on; null if none. Reads the store directly, never through the actor.
template <typename Source>
jobjectArray readCues(JNIEnv *env, const std::shared_ptr<Source> &source, jstring track, jint fromIndex,
											jlong generation) {
	return jni::boundary(
			[&]() -> jobjectArray {
				if (!source || !track) return nullptr;
				const auto trackId = jni::toStdString(env, track);
				if (checkJni(env)) return nullptr;
				const auto slice = source->readCues(trackId, static_cast<size_t>(std::max<jint>(0, fromIndex)),
																						static_cast<uint64_t>(generation));
				const auto n = static_cast<jsize>(slice.cues.size());
				std::vector<jlong> t(2 + 2 * static_cast<size_t>(n));
				t[0] = static_cast<jlong>(slice.generation);
				t[1] = static_cast<jlong>(slice.nextIndex);
				for (jsize i = 0; i < n; i++) {
					t[2 + 2 * i] = static_cast<jlong>(slice.cues[i].startMs);
					t[3 + 2 * i] = static_cast<jlong>(slice.cues[i].endMs);
				}
				LocalRef objectClass{env, env->FindClass("java/lang/Object")};
				LocalRef stringClass{env, env->FindClass("java/lang/String")};
				if (!objectClass.value || !stringClass.value) return nullptr;
				LocalRef times{env, env->NewLongArray(static_cast<jsize>(t.size()))};
				LocalRef texts{env, env->NewObjectArray(n, stringClass.value, nullptr)};
				if (!times.value || !texts.value) return nullptr;
				env->SetLongArrayRegion(times.value, 0, static_cast<jsize>(t.size()), t.data());
				for (jsize i = 0; i < n; i++) {
					LocalRef text{env, jni::toJString(env, slice.cues[i].text)};
					if (!text.value) return nullptr;
					env->SetObjectArrayElement(texts.value, i, text.value);
				}
				jobjectArray out = env->NewObjectArray(2, objectClass.value, nullptr);
				if (!out) return nullptr;
				env->SetObjectArrayElement(out, 0, times.value);
				env->SetObjectArrayElement(out, 1, texts.value);
				return out;
			},
			[](const char *message) {
				LOG_E("read cues failed: %s", message);
				return nullptr;
			});
}

bool cacheMethod(JNIEnv *env, jclass cls, jmethodID &out, const char *name, const char *sig) {
	out = env->GetMethodID(cls, name, sig);
	return out && !env->ExceptionCheck();
}

void clearCache(JNIEnv *env) {
	for (jclass *cls :
			 {&cache.playerClass, &cache.castClass, &cache.listClass, &cache.audioTrackClass, &cache.subTrackClass}) {
		if (*cls) env->DeleteGlobalRef(*cls);
		*cls = nullptr;
	}
}

jclass globalClass(JNIEnv *env, jclass cls) {
	if (!cls) return nullptr;
	auto ref = static_cast<jclass>(env->NewGlobalRef(cls)); // NOLINT(cppcoreguidelines-pro-type-static-cast-downcast)
	env->DeleteLocalRef(cls);
	return ref;
}

// Caller holds cache.mutex. The classes the callbacks marshal, once.
bool initTrackClasses(JNIEnv *env) {
	if (cache.listClass) return true;
	const auto load = [&](const char *name) {
		return env->ExceptionCheck() ? static_cast<jclass>(nullptr) : globalClass(env, env->FindClass(name));
	};
	cache.listClass = load("java/util/ArrayList");
	cache.audioTrackClass = load("me/aap/fermata/player/AudioTrack");
	cache.subTrackClass = load("me/aap/fermata/player/SubTrack");
	const bool ok = !checkJni(env) && cache.listClass && cache.audioTrackClass && cache.subTrackClass &&
									cacheMethod(env, cache.listClass, cache.listCtor, "<init>", "()V") &&
									cacheMethod(env, cache.listClass, cache.listAdd, "add", "(Ljava/lang/Object;)Z") &&
									cacheMethod(env, cache.audioTrackClass, cache.audioTrackCtor, "<init>",
															"(ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V") &&
									// The Kotlin constructor taking the TrackId value class unboxed (private: JNI ignores access).
									cacheMethod(env, cache.subTrackClass, cache.subTrackCtor, "<init>",
															"(Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;)V");
	if (!ok) clearCache(env);
	return ok;
}

// Caller holds cache.mutex. The class of self and its callbacks (methods), once.
template <typename Methods> bool initClass(JNIEnv *env, jobject self, jclass &cls, Methods &&methods) {
	if (cls) return true;
	if (!initTrackClasses(env)) return false;
	cls = env->ExceptionCheck() ? nullptr : globalClass(env, env->GetObjectClass(self));
	const bool ok = cls && !checkJni(env) && methods(cls);
	if (!ok && cls) {
		env->DeleteGlobalRef(cls);
		cls = nullptr;
	}
	return ok;
}

bool initCache(JNIEnv *env, jobject self) {
	return initClass(env, self, cache.playerClass, [&](jclass c) {
		return cacheMethod(env, c, cache.onSnapshot, "onSnapshot",
											 "(JIJFFJJZZJILjava/util/List;ILjava/util/List;ILjava/util/List;Ljava/lang/String;"
											 "Ljava/lang/String;IIZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;JIIZ)V") &&
					 cacheMethod(env, c, cache.onStalled, "onStalled", "(Z)V") &&
					 cacheMethod(env, c, cache.onSourceClosed, "onSourceClosed", "(J)V") &&
					 cacheMethod(env, c, cache.onReleased, "onNativeReleased", "()V");
	});
}

bool initCastCache(JNIEnv *env, jobject self) {
	return initClass(env, self, cache.castClass, [&](jclass c) {
		return cacheMethod(env, c, cache.castProbed, "onProbed",
											 "(JJZZLjava/util/List;Ljava/util/List;Ljava/util/List;)V") &&
					 cacheMethod(env, c, cache.castEvent, "onEvent", "(JILjava/lang/String;)V") &&
					 cacheMethod(env, c, cache.castError, "onError", "(JIIZLjava/lang/String;)V") &&
					 cacheMethod(env, c, cache.castCues, "onCues", "(J)V") &&
					 cacheMethod(env, c, cache.castSourceClosed, "onSourceClosed", "(J)V") &&
					 cacheMethod(env, c, cache.castReleased, "onNativeReleased", "()V");
	});
}

// Owns the Kotlin cast producer's global ref; called on the cast actor thread, attached from onActorStart to
// onActorStop.
struct CastJniCallback : fermata::cast::CastCallback {
	explicit CastJniCallback(jobject kotlinProducer) : target(kotlinProducer) {}

	void onActorStart() override {
		vm = cache.vm;
		if (!vm) return;
		JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char *>("Fermata cast"), nullptr};
#ifdef __ANDROID__
		if (vm->AttachCurrentThreadAsDaemon(&env, &args) != JNI_OK) env = nullptr;
#else
		if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), &args) != JNI_OK) env = nullptr;
#endif
	}

	void onActorStop() override {
		// The start's attach failed: one more try, so the release still reaches Kotlin.
		JNIEnv *e = env ? env : attachedEnv();
		if (!e) return;
		e->CallVoidMethod(target, cache.castReleased);
		dropException(e, "cast release");
		e->DeleteGlobalRef(std::exchange(target, nullptr));
		if (!env) return; // attachedEnv detaches at thread exit
		vm->DetachCurrentThread();
		env = nullptr;
	}

	void onProbed(int64_t gen, const fermata::cast::Probe &p) override {
		if (!env) return;
		LocalRef video{env, videoTrackList(env, p.videoTracks)};
		LocalRef audio{env, audioTrackList(env, p.audioTracks)};
		LocalRef subs{env, subtitleTrackList(env, p.subTracks)};
		if (checkJni(env) || !video.value || !audio.value || !subs.value) return dropException(env, "probe marshal");
		env->CallVoidMethod(target, cache.castProbed, static_cast<jlong>(gen), static_cast<jlong>(p.durationMs),
												static_cast<jboolean>(p.seekable), static_cast<jboolean>(p.live), video.value, audio.value,
												subs.value);
		dropException(env, "probed");
	}

	void onEvent(int64_t gen, fermata::cast::CastEvent type, const std::string &text) override {
		if (!env) return;
		LocalRef s{env, jni::toJString(env, text)};
		if (!s.value) return dropException(env, "event marshal");
		env->CallVoidMethod(target, cache.castEvent, static_cast<jlong>(gen), static_cast<jint>(type), s.value);
		dropException(env, "event");
	}

	void onError(int64_t gen, const fermata::policy::PlayerError &e) override {
		if (!env) return;
		LocalRef message{env, jni::toJString(env, e.message)};
		if (!message.value) return dropException(env, "error marshal");
		env->CallVoidMethod(target, cache.castError, static_cast<jlong>(gen), static_cast<jint>(e.domain),
												static_cast<jint>(e.code), static_cast<jboolean>(e.recoverable), message.value);
		dropException(env, "error");
	}

	void onCues(uint64_t version) override {
		if (!env) return;
		env->CallVoidMethod(target, cache.castCues, static_cast<jlong>(version));
		dropException(env, "cues");
	}

	void onSourceClosed(int64_t sourceToken) override {
		if (!env) return;
		env->CallVoidMethod(target, cache.castSourceClosed, static_cast<jlong>(sourceToken));
		dropException(env, "cast source closed");
	}

	jobject target; // global ref
	JavaVM *vm = nullptr;
	JNIEnv *env = nullptr;
};

std::unordered_map<jlong, std::shared_ptr<fermata::cast::CastPipeline>> castHandles; // under handlesMutex

std::shared_ptr<fermata::cast::CastPipeline> castOf(jlong id) {
	std::lock_guard<std::mutex> lock(handlesMutex);
	const auto it = castHandles.find(id);
	return it == castHandles.end() ? nullptr : it->second;
}

// Commands only enqueue: a failure here is an allocation failure, logged.
template <typename Fn> void castCommand(jlong id, Fn &&fn) {
	jni::boundary(
			[&] {
				if (const auto p = castOf(id)) fn(*p);
			},
			[](const char *message) { LOG_E("cast command failed: %s", message); });
}
} // namespace

extern "C" JNIEXPORT bool JNICALL fermata_jni_on_load(JavaVM *vm) {
	// TLS workers can outlive native pipelines; never free OpenSSL's shared state at exit.
	if (OPENSSL_init_crypto(OPENSSL_INIT_NO_ATEXIT, nullptr) != 1) {
		fprintf(stderr, "Fermata: failed to initialize OpenSSL without atexit cleanup\n");
		return false;
	}
	std::lock_guard<std::mutex> lock(cache.mutex);
	cache.vm = vm;
	return true;
}

extern "C" JNIEXPORT void JNICALL fermata_jni_on_unload(JavaVM *vm) {
	JNIEnv *env = nullptr;
	if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return;
	decltype(handles) active;
	decltype(castHandles) casts;
	{
		std::lock_guard<std::mutex> lock(handlesMutex);
		active.swap(handles);
		casts.swap(castHandles);
	}
	for (auto &[id, player] : active) player->releaseAsync();
	for (auto &[id, cast] : casts) cast->releaseAsync();
	// The actors call into the JVM until they stop.
	bool stopped = true;
	for (auto &[id, player] : active) stopped &= player->awaitReleased(std::chrono::seconds(1));
	for (auto &[id, cast] : casts) stopped &= cast->awaitReleased(std::chrono::seconds(1));
	active.clear();
	casts.clear();
	// A timed-out actor may still use the cached refs once it unblocks: leak them instead.
	if (!stopped) return;
	std::lock_guard<std::mutex> lock(cache.mutex);
	clearCache(env);
	cache.vm = nullptr;
}

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_player_GstPlayer_nativeCreate(JNIEnv *env, jobject self) {
	return jni::boundary(
			[&]() -> jlong {
				{
					std::lock_guard<std::mutex> lock(cache.mutex);
					if (!initCache(env, self)) return 0;
				}
				jobject target = env->NewGlobalRef(self);
				if (!target || checkJni(env)) {
					if (target) env->DeleteGlobalRef(target);
					return 0;
				}
				std::shared_ptr<Player> player;
				try {
					player = std::make_shared<Player>(std::make_shared<JniCallback>(target));
				} catch (...) {
					// The actor never started, so nothing else releases it.
					env->DeleteGlobalRef(target);
					throw;
				}
				std::lock_guard<std::mutex> lock(handlesMutex);
				const jlong id = ++lastHandle;
				handles.emplace(id, std::move(player));
				return id;
			},
			[](const char *message) {
				LOG_E("player create failed: %s", message);
				return jlong{0};
			});
}

// Surface calls run on the caller's thread through SurfaceBinding, never on the actor.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeAttachSurface(JNIEnv *, jobject, jlong id,
																																													 jlong handle) {
	command(id, [&](Player &p) { p.attachSurface(static_cast<uintptr_t>(handle)); });
}
extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_player_GstPlayer_nativeDetachSurface(JNIEnv *, jobject,
																																															 jlong id, jlong expected,
																																															 jlong fallback,
																																															 jlong timeoutMs) {
	bool detached = true;
	command(id, [&](Player &p) {
		detached = p.detachSurface(static_cast<uintptr_t>(expected), static_cast<uintptr_t>(fallback), timeoutMs);
	});
	return detached ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeExposeSurface(JNIEnv *, jobject,
																																													 jlong id) {
	command(id, [](Player &p) { p.exposeSurface(); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeOpen(
		JNIEnv *env, jobject, jlong id, jstring uri, jobjectArray headers, jlong sourceToken, jlong startMs,
		jstring cuesKey, jint videoTrack, jint audioTrack, jstring subPrimary, jstring subSecondary) {
	command(id, [&](Player &p) {
		if (!uri) return;
		std::string next = jni::toStdString(env, uri);
		std::vector<std::string> nextHeaders = jni::strings(env, headers);
		std::string key = optionalString(env, cuesKey);
		Player::Selection selection{videoTrack, audioTrack, optionalString(env, subPrimary),
																optionalString(env, subSecondary)};
		if (checkJni(env)) return;
		p.prepare(std::move(next), std::move(nextHeaders), sourceToken, std::max<jlong>(0, startMs), std::move(key),
							std::move(selection));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativePlay(JNIEnv *, jobject, jlong id) {
	command(id, [](Player &p) { p.play(); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativePause(JNIEnv *, jobject, jlong id) {
	command(id, [](Player &p) { p.pause(); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeStop(JNIEnv *, jobject, jlong id) {
	command(id, [](Player &p) { p.stop(); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSeek(JNIEnv *, jobject, jlong id,
																																									jlong posMs, jboolean accurate) {
	command(id, [&](Player &p) { p.seekTo(static_cast<uint64_t>(std::max<jlong>(0, posMs)), accurate == JNI_TRUE); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSync(JNIEnv *, jobject, jlong id) {
	command(id, [](Player &p) { p.sync(); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetAudioTrack(JNIEnv *, jobject, jlong id,
																																													 jint index) {
	command(id, [&](Player &p) { p.setAudioStream(index); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetVideoTrack(JNIEnv *, jobject, jlong id,
																																													 jint index) {
	command(id, [&](Player &p) { p.setVideoStream(index); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetAudioDelay(JNIEnv *, jobject, jlong id,
																																													 jlong delayNs) {
	command(id, [&](Player &p) { p.setAudioDelay(delayNs); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetSpeed(JNIEnv *, jobject, jlong id,
																																											jfloat speed) {
	command(id, [&](Player &p) { p.setSpeed(speed); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetVolume(JNIEnv *, jobject, jlong id,
																																											 jfloat volume) {
	command(id, [&](Player &p) { p.setVolume(volume); });
}
extern "C" JNIEXPORT jint JNICALL Java_me_aap_fermata_player_GstPlayer_00024Companion_nativeMaxLookahead(JNIEnv *,
																																																				 jobject) {
	return static_cast<jint>(maxLookaheadSec);
}
extern "C" JNIEXPORT jstring JNICALL
Java_me_aap_fermata_player_GstPlayer_00024Companion_nativeIso639Alias(JNIEnv *env, jobject, jstring code) {
	return jni::toJString(env, iso639Alias(jni::toStdString(env, code)));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_me_aap_fermata_player_GstPlayer_00024Companion_nativeWhisperLanguages(JNIEnv *env, jobject) {
	const auto &langs = whisperLanguages();
	jclass str = env->FindClass("java/lang/String");
	if (!str) return nullptr;
	jobjectArray arr = env->NewObjectArray(static_cast<jsize>(langs.size()), str, nullptr);
	for (jsize i = 0; arr && i < static_cast<jsize>(langs.size()); ++i) {
		jstring s = env->NewStringUTF(langs[i].c_str());
		if (!s) return nullptr;
		env->SetObjectArrayElement(arr, i, s);
		env->DeleteLocalRef(s);
	}
	return arr;
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetSubTracks(JNIEnv *env, jobject,
																																													jlong id, jstring primary,
																																													jstring secondary) {
	command(id, [&](Player &p) {
		auto first = optionalString(env, primary);
		auto second = optionalString(env, secondary);
		if (checkJni(env)) return;
		p.setSubtitleStreams(std::move(first), std::move(second));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetMaxBitrate(JNIEnv *, jobject, jlong id,
																																													 jint bps) {
	command(id, [&](Player &p) { p.setMaxBitrate(static_cast<uint32_t>(std::max<jint>(0, bps))); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetMaxVideoSize(JNIEnv *, jobject,
																																														 jlong id, jint width,
																																														 jint height) {
	command(id, [&](Player &p) {
		p.setMaxVideoSize(static_cast<uint32_t>(std::max<jint>(0, width)),
											static_cast<uint32_t>(std::max<jint>(0, height)));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetSubtitleScale(JNIEnv *, jobject,
																																															jlong id, jint scale) {
	command(id, [&](Player &p) { p.setSubtitleScale(scale); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetVideoScale(JNIEnv *, jobject, jlong id,
																																													 jint scale) {
	command(id, [&](Player &p) { p.setVideoScale(scale); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeAddSubTrack(JNIEnv *env, jobject, jlong id,
																																												 jstring track, jstring uri,
																																												 jobjectArray headers,
																																												 jstring lang) {
	command(id, [&](Player &p) {
		if (!track || !uri) return;
		auto trackId = jni::toStdString(env, track);
		auto uriStr = jni::toStdString(env, uri);
		auto hdrs = headers ? jni::strings(env, headers) : std::vector<std::string>();
		auto langStr = jni::toStdString(env, lang);
		if (checkJni(env)) return;
		p.addSubtitleStream(std::move(trackId), std::move(uriStr), std::move(hdrs), std::move(langStr));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeAddCues(JNIEnv *env, jobject, jlong id,
																																										 jstring track, jlongArray times,
																																										 jobjectArray texts) {
	command(id, [&](Player &p) {
		if (auto cues = cuesOf(env, track, times, texts)) p.addCues(std::move(cues->first), std::move(cues->second));
	});
}
// Direct store read, never through the actor.
extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_player_GstPlayer_nativeReadCues(JNIEnv *env, jobject,
																																															jlong id, jstring track,
																																															jint fromIndex,
																																															jlong generation) {
	return readCues(env, playerOf(id), track, fromIndex, generation);
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeSetTrackFile(JNIEnv *env, jobject,
																																													jlong id, jstring track,
																																													jstring uri) {
	command(id, [&](Player &p) {
		if (!track || !uri) return;
		auto trackId = jni::toStdString(env, track);
		auto uriStr = jni::toStdString(env, uri);
		if (checkJni(env)) return;
		p.setTrackFile(std::move(trackId), std::move(uriStr));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeTranslateSubtitles(
		JNIEnv *env, jobject, jlong id, jstring translator, jstring modelsDir, jstring lang, jstring src, jstring srcLang) {
	command(id, [&](Player &p) {
		if (!translator || !modelsDir || !lang || !src) return;
		auto impl = jni::toStdString(env, translator);
		auto dir = jni::toStdString(env, modelsDir);
		auto language = jni::toStdString(env, lang);
		auto source = jni::toStdString(env, src);
		auto sourceLang = jni::toStdString(env, srcLang);
		if (checkJni(env)) return;
		p.translate(std::move(impl), std::move(dir), std::move(language), std::move(source), std::move(sourceLang));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeGenerateSubtitles(
		JNIEnv *env, jobject, jlong id, jstring modelPath, jstring vadModelPath, jstring lang, jboolean useGpu,
		jint lookaheadMs) {
	command(id, [&](Player &p) {
		if (!modelPath) return;
		auto model = jni::toStdString(env, modelPath);
		auto vad = jni::toStdString(env, vadModelPath);
		auto language = jni::toStdString(env, lang);
		if (checkJni(env)) return;
		p.transcribe(std::move(model), std::move(vad), std::move(language), useGpu, static_cast<guint>(lookaheadMs));
	});
}
// Queues the teardown and returns; onNativeReleased reports its end.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_nativeRelease(JNIEnv *, jobject, jlong id) {
	std::shared_ptr<Player> player;
	{
		std::lock_guard<std::mutex> lock(handlesMutex);
		if (auto node = handles.extract(id)) player = std::move(node.mapped());
	}
	if (player) player->releaseAsync();
}
// Never throws: the caller is a shutdown hook that must reach its exit call.
extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_player_GstPlayer_nativeShutdownAll(JNIEnv *, jclass,
																																														 jlong timeoutMs) {
	return jni::boundary([&] { return static_cast<jboolean>(fermata::runtime::shutdownAllPlayers(timeoutMs)); },
											 [](const char *message) { LOG_E("Player shutdown failed: %s", message); });
}

// -- me.aap.fermata.cast.NativeCastProducer ------------------------------------

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeCreate(JNIEnv *env, jobject self) {
	return jni::boundary(
			[&]() -> jlong {
				{
					std::lock_guard<std::mutex> lock(cache.mutex);
					if (!initCastCache(env, self)) return 0;
				}
				jobject target = env->NewGlobalRef(self);
				if (!target || checkJni(env)) {
					if (target) env->DeleteGlobalRef(target);
					return 0;
				}
				std::shared_ptr<fermata::cast::CastPipeline> cast;
				try {
					cast = std::make_shared<fermata::cast::CastPipeline>(std::make_shared<CastJniCallback>(target));
				} catch (...) {
					env->DeleteGlobalRef(target);
					throw;
				}
				std::lock_guard<std::mutex> lock(handlesMutex);
				const jlong id = ++lastHandle;
				castHandles.emplace(id, std::move(cast));
				return id;
			},
			[](const char *message) {
				LOG_E("cast create failed: %s", message);
				return jlong{0};
			});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeOpen(
		JNIEnv *env, jobject, jlong id, jlong gen, jstring uri, jobjectArray headers, jlong sourceToken, jstring cuesKey,
		jint videoTrack, jint audioTrack, jstring subPrimary, jstring subSecondary, jint maxHeight, jboolean hevc,
		jboolean uhd) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (!uri) return;
		auto next = jni::toStdString(env, uri);
		auto nextHeaders = jni::strings(env, headers);
		auto key = optionalString(env, cuesKey);
		PlayerSelection selection{videoTrack, audioTrack, optionalString(env, subPrimary),
															optionalString(env, subSecondary)};
		if (checkJni(env)) return;
		p.open(gen, std::move(next), std::move(nextHeaders), sourceToken, std::move(key), std::move(selection),
					 {maxHeight, hevc == JNI_TRUE, uhd == JNI_TRUE});
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeProduce(
		JNIEnv *env, jobject, jlong id, jlong gen, jlong media, jstring dir, jlong startMs, jint videoTrack,
		jint audioTrack, jstring subPrimary, jstring subSecondary, jboolean burnIn, jboolean yellow, jint subScale,
		jint maxFiles) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (!dir) return;
		fermata::cast::CastPipeline::Output out{
				media,
				jni::toStdString(env, dir),
				std::max<jlong>(0, startMs),
				{videoTrack, audioTrack, optionalString(env, subPrimary), optionalString(env, subSecondary)},
				burnIn == JNI_TRUE,
				yellow == JNI_TRUE,
				subScale,
				static_cast<unsigned>(std::max<jint>(1, maxFiles))};
		if (checkJni(env)) return;
		p.produce(gen, std::move(out));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeIdle(JNIEnv *, jobject, jlong id,
																																												 jlong media) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) { p.idle(media); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeStop(JNIEnv *, jobject, jlong id) {
	castCommand(id, [](fermata::cast::CastPipeline &p) { p.stop(); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeSetSubTracks(JNIEnv *env, jobject,
																																																 jlong id,
																																																 jstring primary,
																																																 jstring secondary) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		auto first = optionalString(env, primary);
		auto second = optionalString(env, secondary);
		if (checkJni(env)) return;
		p.setSubtitles(std::move(first), std::move(second));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeUpdateReceiver(JNIEnv *, jobject,
																																																	 jlong id,
																																																	 jlong positionMs,
																																																	 jboolean paused) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) { p.updateReceiver(positionMs, paused == JNI_TRUE); });
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeAddSubTrack(
		JNIEnv *env, jobject, jlong id, jstring track, jstring uri, jobjectArray headers, jstring lang) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (!track || !uri) return;
		auto trackId = jni::toStdString(env, track);
		auto uriStr = jni::toStdString(env, uri);
		auto hdrs = headers ? jni::strings(env, headers) : std::vector<std::string>();
		auto langStr = jni::toStdString(env, lang);
		if (checkJni(env)) return;
		p.addSubtitleStream(std::move(trackId), std::move(uriStr), std::move(hdrs), std::move(langStr));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeAddCues(JNIEnv *env, jobject,
																																														jlong id, jstring track,
																																														jlongArray times,
																																														jobjectArray texts) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (auto cues = cuesOf(env, track, times, texts)) p.addCues(std::move(cues->first), std::move(cues->second));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeSetTrackFile(JNIEnv *env, jobject,
																																																 jlong id,
																																																 jstring track,
																																																 jstring uri) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (!track || !uri) return;
		auto trackId = jni::toStdString(env, track);
		auto uriStr = jni::toStdString(env, uri);
		if (checkJni(env)) return;
		p.setTrackFile(std::move(trackId), std::move(uriStr));
	});
}
extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeReadCues(
		JNIEnv *env, jobject, jlong id, jstring track, jint fromIndex, jlong generation) {
	return readCues(env, castOf(id), track, fromIndex, generation);
}
// Direct store read, never through the actor.
extern "C" JNIEXPORT jstring JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeSidecar(
		JNIEnv *env, jobject, jlong id, jstring primary, jstring secondary, jboolean yellow) {
	return jni::boundary(
			[&]() -> jstring {
				const auto p = castOf(id);
				if (!p || !primary) return nullptr;
				auto first = jni::toStdString(env, primary);
				auto second = optionalString(env, secondary);
				if (checkJni(env)) return nullptr;
				return jni::toJString(env, p->sidecarVtt(first, second, yellow == JNI_TRUE));
			},
			[](const char *message) {
				LOG_E("cast sidecar failed: %s", message);
				return static_cast<jstring>(nullptr);
			});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeTranslateSubtitles(
		JNIEnv *env, jobject, jlong id, jstring translator, jstring modelsDir, jstring lang, jstring src, jstring srcLang) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (!translator || !modelsDir || !lang || !src) return;
		auto impl = jni::toStdString(env, translator);
		auto dir = jni::toStdString(env, modelsDir);
		auto language = jni::toStdString(env, lang);
		auto source = jni::toStdString(env, src);
		auto sourceLang = jni::toStdString(env, srcLang);
		if (checkJni(env)) return;
		p.translate(std::move(impl), std::move(dir), std::move(language), std::move(source), std::move(sourceLang));
	});
}
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeGenerateSubtitles(
		JNIEnv *env, jobject, jlong id, jstring modelPath, jstring vadModelPath, jstring lang, jboolean useGpu,
		jint lookaheadMs) {
	castCommand(id, [&](fermata::cast::CastPipeline &p) {
		if (!modelPath) return;
		auto model = jni::toStdString(env, modelPath);
		auto vad = jni::toStdString(env, vadModelPath);
		auto language = jni::toStdString(env, lang);
		if (checkJni(env)) return;
		p.transcribe(std::move(model), std::move(vad), std::move(language), useGpu == JNI_TRUE,
								 static_cast<unsigned>(std::max<jint>(0, lookaheadMs)));
	});
}
// Queues the teardown and returns; onNativeReleased reports its end.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_cast_NativeCastProducer_nativeRelease(JNIEnv *, jobject,
																																														jlong id) {
	std::shared_ptr<fermata::cast::CastPipeline> cast;
	{
		std::lock_guard<std::mutex> lock(handlesMutex);
		if (auto node = castHandles.extract(id)) cast = std::move(node.mapped());
	}
	if (cast) cast->releaseAsync();
}
