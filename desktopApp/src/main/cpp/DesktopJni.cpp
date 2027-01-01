#include <glib.h>
#include <gst/gst.h>
#include <jawt.h>
#include <jawt_md.h>
#include <jni.h>

extern "C" bool fermata_jni_on_load(JavaVM *);

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <iterator>
#include <string>

#include "base/JniUtils.h"
#ifndef _WIN32
#include <dlfcn.h>
#endif
#ifdef __linux__
#include <unistd.h>
#endif

// Called once by fermata::runtime::init().
extern "C" void fermata_platform_init_gstreamer() {
	if (glib_major_version != GLIB_MAJOR_VERSION || glib_minor_version < GLIB_MINOR_VERSION) {
		fprintf(stderr,
						"Fermata: wrong GLib loaded: runtime %d.%d.%d, built against "
						"%d.%d.%d (a system GLib was mapped before libFermata.so)\n",
						glib_major_version, glib_minor_version, glib_micro_version, GLIB_MAJOR_VERSION, GLIB_MINOR_VERSION,
						GLIB_MICRO_VERSION);
	}

	// The JVM handles its own SIGSEGVs; GStreamer's trap would misreport them as plugin crashes.
	gst_segtrap_set_enabled(FALSE);
#ifdef __linux__
	// JAWT exposes an X11 Window; don't let GStreamer choose an incompatible GBM backend.
	if (!getenv("GST_GL_WINDOW")) setenv("GST_GL_WINDOW", "x11", 0);
	if (!getenv("GST_GL_PLATFORM")) setenv("GST_GL_PLATFORM", "glx", 0);
	if (void *x11 = dlopen("libX11.so.6", RTLD_LAZY)) {
		auto setIOErrorHandler = reinterpret_cast<XIOErrorHandler (*)(XIOErrorHandler)>(dlsym(x11, "XSetIOErrorHandler"));
		if (setIOErrorHandler) {
			setIOErrorHandler([](Display *) -> int {
				// Skip atexit handlers: NVIDIA teardown can hang after the X connection dies.
				constexpr char message[] = "Fermata: X connection lost; exiting\n";
				[[maybe_unused]] const auto written = write(STDERR_FILENO, message, sizeof(message) - 1);
				_exit(1);
			});
		}
	}
#endif
	// dav1ddec defaults to PRIMARY; keep the software AV1 decoder below hardware ones.
	g_setenv("GST_PLUGIN_FEATURE_RANK", "dav1ddec:MARGINAL", 0);
	// subparse falls back to ISO-8859-15 for good once a read splits a UTF-8 char; as fallback, UTF-8 copes with it.
	g_setenv("GST_SUBTITLE_ENCODING", "UTF-8", 0);
	// WARNING everywhere, INFO for the player wrapper, unless GST_DEBUG is set.
	g_setenv("GST_DEBUG", "2,fermata-player:4", 0);
#ifdef _WIN32
	HMODULE module = nullptr;
	wchar_t file[32768];
	if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
													reinterpret_cast<LPCWSTR>(fermata_platform_init_gstreamer), &module) ||
			!GetModuleFileNameW(module, file, static_cast<DWORD>(std::size(file)))) {
		gst_init(nullptr, nullptr);
		return;
	}
	// GLib and GStreamer take UTF-8 paths on Windows.
	const std::u8string root = std::filesystem::path(file).parent_path().u8string();
	const std::string rootPath(reinterpret_cast<const char *>(root.data()), root.size());
#else
	Dl_info info{};
	if (!dladdr(reinterpret_cast<void *>(fermata_platform_init_gstreamer), &info) || !info.dli_fname) {
		gst_init(nullptr, nullptr);
		return;
	}

	const std::filesystem::path root = std::filesystem::path(info.dli_fname).parent_path();
	const std::string rootPath = root.string();
#endif
	auto setPath = [](const char *name, const std::string &value) { g_setenv(name, value.c_str(), 1); };
	// Scan plugins in-process: avoids forking the JVM; no plugin scanner is bundled.
	g_setenv("GST_REGISTRY_FORK", "no", 1);
	setPath("GST_PLUGIN_SYSTEM_PATH_1_0", rootPath + "/gstreamer-1.0");
	setPath("GST_PLUGIN_PATH_1_0", rootPath + "/gstreamer-1.0");
	setPath("GIO_MODULE_DIR", rootPath + "/gio-modules");
#ifdef _WIN32
	// Same directory as JVMPlatform.cacheDirPath. Not g_get_user_cache_dir: that is Temporary Internet Files here.
	const char *localAppData = g_getenv("LOCALAPPDATA");
	const std::string cacheDir = localAppData ? std::string(localAppData) + "/Fermata/cache" : "";
#else
	// Bundled OpenSSL and fontconfig have prefix-relative defaults; point them at the host's files.
	auto setFirstExisting = [](const char *name, std::initializer_list<const char *> paths) {
		if (getenv(name)) return;
		for (const char *p : paths) {
			if (std::filesystem::exists(p)) {
				setenv(name, p, 1);
				return;
			}
		}
	};
	setFirstExisting("SSL_CERT_FILE", {"/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt",
																		 "/etc/ssl/ca-bundle.pem", "/etc/ssl/cert.pem"});
	setFirstExisting("FONTCONFIG_FILE", {"/etc/fonts/fonts.conf"});

	const char *cache = getenv("XDG_CACHE_HOME");
	std::string cachePath = cache ? cache : "";
	if (cachePath.empty()) {
		const char *home = getenv("HOME");
		if (home) cachePath = std::string(home) + "/.cache";
	}
	const std::string cacheDir = cachePath.empty() ? "" : cachePath + "/Fermata";
