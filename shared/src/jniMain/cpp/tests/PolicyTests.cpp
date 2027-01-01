#include "TestHarness.h"
#include "player/Policy.h"

using namespace fermata::policy;
using Action = BufferingPolicy::Action;

TEST(coalescerExecutesFirstSeekAtOnce) {
	SeekCoalescer c;
	CHECK(!c.inFlight());
	CHECK(!c.targetMs());
	const auto r = c.request(5000, true);
	REQUIRE(r);
	CHECK((*r == SeekRequest{5000, true}));
	CHECK(c.inFlight());
	CHECK(c.targetMs() == 5000u);
	CHECK(!c.onAsyncDone());
	CHECK(!c.inFlight());
	CHECK(!c.targetMs());
}

TEST(coalescerTenSeeksExecuteAtMostTwo) {
	SeekCoalescer c;
	int executed = 0;
	for (uint64_t i = 1; i <= 10; ++i)
		if (c.request(i * 1000, i % 2)) ++executed;
	CHECK(c.targetMs() == 10000u);
	while (const auto next = c.onAsyncDone()) {
		++executed;
		CHECK((*next == SeekRequest{10000, false}));
	}
	CHECK(executed == 2);
	CHECK(!c.inFlight());
	CHECK(!c.targetMs());
}

TEST(coalescerTargetSettlesAfterLastSeek) {
	SeekCoalescer c;
	CHECK(c.request(1000, false));
	CHECK(!c.request(2000, true));
	CHECK(c.targetMs() == 2000u);
	const auto next = c.onAsyncDone();
	REQUIRE(next);
	CHECK(next->posMs == 2000u);
	CHECK(c.inFlight());
	CHECK(c.targetMs() == 2000u); // the queued one is in flight now
	CHECK(!c.onAsyncDone());
	CHECK(!c.targetMs());
}

TEST(coalescerFailedSendSettles) {
	// A refused seek is completed at once by the caller: the target must not linger.
	SeekCoalescer c;
	auto r = c.request(1000, true);
	while (r) r = c.onAsyncDone();
	CHECK(!c.inFlight());
	CHECK(!c.targetMs());
}

TEST(coalescerStrayAsyncDoneIsHarmless) {
	SeekCoalescer c;
	CHECK(!c.onAsyncDone());
	CHECK(!c.inFlight());
	CHECK(c.request(3000, true)); // still executes immediately
}

TEST(coalescerResetDropsEverything) {
	SeekCoalescer c;
	CHECK(c.request(1000, true));
	CHECK(!c.request(2000, true));
	c.reset();
	CHECK(!c.inFlight());
	CHECK(!c.targetMs());
	CHECK(!c.onAsyncDone());
	CHECK(c.request(4000, true));
}

TEST(bufferingPausesAndResumesNonLive) {
	BufferingPolicy b;
	b.reset(false);
	b.setWantPlaying(true);
	CHECK(!b.isBufferingPaused());
	CHECK(b.onBuffering(10) == Action::PauseForBuffering);
	CHECK(b.isBufferingPaused());
	CHECK(b.percent() == 10);
	CHECK(b.onBuffering(50) == Action::None);
	CHECK(b.isBufferingPaused());
	CHECK(b.onBuffering(100) == Action::ResumeFromBuffering);
	CHECK(!b.isBufferingPaused());
	CHECK(b.onBuffering(100) == Action::None);
}

TEST(bufferingWithoutIntentNeverActs) {
	BufferingPolicy b;
	b.reset(false);
	b.setWantPlaying(false);
	CHECK(b.onBuffering(0) == Action::None);
	CHECK(!b.isBufferingPaused());
	CHECK(b.onBuffering(100) == Action::None);
}

TEST(bufferingUserPauseDropsBufferingPause) {
	BufferingPolicy b;
	b.reset(false);
	b.setWantPlaying(true);
	CHECK(b.onBuffering(20) == Action::PauseForBuffering);
	b.setWantPlaying(false);
	CHECK(!b.isBufferingPaused());
	CHECK(b.onBuffering(100) == Action::None);
}

TEST(bufferingPlayIntentOnPartialBufferHolds) {
	BufferingPolicy b;
	b.reset(false);
	CHECK(b.onBuffering(30) == Action::None);
	b.setWantPlaying(true);
	CHECK(b.isBufferingPaused());
	CHECK(b.onBuffering(100) == Action::ResumeFromBuffering);
}

