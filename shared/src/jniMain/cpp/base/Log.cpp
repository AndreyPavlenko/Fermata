#include "Log.h"

#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <sys/stat.h>

#include <glib/gstdio.h>
#include <gst/gst.h>
#include <jni.h>

#ifdef _WIN32
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <pthread.h>
#include <unistd.h>
#endif

#ifdef __ANDROID__
#include <android/log.h>
#endif

#include "JniUtils.h"

namespace fermata::log {
namespace {

std::mutex mutex;
FILE *out;
std::string path;
long maxSize;
long size;
std::atomic<int> minLevel{Debug};

// Keeps the log out of child processes.
#ifdef _WIN32
constexpr const char *appendMode = "aN", *truncateMode = "wN";
#else
constexpr const char *appendMode = "ae", *truncateMode = "we";
#endif

void redirectStderr() {
#ifdef _WIN32
	// Not dup2: a GUI launcher starts without a stderr descriptor.
	if (out) g_freopen(path.c_str(), "a", stderr);
#elif !defined(__ANDROID__)
	if (out) {
		fflush(stderr);
		int fd = open(path.c_str(), O_WRONLY | O_APPEND);
		if (fd >= 0) {
			dup2(fd, STDERR_FILENO);
			close(fd);
		}
	}
#endif
}

void gstLog(GstDebugCategory *cat, GstDebugLevel level, const gchar *file, const gchar *, gint line, GObject *,
						GstDebugMessage *msg, gpointer) {
	Level l = level <= GST_LEVEL_ERROR ? Error : level <= GST_LEVEL_FIXME ? Warn : level == GST_LEVEL_INFO ? Info : Debug;
	if (!enabled(l)) return;
	std::string m = gst_debug_category_get_name(cat);
	m.append(": ").append(gst_debug_message_get(msg));
	write(l, file, line, m.c_str());
}

void init(const std::string &file, long max, int level) {
	{
		std::lock_guard lock(mutex);
		if (out) fclose(out);
		path = file;
		maxSize = max;
		minLevel = level;
		out = g_fopen(path.c_str(), appendMode);
		size = (out && !fseek(out, 0, SEEK_END)) ? ftell(out) : 0;
		redirectStderr();
	}
	static std::once_flag once;
	std::call_once(once, [] {
		gst_debug_remove_log_function(gst_debug_log_default);
		gst_debug_add_log_function(gstLog, nullptr, nullptr);
	});
}

} // namespace

bool enabled(Level level) { return level >= minLevel.load(std::memory_order_relaxed); }

void write(Level level, const char *file, int line, const char *msg, const char *thread) {
	char name[16];
	if (!thread) {
#ifdef _WIN32
		snprintf(name, sizeof name, "%lu", GetCurrentThreadId());
#else
		if (pthread_getname_np(pthread_self(), name, sizeof name)) snprintf(name, sizeof name, "%d", gettid());
#endif
		thread = name;
	}
	char loc[256];
	if (file) {
		const char *base = strrchr(file, '/');
		snprintf(loc, sizeof loc, "[%s][%s:%d] ", thread, base ? base + 1 : file, line);
	} else {
		snprintf(loc, sizeof loc, "[%s] ", thread);
	}

#ifdef __ANDROID__
	static constexpr int prio[] = {ANDROID_LOG_DEBUG, ANDROID_LOG_INFO, ANDROID_LOG_WARN, ANDROID_LOG_ERROR};
	__android_log_print(prio[level], "Fermata", "%s%s", loc, msg);
#endif

	timespec ts{};
	tm t{};
#ifdef _WIN32
	timespec_get(&ts, TIME_UTC);
	localtime_s(&t, &ts.tv_sec);
#else
	clock_gettime(CLOCK_REALTIME, &ts);
	localtime_r(&ts.tv_sec, &t);
#endif
	char time[40];
	snprintf(time, sizeof time, "[%02d-%02d-%02d %02d:%02d:%02d.%03ld][%c]", t.tm_mday, t.tm_mon + 1, t.tm_year % 100,
					 t.tm_hour, t.tm_min, t.tm_sec, ts.tv_nsec / 1000000, "DIWE"[level]);

	std::lock_guard lock(mutex);
	if (!out) return;
#ifndef __ANDROID__
	struct stat st {};
	if (fstat(fileno(out), &st) == 0) size = st.st_size;
#endif
	if (size >= maxSize) {
		fclose(out);
#ifdef _WIN32
		// An open file can't be renamed, and the redirected stderr holds it.
		g_freopen("NUL", "a", stderr);
#endif
		g_rename(path.c_str(), (path + ".1").c_str());
		out = g_fopen(path.c_str(), truncateMode);
		size = 0;
		if (!out) return;
		redirectStderr();
	}
	if (int n = fprintf(out, "%s%s%s\n", time, loc, msg); n > 0) size += n;
	fflush(out);
}

void print(Level level, const char *file, int line, const char *fmt, ...) {
	char buf[1024];
	va_list args;
	va_start(args, fmt);
	int n = vsnprintf(buf, sizeof buf, fmt, args);
	va_end(args);
	if (n < static_cast<int>(sizeof buf)) return write(level, file, line, buf);
	std::string s(n, '\0');
	va_start(args, fmt);
	vsnprintf(s.data(), n + 1, fmt, args);
	va_end(args);
	write(level, file, line, s.c_str());
}

} // namespace fermata::log

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_util_NativeLog_nativeInit(JNIEnv *env, jobject, jstring path,
																																										 jlong maxSize, jint level) {
	fermata::log::init(jni::toStdString(env, path), maxSize, level);
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_util_NativeLog_nativeWrite(JNIEnv *env, jobject, jint level,
																																											jstring file, jint line,
																																											jstring thread, jstring msg) {
	auto f = jni::toStdString(env, file);
	fermata::log::write(static_cast<fermata::log::Level>(level), file ? f.c_str() : nullptr, line,
											jni::toStdString(env, msg).c_str(), jni::toStdString(env, thread).c_str());
}
