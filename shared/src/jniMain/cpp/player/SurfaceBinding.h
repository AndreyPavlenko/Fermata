#pragma once

// Video sink window binding, independent of the player's load lock.
// Lock order: display (Ops::lockDisplay) -> m. Ops calls are made with both held unless noted.
// The core below is pure: GStreamer and the platform window refs are behind Ops (SurfaceBinding.cpp).

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <shared_mutex>
#include <utility>
#include <vector>

#include "VideoScale.h"

typedef struct _GstElement GstElement;
typedef struct _GstVideoOverlay GstVideoOverlay;

namespace fermata {

class SurfaceBinding : public std::enable_shared_from_this<SurfaceBinding> {
public:
	struct Ops {
		virtual ~Ops() = default;
		virtual void lockDisplay() {}
		virtual void unlockDisplay() {}
		// Window refs (ANativeWindow on Android, no-op elsewhere). unref is called without locks.
		virtual void ref(uintptr_t) {}
		virtual void unref(uintptr_t) {}
		// Pushes handle to the sink's overlay.
		virtual void setSink(uintptr_t) {}
		// Pushes handle to the live GL window, then posts ack (if any) behind it on the GL thread.
		// False: no GL window, nothing posted. A posted ack runs at most once: a discarded message never runs.
		virtual bool setGl(uintptr_t, std::function<void()>) { return false; }
		// prepare-window-handle from overlay: display lock held by the sink, m held.
		virtual void prepared(GstVideoOverlay *, uintptr_t) {}
		// Redraws the last frame into window. No locks held.
		virtual void expose(uintptr_t) {}
		// Scales the video of the vidW x vidH display size (0: unknown) to window (0: none) and redraws.
		// No locks held; never waits for the GL thread.
		virtual void scale(VideoScale, int32_t, int32_t, uintptr_t) {}
	};

	explicit SurfaceBinding(std::unique_ptr<Ops> o) : ops(std::move(o)) {}

	// The sink must be in NULL: nothing renders into the released windows any more.
	~SurfaceBinding() {
		for (const uintptr_t h : retired) ops->unref(h);
		if (current) ops->unref(current);
	}

	SurfaceBinding(const SurfaceBinding &) = delete;
	SurfaceBinding &operator=(const SurfaceBinding &) = delete;

	// Takes its own ref of handle; the previous window is released once the GL window has dropped it.
	void attach(uintptr_t handle) {
		uintptr_t release;
		{
			const Locked lock(*this);
			release = swap(handle).release;
		}
		if (release) ops->unref(release);
	}

	// Replaces expectedHandle by fallbackHandle (0 on Android, the parking window on X11). A stale expectedHandle
	// is a no-op. Waits up to timeoutMs for the GL thread to drop the window; false on timeout, the window is then
	// released by the late ack or sinkToNull, never before.
	bool detach(uintptr_t expectedHandle, uintptr_t fallbackHandle, int64_t timeoutMs) {
		Swap s;
		{
			const Locked lock(*this);
			if (current != expectedHandle) return true;
			s = swap(fallbackHandle);
		}
		if (s.release) ops->unref(s.release);
		if (!s.ack) return true;
		std::unique_lock lock(s.ack->mutex);
		return s.ack->cv.wait_for(lock, std::chrono::milliseconds(std::max<int64_t>(timeoutMs, 0)),
															[&] { return s.ack->done; });
	}

	// No-op while the sink goes to NULL: glimagesink would draw with the state being freed.
	void expose() {
		const std::shared_lock lock(drawing, std::try_to_lock);
		if (!lock || suspended) return;
		if (const uintptr_t h = currentHandle()) ops->expose(h);
	}

	void setVideoScale(VideoScale scale, int32_t vidW, int32_t vidH) { ops->scale(scale, vidW, vidH, currentHandle()); }

	// Called by the sink's sync prepare-window-handle handler, which already holds the display lock.
	void onPrepareWindowHandle(GstVideoOverlay *overlay) {
		std::lock_guard lock(m);
		ops->prepared(overlay, current);
	}

	// No expose until the next sinkToNull: playsink itself drops the sink of a deselected video stream.
	void suspend() {
		const std::lock_guard lock(drawing);
		suspended = true;
	}

	// Brings the sink to NULL by stop, once no expose is running: the GL thread is then gone, so pending acks never run.
	template <typename F> void sinkToNull(F &&stop) {
		{
			const std::lock_guard lock(drawing);
			stop();
			suspended = false;
		}
		std::vector<uintptr_t> drained;
		{
			std::lock_guard lock(m);
			drained.swap(retired);
		}
		for (const uintptr_t h : drained) ops->unref(h);
	}

	uintptr_t currentHandle() {
		std::lock_guard lock(m);
		return current;
	}

	bool hasWindow() { return currentHandle() != 0; }

private:
	struct Ack {
		std::mutex mutex;
		std::condition_variable cv;
		bool done = false;
	};
	struct Swap {
		uintptr_t release = 0; // to unref after unlocking
		std::shared_ptr<Ack> ack;
	};
	struct Locked {
		SurfaceBinding &b;
		explicit Locked(SurfaceBinding &s) : b(s) {
			b.ops->lockDisplay();
			b.m.lock();
		}
		~Locked() {
			b.m.unlock();
			b.ops->unlockDisplay();
		}
	};

	// Both locks held. Retired before posting: only the one erasing it from retired releases it.
	Swap swap(uintptr_t next) {
		if (next == current) {
			ops->setSink(next);
			ops->setGl(next, nullptr);
			return {};
		}
		if (next) ops->ref(next);
		const uintptr_t old = std::exchange(current, next);
		ops->setSink(next);
		if (!old) {
			ops->setGl(next, nullptr);
			return {};
		}
		auto ack = std::make_shared<Ack>();
		retired.push_back(old);
		if (ops->setGl(next, [self = weak_from_this(), ack, old] {
					if (auto s = self.lock()) s->unretire(old);
					{
						std::lock_guard lock(ack->mutex);
						ack->done = true;
					}
					ack->cv.notify_all();
				}))
			return {0, std::move(ack)};
		retired.pop_back();
		return {old, nullptr};
	}

	void unretire(uintptr_t handle) {
		{
			std::lock_guard lock(m);
			const auto it = std::find(retired.begin(), retired.end(), handle);
			if (it == retired.end()) return; // drained by sinkToNull
			retired.erase(it);
		}
		ops->unref(handle);
	}

	const std::unique_ptr<Ops> ops;
	std::shared_mutex drawing; // shared by expose, taken before the display lock and m
	bool suspended = false;		 // guarded by drawing
	std::mutex m;
	uintptr_t current = 0;					// our ref; guarded by m
	std::vector<uintptr_t> retired; // our refs awaiting a GL ack; guarded by m
};

// glsink: the video sink (glimagesink bin or d3d11videosink), ref'd for the binding's lifetime.
std::shared_ptr<SurfaceBinding> makeSurfaceBinding(GstElement *glsink);

} // namespace fermata
