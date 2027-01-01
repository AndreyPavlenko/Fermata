// Android-only glue: replicates the parts of upstream GStreamer.java we need
// (CA cert / fontconfig setup, GST_REGISTRY location) since
// GStreamer is linked statically (gst-full), not via
// libgstreamer_android.so.

#include <csignal>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <exception>
#include <string>
#include <sys/syscall.h>
#include <unistd.h>

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <gio/gio.h>
#include <gst/gst.h>
#include <jni.h>

extern "C" bool fermata_jni_on_load(JavaVM *);
#include <sys/resource.h>

#include "base/JniUtils.h"
#include "base/Log.h"
#include "base/Runtime.h"

namespace {

JavaVM *javaVm = nullptr;
jobject applicationContext = nullptr;
jobject applicationClassLoader = nullptr;

struct sigaction previousActions[NSIG];

// shortcut: log::write locks a mutex and allocates, so a crash inside the logger deadlocks; use a
// preformatted async-signal-safe write if that ever occurs.
void onSignal(int sig, siginfo_t *info, void *) {
	LOG_E("Fatal signal %d (%s), code %d, fault addr %p", sig, strsignal(sig), info->si_code, info->si_addr);
	// Chain to debuggerd for the tombstone: a kernel fault recurs on return, a sent signal is re-queued with its info.
	sigaction(sig, &previousActions[sig], nullptr);
	if (info->si_code <= 0) syscall(SYS_rt_tgsigqueueinfo, getpid(), gettid(), sig, info);
}

void installCrashHandlers() {
	std::set_terminate([] {
		try {
			if (auto ex = std::current_exception()) std::rethrow_exception(ex);
			LOG_E("std::terminate called");
		} catch (const std::exception &e) {
			LOG_E("Uncaught exception: %s", e.what());
		} catch (...) {
			LOG_E("Uncaught unknown exception");
		}
		std::abort();
	});
	struct sigaction sa {};
	sa.sa_sigaction = onSignal;
	// On the alternate stack bionic gives each thread, else a stack overflow can't be handled.
	sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
	for (int sig : {SIGSEGV, SIGBUS, SIGFPE, SIGILL, SIGABRT}) sigaction(sig, &sa, &previousActions[sig]);
}

} // namespace

// androidmedia resolves these accessors from the process symbol table.
extern "C" jobject gst_android_get_application_context() { return applicationContext; }

extern "C" jobject gst_android_get_application_class_loader() { return applicationClassLoader; }

extern "C" JavaVM *gst_android_get_java_vm() { return javaVm; }

// gst-full static build: gst_init() registers all static plugins and GIO modules once.
// dav1ddec defaults to PRIMARY; keep the software AV1 decoder below hardware ones.
extern "C" void fermata_platform_init_gstreamer() {
	setenv("GST_PLUGIN_FEATURE_RANK", "dav1ddec:MARGINAL", 0);
	// subparse falls back to ISO-8859-15 for good once a read splits a UTF-8 char; as fallback, UTF-8 copes with it.
	setenv("GST_SUBTITLE_ENCODING", "UTF-8", 0);
	// GST_DEBUG is parsed by gst_init() below. Respect an existing GST_DEBUG (e.g. set via `adb shell setprop` or
	// launched from a debug harness) instead of overriding it.
	if (!getenv("GST_DEBUG")) {
#ifdef NDEBUG
		setenv("GST_DEBUG", "2,fermata-player:4", 1);
#else
		// Default threshold WARNING(2) everywhere, but bump the categories that matter for diagnosing "URL
		// doesn't play" (source/demux/decode selection, our own player wrapper) to INFO/LOG.
		setenv("GST_DEBUG",
					 "2,fermata-player:5,playbin3:4,uridecodebin3:4,decodebin3:4,"
					 "urisourcebin:4,typefind:5,souphttpsrc:4,rtspsrc:4,amc:5,hlscmafsink:5,fmp4mux:5,"
					 "glwindow:5,glcontext:5,glimagesink:5,playsink:5,subtitleoverlay:5,textoverlay:4,fermatawhisper:5",
					 1);
#endif
	}
	gst_init(nullptr, nullptr);

	// Use software Opus decoding; Android MediaCodec Opus fails on some devices.
	GstCaps *opus = gst_caps_new_empty_simple("audio/x-opus");
	GList *factories = gst_registry_get_feature_list(gst_registry_get(), GST_TYPE_ELEMENT_FACTORY);
	for (GList *it = factories; it; it = it->next) {
		auto *feature = GST_PLUGIN_FEATURE(it->data);
		if (g_str_has_prefix(gst_plugin_feature_get_name(feature), "amcauddec-") &&
				gst_element_factory_can_sink_any_caps(GST_ELEMENT_FACTORY(feature), opus)) {
			gst_plugin_feature_set_rank(feature, GST_RANK_NONE);
		}
	}
	gst_plugin_feature_list_free(factories);
	gst_caps_unref(opus);
}

