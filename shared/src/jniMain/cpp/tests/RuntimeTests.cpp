#include "TestHarness.h"
#include "base/PlayerRegistry.h"

#include <array>
#include <atomic>
#include <condition_variable>
#include <thread>

using namespace std::chrono_literals;
using fermata::runtime::PlayerHandle;
using fermata::runtime::PlayerRegistry;

namespace {

struct FakePlayer {
	std::mutex mutex;
	std::condition_variable cv;
	bool released = false;
	int requests = 0;
	uint64_t id = 0;
	std::jthread worker; // joined before the registry it unregisters from is destroyed

	void finish() {
		{
			std::lock_guard lock(mutex);
			released = true;
		}
		cv.notify_all();
	}

	template <typename Fn> PlayerHandle handle(Fn onRequest) {
		return {[this, onRequest] {
							{
								std::lock_guard lock(mutex);
								++requests;
							}
							onRequest();
						},
						[this](std::chrono::milliseconds timeout) {
							std::unique_lock lock(mutex);
							return cv.wait_for(lock, timeout, [this] { return released; });
						}};
	}
};

template <typename Fn> std::chrono::milliseconds timed(Fn fn) {
	const auto start = std::chrono::steady_clock::now();
	fn();
	return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start);
}

} // namespace

TEST(emptyRegistryShutsDown) {
	PlayerRegistry r;
	CHECK(r.shutdownAll(0ms));
}

TEST(unregisteredPlayerIsNotReleased) {
	PlayerRegistry r;
	FakePlayer a, b;
	a.id = r.add(a.handle([&] { a.finish(); }));
	b.id = r.add(b.handle([&] { b.finish(); }));
	CHECK(a.id != b.id);
	r.remove(a.id);
	CHECK(r.shutdownAll(1s));
	CHECK(a.requests == 0);
	CHECK(b.requests == 1);
}

TEST(doubleUnregisterIsIdempotent) {
	PlayerRegistry r;
	FakePlayer p;
	p.id = r.add(p.handle([&] { p.finish(); }));
	r.remove(p.id);
	r.remove(p.id);
	r.remove(p.id + 100);
	CHECK(r.shutdownAll(0ms));
	CHECK(p.requests == 0);
}

TEST(concurrentReleaseCompletesInTime) {
	PlayerRegistry r;
	std::array<FakePlayer, 4> players;
	for (auto &p : players) {
		p.id = r.add(p.handle([&r, &p] {
			p.worker = std::jthread([&r, &p] {
				std::this_thread::sleep_for(20ms);
				p.finish();
				r.remove(p.id);
			});
		}));
	}
	CHECK(r.shutdownAll(5s));
	for (auto &p : players) p.worker.join();
	// Every player unregistered itself: nothing left to release.
	CHECK(r.shutdownAll(0ms));
	for (const auto &p : players) CHECK(p.requests == 1);
}

TEST(partialTimeoutReturnsFalse) {
	PlayerRegistry r;
	FakePlayer done, stuck;
	done.id = r.add(done.handle([&] { done.finish(); }));
	stuck.id = r.add(stuck.handle([] {}));
	bool all = true;
	const auto elapsed = timed([&] { all = r.shutdownAll(50ms); });
	CHECK(!all);
	CHECK(elapsed < 1s);
	CHECK(done.requests == 1);
	CHECK(stuck.requests == 1);
}

TEST(timeoutIsSharedAcrossPlayers) {
	PlayerRegistry r;
	std::array<FakePlayer, 3> players;
	for (auto &p : players) p.id = r.add(p.handle([] {}));
	bool all = true;
	const auto elapsed = timed([&] { all = r.shutdownAll(200ms); });
	CHECK(!all);
	CHECK(elapsed >= 200ms);
	CHECK(elapsed < 400ms); // a per-player budget would take 600 ms
}

TEST(synchronousUnregisterDoesNotDeadlock) {
	PlayerRegistry r;
	FakePlayer p;
	p.id = r.add(p.handle([&] {
		r.remove(p.id);
		p.finish();
	}));
	CHECK(r.shutdownAll(1s));
	CHECK(r.shutdownAll(0ms));
	CHECK(p.requests == 1);
}

namespace {
struct StallProbe {
	std::atomic<int64_t> busySince{0};
	std::vector<bool> reports;

	PlayerHandle handle() {
		return {[] {}, [](std::chrono::milliseconds) { return true; }, [this] { return busySince.load(); },
						[this](bool s) { reports.push_back(s); }};
	}
};
} // namespace

TEST(stallReportedOnceAndRecovered) {
	PlayerRegistry r;
	StallProbe p;
	r.add(p.handle());
	r.checkStalls(10'000, 5'000);
	CHECK(p.reports.empty()); // idle
	p.busySince = 1'000;
	r.checkStalls(6'000, 5'000);
	CHECK(p.reports.empty()); // busy for exactly the threshold
	r.checkStalls(6'001, 5'000);
	r.checkStalls(9'000, 5'000);
	REQUIRE(p.reports.size() == 1);
	CHECK(p.reports[0]);
	p.busySince = 0;
	r.checkStalls(10'000, 5'000);
	r.checkStalls(11'000, 5'000);
	REQUIRE(p.reports.size() == 2);
	CHECK(!p.reports[1]);
}

TEST(stallRecoversOnNewDispatch) {
	PlayerRegistry r;
	StallProbe p;
	r.add(p.handle());
	p.busySince = 1;
	r.checkStalls(10'000, 5'000);
	p.busySince = 9'000; // a later dispatch, still short
	r.checkStalls(10'000, 5'000);
	CHECK((p.reports == std::vector<bool>{true, false}));
}

TEST(stallIgnoresUnmonitoredAndRemoved) {
	PlayerRegistry r;
	StallProbe p;
	FakePlayer f;
	r.add(f.handle([] {}));
	const uint64_t id = r.add(p.handle());
	p.busySince = 1;
	r.remove(id);
	r.checkStalls(1'000'000, 5'000);
	CHECK(p.reports.empty());
}

TEST(stallCallbackMayUnregister) {
	PlayerRegistry r;
	StallProbe p;
	uint64_t id = 0;
	PlayerHandle h = p.handle();
	h.stalled = [&](bool s) {
		p.reports.push_back(s);
		r.remove(id);
	};
	id = r.add(std::move(h));
	p.busySince = 1;
	r.checkStalls(1'000'000, 5'000);
	r.checkStalls(2'000'000, 5'000);
	CHECK((p.reports == std::vector<bool>{true}));
}

int main() { return test::run(); }
