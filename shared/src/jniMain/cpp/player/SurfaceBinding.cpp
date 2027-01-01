#include "SurfaceBinding.h"
#include "base/Runtime.h"

#include <atomic>
#include <gst/video/videooverlay.h>
#ifdef __ANDROID__
#include <android/native_window.h>
#endif
#ifdef _WIN32
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <gst/gl/gstglfuncs.h>
#endif

namespace fermata {
namespace {

void setHandle(gpointer overlay, uintptr_t handle) {
	if (!GST_IS_VIDEO_OVERLAY(overlay)) return;
	gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(overlay), handle);
	gst_video_overlay_handle_events(GST_VIDEO_OVERLAY(overlay), FALSE);
}

struct GstOps final : SurfaceBinding::Ops {
	GstElement *const glsink;
	GstGLDisplay *const display = runtime::sharedGlDisplay(); // never freed; null on Windows
	// Source of the last prepare-window-handle: playsink re-applies its cached handle, so push there too.
	GstElement *overlay = nullptr; // guarded by the binding's m
	// Read by client-reshape on the GL thread.
	std::atomic<VideoScale> mode{VideoScale::BestFit};
	std::atomic<int32_t> vidW{0}, vidH{0};
#ifdef _WIN32
	bool scalable = false; // d3d11videosink, not a fake sink
#else
	gulong reshapeId = 0; // 0 for a fake sink
#endif

	explicit GstOps(GstElement *sink) : glsink(GST_ELEMENT(gst_object_ref(sink))) {
#ifdef _WIN32
		scalable = g_object_class_find_property(G_OBJECT_GET_CLASS(sink), "force-aspect-ratio") != nullptr;
#else
		if (g_signal_lookup("client-reshape", G_OBJECT_TYPE(sink)))
			reshapeId = g_signal_connect(sink, "client-reshape", G_CALLBACK(&GstOps::onReshape), this);
#endif
	}
	~GstOps() override {
#ifndef _WIN32
		if (reshapeId) g_signal_handler_disconnect(glsink, reshapeId);
#endif
		if (overlay) gst_object_unref(overlay);
		gst_object_unref(glsink);
	}

	void lockDisplay() override {
		if (display) GST_OBJECT_LOCK(display);
	}
	void unlockDisplay() override {
		if (display) GST_OBJECT_UNLOCK(display);
	}
#ifdef __ANDROID__
	void ref(uintptr_t h) override { ANativeWindow_acquire(reinterpret_cast<ANativeWindow *>(h)); }
	void unref(uintptr_t h) override { ANativeWindow_release(reinterpret_cast<ANativeWindow *>(h)); }
#endif
	// glimagesink keeps new_window_id across READY->NULL, so the reset must reach it explicitly.
	void setSink(uintptr_t h) override {
		setHandle(glsink, h);
		if (overlay && overlay != glsink) setHandle(overlay, h);
	}
#ifndef _WIN32
	// The live GL window, ref'd; null without one. "glimagesink" is a bin; the inner glimagesinkelement owns the context.
	[[nodiscard]] GstGLWindow *glWindow() const {
		if (!reshapeId) return nullptr;
		GstElement *sink = nullptr;
		GstGLContext *ctx = nullptr;
		g_object_get(glsink, "sink", &sink, nullptr);
		if (sink) {
			g_object_get(sink, "context", &ctx, nullptr);
			gst_object_unref(sink);
		}
		if (!ctx) return nullptr;
		GstGLWindow *win = gst_gl_context_get_window(ctx);
		gst_object_unref(ctx);
		return win;
	}

