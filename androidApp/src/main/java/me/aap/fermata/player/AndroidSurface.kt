package me.aap.fermata.player

import android.view.Surface

// Bridges an Android Surface to the ANativeWindow* that
// gst_video_overlay_set_window_handle expects (same mechanism glimagesink
// uses internally). Implemented in AndroidInit.cpp, part of libFermata.so
// (loaded by Player's companion object before any player is created).
// `internal external` mangles the JNI symbol name with the build variant, so
// the real bindings are private and these just delegate.
internal fun nativeSurfaceToWindow(surface: Surface?): Long = surfaceToWindow(surface)

internal fun nativeReleaseWindow(handle: Long) = releaseWindow(handle)

private external fun surfaceToWindow(surface: Surface?): Long

private external fun releaseWindow(handle: Long)
