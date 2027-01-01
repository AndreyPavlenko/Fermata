#include "TestHarness.h"
#include "player/SurfaceBinding.h"

#include <atomic>
#include <map>
#include <thread>

using namespace std::chrono_literals;
using fermata::SurfaceBinding;

namespace {

// Records refs and GL posts; the test runs the GL acks by hand.
struct FakeGl {
	std::mutex mutex;
	std::map<uintptr_t, int> refs;
	std::vector<std::function<void()>> acks;
	std::vector<uintptr_t> sinkHandles;
	bool glWindow = true;
	bool displayLocked = false;
	bool lockOrderBroken = false;
	std::function<void()> onExpose;
	std::atomic<int> exposes{0};

	int refsOf(uintptr_t h) {
		std::lock_guard lock(mutex);
		return refs[h];
	}
	size_t pending() {
		std::lock_guard lock(mutex);
		return acks.size();
	}
	void runAck(size_t i) {
		std::function<void()> ack;
		{
			std::lock_guard lock(mutex);
			ack = std::move(acks.at(i));
		}
		ack();
	}
};

struct FakeOps final : SurfaceBinding::Ops {
	FakeGl &gl;
	explicit FakeOps(FakeGl &g) : gl(g) {}
	void lockDisplay() override { gl.displayLocked = true; }
	void unlockDisplay() override { gl.displayLocked = false; }
	void ref(uintptr_t h) override {
		std::lock_guard lock(gl.mutex);
		++gl.refs[h];
	}
	void unref(uintptr_t h) override {
		std::lock_guard lock(gl.mutex);
		--gl.refs[h];
	}
	void setSink(uintptr_t h) override {
		gl.lockOrderBroken |= !gl.displayLocked;
		gl.sinkHandles.push_back(h);
	}
	bool setGl(uintptr_t, std::function<void()> ack) override {
		gl.lockOrderBroken |= !gl.displayLocked;
		if (!gl.glWindow) return false;
		std::lock_guard lock(gl.mutex);
		if (ack) gl.acks.push_back(std::move(ack));
		return true;
	}
	void expose(uintptr_t) override {
		++gl.exposes;
		if (gl.onExpose) gl.onExpose();
	}
};

std::shared_ptr<SurfaceBinding> make(FakeGl &gl) {
	return std::make_shared<SurfaceBinding>(std::make_unique<FakeOps>(gl));
}

constexpr uintptr_t A = 0x100, B = 0x200, PARKING = 0x300;

} // namespace

TEST(stalledGlDetachTimesOut) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	const auto start = std::chrono::steady_clock::now();
	CHECK(!b->detach(A, 0, 50));
	const auto elapsed = std::chrono::steady_clock::now() - start;
	CHECK(elapsed >= 50ms);
	CHECK(elapsed < 1s);
	CHECK(gl.refsOf(A) == 1); // still bound to the stalled GL window
	CHECK(!b->hasWindow());
	CHECK(gl.sinkHandles.back() == 0);
	CHECK(!gl.lockOrderBroken);
}

TEST(noReleaseBeforeAck) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	bool result = false;
	std::thread waiter([&] { result = b->detach(A, 0, 5000); });
	while (gl.pending() == 0) std::this_thread::yield();
	std::this_thread::sleep_for(20ms);
	CHECK(gl.refsOf(A) == 1);
	gl.runAck(0);
	waiter.join();
	CHECK(result);
	CHECK(gl.refsOf(A) == 0);
	b->sinkToNull([] {});
	CHECK(gl.refsOf(A) == 0);
}

TEST(lateAckReleasesOnce) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	CHECK(!b->detach(A, 0, 10));
	gl.runAck(0);
	CHECK(gl.refsOf(A) == 0);
	b->sinkToNull([] {});
	CHECK(gl.refsOf(A) == 0);
}

TEST(sinkNullDrainsBeforeLateAck) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	CHECK(!b->detach(A, 0, 10));
	b->sinkToNull([] {});
	CHECK(gl.refsOf(A) == 0);
	gl.runAck(0);
	CHECK(gl.refsOf(A) == 0);
}

TEST(ackAfterBindingDestroyed) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	CHECK(!b->detach(A, 0, 10));
	b.reset(); // destructor drains retired
	CHECK(gl.refsOf(A) == 0);
	gl.runAck(0);
	CHECK(gl.refsOf(A) == 0);
}

TEST(staleDetachTokenIsNoop) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	const size_t sinkCalls = gl.sinkHandles.size();
	CHECK(b->detach(B, 0, 10));
	CHECK(b->hasWindow());
	CHECK(gl.sinkHandles.size() == sinkCalls);
	CHECK(gl.pending() == 0);
	CHECK(gl.refsOf(A) == 1);
}

TEST(noGlWindowReleasesAtOnce) {
	FakeGl gl;
	gl.glWindow = false;
	auto b = make(gl);
	b->attach(A);
	CHECK(b->detach(A, 0, 5000));
	CHECK(gl.refsOf(A) == 0);
}

TEST(fallbackHandleIsRefCounted) {
	FakeGl gl;
	gl.glWindow = false;
	{
		auto b = make(gl);
		b->attach(A);
		CHECK(b->detach(A, PARKING, 10));
		CHECK(b->hasWindow());
		CHECK(gl.sinkHandles.back() == PARKING);
		CHECK(gl.refsOf(PARKING) == 1);
	}
	CHECK(gl.refsOf(A) == 0);
	CHECK(gl.refsOf(PARKING) == 0);
}

TEST(reattachSameHandleKeepsOneRef) {
	FakeGl gl;
	{
		auto b = make(gl);
		b->attach(A);
		b->attach(A);
		CHECK(gl.refsOf(A) == 1);
		CHECK(gl.pending() == 0);
	}
	CHECK(gl.refsOf(A) == 0);
}

TEST(replaceRetiresOldUntilAck) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	b->attach(B);
	CHECK(gl.refsOf(A) == 1);
	CHECK(gl.refsOf(B) == 1);
	REQUIRE(gl.pending() == 1);
	gl.runAck(0);
	CHECK(gl.refsOf(A) == 0);
	CHECK(gl.refsOf(B) == 1);
}

TEST(sameWindowRetiredTwiceReleasesBoth) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	CHECK(!b->detach(A, 0, 10));
	b->attach(A);
	CHECK(!b->detach(A, 0, 10));
	CHECK(gl.refsOf(A) == 2);
	gl.runAck(1);
	CHECK(gl.refsOf(A) == 1);
	b->sinkToNull([] {});
	CHECK(gl.refsOf(A) == 0);
	gl.runAck(0);
	CHECK(gl.refsOf(A) == 0);
}

TEST(exposeIsSkippedWhileSinkStops) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	b->sinkToNull([&] { std::thread([&] { b->expose(); }).join(); });
	CHECK(gl.exposes == 0);
	b->expose();
	CHECK(gl.exposes == 1);
}

TEST(suspendedUntilSinkStops) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	b->suspend();
	b->expose();
	CHECK(gl.exposes == 0);
	b->sinkToNull([] {});
	b->expose();
	CHECK(gl.exposes == 1);
}

TEST(sinkStopWaitsForExpose) {
	FakeGl gl;
	auto b = make(gl);
	b->attach(A);
	std::atomic<bool> exposed{false};
	gl.onExpose = [&] {
		std::this_thread::sleep_for(50ms);
		exposed = true;
	};
	std::thread exposer([&] { b->expose(); });
	while (!gl.exposes) std::this_thread::yield();
	bool waited = false;
	b->sinkToNull([&] { waited = exposed; });
	exposer.join();
	CHECK(waited);
}
