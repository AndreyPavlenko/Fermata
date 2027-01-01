#pragma once

// Process-wide logger shared by native and Kotlin code (see NativeLog.kt).
// Writes to a single rolling file; duplicates to logcat on Android and to
// stderr elsewhere. GStreamer debug output is forwarded here as well.
namespace fermata::log {

enum Level : int { Debug, Info, Warn, Error };

bool enabled(Level level);

// file may be null, thread null means the current native thread name.
void write(Level level, const char *file, int line, const char *msg, const char *thread = nullptr);

[[gnu::format(printf, 4, 5)]] void print(Level level, const char *file, int line, const char *fmt, ...);

} // namespace fermata::log

#define FERMATA_LOG(level, ...)                                                                                        \
	do {                                                                                                                 \
		if (fermata::log::enabled(level)) fermata::log::print(level, __FILE__, __LINE__, __VA_ARGS__);                     \
	} while (0)
#define LOG_D(...) FERMATA_LOG(fermata::log::Debug, __VA_ARGS__)
#define LOG_I(...) FERMATA_LOG(fermata::log::Info, __VA_ARGS__)
#define LOG_W(...) FERMATA_LOG(fermata::log::Warn, __VA_ARGS__)
#define LOG_E(...) FERMATA_LOG(fermata::log::Error, __VA_ARGS__)