extern "C" void fermata_lower_worker_priority() { setpriority(PRIO_PROCESS, 0, 5); }

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
	if (!fermata_jni_on_load(vm)) return JNI_ERR;
	Dl_info info{};
	if (dladdr(reinterpret_cast<void *>(&JNI_OnLoad), &info) && info.dli_fname) {
		if (!dlopen(info.dli_fname, RTLD_NOW | RTLD_GLOBAL)) {
			LOG_E("Failed to expose Android GStreamer hooks: %s", dlerror());
			return JNI_ERR;
		}
	} else {
		LOG_E("Failed to locate native library for global symbol lookup");
		return JNI_ERR;
	}
	javaVm = vm;
	installCrashHandlers();
	return JNI_VERSION_1_6;
}

// me.aap.fermata.player.GstAndroid.nativeInit
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstAndroid_nativeInit(JNIEnv *env, jobject,
																																									 jobject context, jstring cacheDir,
																																									 jstring filesDir, jstring caCerts,
																																									 jstring fontsDir,
																																									 jstring fontsFile) {
	jclass contextClass = env->GetObjectClass(context);
	jmethodID getApplicationContext =
			contextClass ? env->GetMethodID(contextClass, "getApplicationContext", "()Landroid/content/Context;") : nullptr;
	jmethodID getClassLoader =
			contextClass ? env->GetMethodID(contextClass, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
	jobject appContext = getApplicationContext ? env->CallObjectMethod(context, getApplicationContext) : nullptr;
	jobject classLoader = (appContext && getClassLoader) ? env->CallObjectMethod(appContext, getClassLoader) : nullptr;
	if (env->ExceptionCheck() || !appContext || !classLoader) {
		LOG_E("Failed to obtain Android application context/class loader");
		env->ExceptionClear();
		if (classLoader) env->DeleteLocalRef(classLoader);
		if (appContext) env->DeleteLocalRef(appContext);
		if (contextClass) env->DeleteLocalRef(contextClass);
		return;
	}
	applicationContext = env->NewGlobalRef(appContext);
	applicationClassLoader = env->NewGlobalRef(classLoader);
	env->DeleteLocalRef(classLoader);
	env->DeleteLocalRef(appContext);
	env->DeleteLocalRef(contextClass);
	if (!applicationContext || !applicationClassLoader) {
		LOG_E("Failed to retain Android application context");
		return;
	}

	std::string cache = jni::toStdString(env, cacheDir);
	std::string files = jni::toStdString(env, filesDir);
	std::string ca = jni::toStdString(env, caCerts);
	std::string fontsDirStr = jni::toStdString(env, fontsDir);
	std::string fontsFileStr = jni::toStdString(env, fontsFile);

	// Must be set before the first gst_init(); fermata::runtime::init() runs it once.
	setenv("HOME", files.c_str(), 1);
	setenv("XDG_DATA_HOME", files.c_str(), 1);
	setenv("TMP", cache.c_str(), 1);
	setenv("TMPDIR", cache.c_str(), 1);
	setenv("XDG_RUNTIME_DIR", cache.c_str(), 1);
	setenv("XDG_CACHE_HOME", cache.c_str(), 1);
	std::string registry = cache + "/registry.bin";
	setenv("GST_REGISTRY", registry.c_str(), 1);
	if (!fontsDirStr.empty()) setenv("FONTCONFIG_PATH", fontsDirStr.c_str(), 1);
	if (!fontsFileStr.empty()) setenv("FONTCONFIG_FILE", fontsFileStr.c_str(), 1);

	fermata::runtime::init();
	// OpenSSL ignores SSL_CERT_FILE when AT_SECURE is set (true for Android app
	// processes), so install the device CA bundle as the GIO default database.
	if (!ca.empty()) {
		GError *err = nullptr;
		if (GTlsDatabase *db = g_tls_file_database_new(ca.c_str(), &err)) {
			g_tls_backend_set_default_database(g_tls_backend_get_default(), db);
			g_object_unref(db);
		} else {
			LOG_E("Failed to load CA bundle %s: %s", ca.c_str(), err->message);
			g_error_free(err);
		}
	}

	LOG_I("gst_init done, GST_DEBUG=%s", getenv("GST_DEBUG"));
}

// me.aap.fermata.player.AndroidSurfaceKt.surfaceToWindow / releaseWindow
// (private top-level Kotlin externals -> static methods on the "...Kt"
// facade class; `internal` would mangle the name with the build variant,
// so the Kotlin side keeps these private and exposes internal wrappers).
extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_player_AndroidSurfaceKt_surfaceToWindow(JNIEnv *env, jclass,
																																															 jobject surface) {
	if (!surface) return 0;
	ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
	return static_cast<jlong>(reinterpret_cast<intptr_t>(window));
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_AndroidSurfaceKt_releaseWindow(JNIEnv *, jclass,
																																														jlong handle) {
	if (handle == 0) return;
	ANativeWindow_release(reinterpret_cast<ANativeWindow *>(static_cast<intptr_t>(handle)));
}
