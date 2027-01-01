#pragma once
#include <chrono>
#include <cstdint>
#include <functional>
#include <gst/gl/gl.h>
#include <gst/gst.h>

#include "PlayerRegistry.h"

GST_DEBUG_CATEGORY_EXTERN(fermata_player_debug);

namespace fermata::runtime {

// Single thread-safe call_once init for all GStreamer consumers:
// platform init -> gst_init -> registerElements -> GST_DEBUG_CATEGORY_INIT -> immutable decoder rank policy.
void init();

bool isVideoDecoder(GstElementFactory *factory);

// Process-wide never-freed GstGLDisplay on GL platforms (Android, Linux); nullptr on Windows.
GstGLDisplay *sharedGlDisplay();

// Attaches the process-wide GstGLDisplay context to pipeline (no-op on Windows).
void shareGlDisplay(GstElement *pipeline);

// On Android, resets the current thread to SCHED_OTHER if it inherited an RT policy (e.g. from the UI thread),
// preventing GLib's g_thread_new from failing pthread_create with EPERM and aborting with SIGTRAP.
void resetThreadScheduling();

// Player registry for bounded shutdown join across all live players (main + PiP). PlayerHandle: PlayerRegistry.h.
// The first registration starts the stall monitor thread: every ~1 s it reports a player whose actor stays busy on
// one dispatch for over 5 s through PlayerHandle::stalled, and again once it recovers. It never unblocks anything.
uint64_t registerPlayer(PlayerHandle handle);
void unregisterPlayer(uint64_t id);

// Requests release on all registered players and joins them within timeoutMs total budget.
// Returns true iff every registered player finished within the timeout.
bool shutdownAllPlayers(int64_t timeoutMs);

} // namespace fermata::runtime