#endif
	if (!cacheDir.empty()) {
		g_mkdir_with_parents(cacheDir.c_str(), 0755);
		setPath("GST_REGISTRY", cacheDir + "/registry.bin");
	}
	gst_init(nullptr, nullptr);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
	if (!fermata_jni_on_load(vm)) return JNI_ERR;
#ifdef __linux__
	// androidx sqliteJni exports its embedded sqlite3_* with default visibility and binds lazily, so
	// calls resolved after a system libsqlite3 joins the global scope (via GStreamer/GIO deps) go to
	// the foreign SQLite and crash. Bind everything now, preferring its own symbols; the JVM's later
	// System.loadLibrary("sqliteJni") gets this same handle.
	// Not &JNI_OnLoad: that resolves through the global scope to another library's JNI_OnLoad.
	static const char anchor = 0;
	Dl_info info{};
	if (dladdr(&anchor, &info) && info.dli_fname) {
		const auto path = std::filesystem::path(info.dli_fname).parent_path() / "libsqliteJni.so";
		if (!dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND))
			fprintf(stderr, "Fermata: failed to preload %s: %s\n", path.c_str(), dlerror());
	}
#endif
	return JNI_VERSION_1_6;
}

#ifndef __linux__
extern "C" void fermata_lower_worker_priority() {}
#endif

// Skips atexit handlers: NVDEC's handler joins decoder workers and can deadlock.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_MainKt_fastExit(JNIEnv *, jclass, jint code) { std::_Exit(code); }

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_MainKt_setEnv(JNIEnv *env, jclass, jstring name, jstring value) {
	const std::string n = jni::toStdString(env, name);
	if (jni::check(env)) return;
	if (const std::string v = jni::toStdString(env, value); !jni::check(env)) g_setenv(n.c_str(), v.c_str(), 1);
}

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_player_NativeWindowHandle_getHandle(JNIEnv *env, jobject,
																																													 jobject canvas) {
	// Logged once: no handle means no video, and the canvas asks again on every peer creation.
	const auto none = [](const char *why) {
		static std::atomic<bool> logged;
		if (!logged.exchange(true)) fprintf(stderr, "Fermata: no native window handle for the video canvas: %s\n", why);
		return jlong{0};
	};
	JAWT awt{};
	awt.version = JAWT_VERSION_9;
	if (!JAWT_GetAWT(env, &awt) || !awt.GetDrawingSurface || !awt.FreeDrawingSurface) return none("JAWT unavailable");

	JAWT_DrawingSurface *surface = awt.GetDrawingSurface(env, canvas);
	if (!surface) return none("no drawing surface");

	jlong handle = 0;
	if (surface->Lock(surface) & JAWT_LOCK_ERROR) {
		awt.FreeDrawingSurface(surface);
		return none("drawing surface lock failed");
	}

#ifdef _WIN32
	if (JAWT_DrawingSurfaceInfo *info = surface->GetDrawingSurfaceInfo(surface)) {
		handle = reinterpret_cast<jlong>(static_cast<JAWT_Win32DrawingSurfaceInfo *>(info->platformInfo)->hwnd);
		surface->FreeDrawingSurfaceInfo(info);
	}
#else
	// Not GetDrawingSurfaceInfo(): XAWT ignores XGetWindowAttributes() failure there and
	// passes the uninitialized attrs.visual to XVisualIDFromVisual (SIGSEGV on a dead window).
	// Read the same peer field it uses as drawable, under the AWT lock taken by Lock().
	static jclass windowClass;
	static jfieldID peerId, windowId;
	if (!windowClass) {
		jclass c = env->FindClass("java/awt/Component");
		jclass w = c ? env->FindClass("sun/awt/X11/XBaseWindow") : nullptr;
		if (w) {
			windowId = env->GetFieldID(w, "window", "J");
			// NOLINTNEXTLINE(cppcoreguidelines-pro-type-static-cast-downcast)
			if (windowId && (windowClass = static_cast<jclass>(env->NewGlobalRef(w))))
				peerId = env->GetFieldID(c, "peer", "Ljava/awt/peer/ComponentPeer;");
		}
	}
	if (peerId) {
		// Another toolkit (e.g. WLToolkit) has no XBaseWindow peer.
		jobject peer = env->GetObjectField(canvas, peerId);
		if (peer && env->IsInstanceOf(peer, windowClass)) handle = env->GetLongField(peer, windowId);
		env->DeleteLocalRef(peer);
	} else {
		env->ExceptionClear();
	}
#endif
	surface->Unlock(surface);
	awt.FreeDrawingSurface(surface);
	return handle ? handle : none("no window peer");
}

#if !defined(__linux__) && !defined(_WIN32)
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_GstPlayer_00024Companion_nativeKeepScreenOn(JNIEnv *,
																																																				 jobject,
																																																				 jboolean) {
	// Desktop keep-awake is unsupported on this platform.
}
#endif