TEST(bufferingLiveIsIgnored) {
	BufferingPolicy b;
	b.reset(true);
	b.setWantPlaying(true);
	CHECK(b.isLive());
	CHECK(b.onBuffering(0) == Action::None);
	CHECK(!b.isBufferingPaused());
	CHECK(b.percent() == 0);
}

TEST(bufferingGoingLiveDropsPause) {
	BufferingPolicy b;
	b.reset(false);
	b.setWantPlaying(true);
	CHECK(b.onBuffering(5) == Action::PauseForBuffering);
	b.setLive(true);
	CHECK(!b.isBufferingPaused());
	CHECK(b.onBuffering(10) == Action::None);
}

TEST(bufferingPercentIsClamped) {
	BufferingPolicy b;
	b.reset(false);
	CHECK(b.onBuffering(-5) == Action::None);
	CHECK(b.percent() == 0);
	CHECK(b.onBuffering(250) == Action::None);
	CHECK(b.percent() == 100);
}

TEST(statusMapping) {
	// hasError, ended, opened, wantPlaying, pipelinePlaying, bufferingPaused, prerolling
	CHECK(computeStatus(true, true, true, true, true, true, true) == Status::Error);
	CHECK(computeStatus(true, false, false, false, false, false, false) == Status::Error);
	CHECK(computeStatus(false, false, false, true, true, false, false) == Status::Idle);
	CHECK(computeStatus(false, true, true, false, false, false, false) == Status::Ended);
	CHECK(computeStatus(false, true, true, true, true, true, true) == Status::Ended);
	CHECK(computeStatus(false, false, true, true, false, false, true) == Status::Buffering);
	CHECK(computeStatus(false, false, true, false, false, false, true) == Status::Buffering);
	CHECK(computeStatus(false, false, true, true, true, true, false) == Status::Buffering);
	CHECK(computeStatus(false, false, true, true, true, false, false) == Status::Playing);
	CHECK(computeStatus(false, false, true, true, false, false, false) == Status::Buffering);
	CHECK(computeStatus(false, false, true, false, true, false, false) == Status::Paused);
	CHECK(computeStatus(false, false, true, false, false, false, false) == Status::Paused);
}

TEST(playerErrorEmptiness) {
	PlayerError e;
	CHECK(e.empty());
	e = {ErrorDomain::Network, 3, true, "timeout"};
	CHECK(!e.empty());
	CHECK((e == PlayerError{ErrorDomain::Network, 3, true, "timeout"}));
}

TEST(castPacingHysteresis) {
	CastPacingPolicy p;
	// W = 15 * 2 s = 30 s: pause at 26 s, resume at 15 s.
	CHECK(!p.update(10'000, 2000, 15, false, false));
	CHECK(!p.update(25'999, 2000, 15, false, false));
	CHECK(p.update(26'000, 2000, 15, false, false));
	CHECK(p.update(20'000, 2000, 15, false, false)); // inside the band: stays paused
	CHECK(p.update(15'001, 2000, 15, false, false));
	CHECK(!p.update(15'000, 2000, 15, false, false));
	CHECK(!p.update(20'000, 2000, 15, false, false)); // inside the band: stays playing
}

TEST(castPacingReceiverPauseAloneDoesNotPauseSeekable) {
	CastPacingPolicy p;
	CHECK(!p.update(1000, 2000, 15, false, true));
}

TEST(castPacingLiveFollowsReceiver) {
	CastPacingPolicy p;
	CHECK(!p.update(100'000, 2000, 15, true, false));
	CHECK(p.update(0, 2000, 15, true, true));
	CHECK(!p.update(0, 2000, 15, true, false));
}

TEST(castPacingShortWindowKeepsHysteresis) {
	CastPacingPolicy p;
	// W = 3 * 2 s: resume at 3 s, pause raised to 5 s instead of 2 s.
	CHECK(!p.update(4999, 2000, 3, false, false));
	CHECK(p.update(5000, 2000, 3, false, false));
	CHECK(p.update(3001, 2000, 3, false, false));
	CHECK(!p.update(3000, 2000, 3, false, false));
}

TEST(castPacingInvalidWindowNeverPauses) {
	CastPacingPolicy p;
	CHECK(!p.update(1'000'000, 0, 15, false, false));
	CHECK(!p.update(1'000'000, 2000, 0, false, false));
}

TEST(castPacingReset) {
	CastPacingPolicy p;
	CHECK(p.update(30'000, 2000, 15, false, false));
	p.reset();
	CHECK(!p.update(20'000, 2000, 15, false, false));
}