	// GL thread, on every window resize. FALSE: the sink's own keep-aspect-ratio reshape.
	static gboolean onReshape(GstElement *, GstGLContext *ctx, guint w, guint h, gpointer data) {
		const auto *o = static_cast<GstOps *>(data);
		const VideoScale s = o->mode.load();
		if (s == VideoScale::BestFit || !w || !h) return FALSE;
		const VideoRect r =
				videoScaleRect(static_cast<int32_t>(w), static_cast<int32_t>(h), o->vidW.load(), o->vidH.load(), s);
		// The sink saves it as its display rect; the framebuffer clips what lies outside.
		ctx->gl_vtable->Viewport(r.x, r.y, r.w, r.h);
		return TRUE;
	}
#else
	void applyScale(uintptr_t h) {
		const VideoScale s = mode.load();
		auto *o = GST_VIDEO_OVERLAY(glsink);
		if (s == VideoScale::BestFit || s == VideoScale::Stretch) {
			g_object_set(glsink, "force-aspect-ratio", static_cast<gboolean>(s == VideoScale::BestFit), nullptr);
			gst_video_overlay_set_render_rectangle(o, -1, -1, -1, -1);
			return;
		}
		RECT rc;
		if (!h || !GetClientRect(reinterpret_cast<HWND>(h), &rc)) return;
		const VideoRect r = videoScaleRect(rc.right - rc.left, rc.bottom - rc.top, vidW.load(), vidH.load(), s);
		g_object_set(glsink, "force-aspect-ratio", FALSE, nullptr);
		// Moves the sink's child window inside h, which clips it.
		gst_video_overlay_set_render_rectangle(o, r.x, r.y, r.w, r.h);
	}
#endif

	bool setGl(uintptr_t h, std::function<void()> ack) override {
#ifdef _WIN32
		return false;
#else
		// glimagesink only hands new_window_id to the GL thread lazily; push it now.
		GstGLWindow *win = glWindow();
		if (!win) return false;
		// FIFO on the GL thread: the ack runs after the old window's EGL surface is gone.
		gst_gl_window_set_window_handle(win, h);
		if (ack)
			gst_gl_window_send_message_async(
					win, [](gpointer f) { (*static_cast<std::function<void()> *>(f))(); },
					new std::function<void()>(std::move(ack)),
					[](gpointer f) { delete static_cast<std::function<void()> *>(f); });
		gst_object_unref(win);
		return true;
#endif
	}
	void prepared(GstVideoOverlay *o, uintptr_t h) override {
		if (overlay != GST_ELEMENT(o)) {
			if (overlay) gst_object_unref(overlay);
			overlay = GST_ELEMENT(gst_object_ref(o));
		}
		setHandle(o, h);
	}
	// Blocking GL round trip: never under the locks.
	void expose([[maybe_unused]] uintptr_t h) override {
#ifdef _WIN32
		// The render rectangle follows the window size.
		if (scalable && mode.load() != VideoScale::BestFit) applyScale(h);
#endif
		if (GST_IS_VIDEO_OVERLAY(glsink)) gst_video_overlay_expose(GST_VIDEO_OVERLAY(glsink));
	}
	void scale(VideoScale s, int32_t w, int32_t h, [[maybe_unused]] uintptr_t handle) override {
		vidW.store(w);
		vidH.store(h);
		if (mode.exchange(s) == VideoScale::BestFit && s == VideoScale::BestFit) return; // the sink's default
#ifdef _WIN32
		if (!scalable) return;
		applyScale(handle);
		if (handle) gst_video_overlay_expose(GST_VIDEO_OVERLAY(glsink));
#else
		// set_caps does not reshape: resize on the GL thread, where the context is current, then redraw.
		GstGLWindow *win = reshapeId ? glWindow() : nullptr;
		if (!win) return;
		// Unref'd: the message runs only on the window's own loop, which the window outlives; a discarded one never runs.
		gst_gl_window_send_message_async(
				win,
				[](gpointer data) {
					auto *gw = static_cast<GstGLWindow *>(data);
					guint sw = 0, sh = 0;
					gst_gl_window_get_surface_dimensions(gw, &sw, &sh);
					if (!sw || !sh) return;
					gst_gl_window_resize(gw, sw, sh);
					gst_gl_window_draw(gw);
				},
				win, nullptr);
		gst_object_unref(win);
#endif
	}
};

} // namespace

std::shared_ptr<SurfaceBinding> makeSurfaceBinding(GstElement *glsink) {
	return std::make_shared<SurfaceBinding>(std::make_unique<GstOps>(glsink));
}

} // namespace fermata
