#pragma once

// Pure player decisions, free of GStreamer and JNI: unit-tested on the host (tests/PolicyTests.cpp).

#include <algorithm>
#include <cstdint>
#include <optional>
#include <string>
#include <utility>

namespace fermata::policy {

enum class Status : int32_t { Idle = 0, Buffering = 1, Playing = 2, Paused = 3, Ended = 4, Error = 5 };

enum class ErrorDomain : int32_t { None = 0, Network = 1, Codec = 2, Source = 3, Pipeline = 4, Released = 5 };

struct PlayerError {
	ErrorDomain domain = ErrorDomain::None;
	int32_t code = 0;
	bool recoverable = false;
	std::string message;
	[[nodiscard]] bool empty() const { return domain == ErrorDomain::None; }
	bool operator==(const PlayerError &) const = default;
};

struct SeekRequest {
	uint64_t posMs = 0;
	bool accurate = true;
	bool operator==(const SeekRequest &) const = default;
};

// Latest wins, at most one flushing seek in flight: the next one starts on the ASYNC_DONE of the previous.
class SeekCoalescer {
public:
	// The seek to execute now, or nullopt if one is in flight (this one then replaces any queued one).
	std::optional<SeekRequest> request(uint64_t posMs, bool accurate) {
		target = posMs;
		if (busy) {
			next = SeekRequest{posMs, accurate};
			return std::nullopt;
		}
		busy = true;
		return SeekRequest{posMs, accurate};
	}

	// The seek in flight completed (or could not be sent): returns the queued one to execute, if any.
	std::optional<SeekRequest> onAsyncDone() {
		if (next) return std::exchange(next, std::nullopt);
		busy = false;
		target.reset();
		return std::nullopt;
	}

	void reset() {
		busy = false;
		next.reset();
		target.reset();
	}

	// Position of the latest request until every seek completed.
	[[nodiscard]] std::optional<uint64_t> targetMs() const { return target; }

	[[nodiscard]] bool inFlight() const { return busy; }

private:
	bool busy = false;
	std::optional<SeekRequest> next;
	std::optional<uint64_t> target;
};

// Non-live media playing with intent: below 100 % pause and report Buffering, at 100 % resume. Live is ignored.
class BufferingPolicy {
public:
	enum class Action { None, PauseForBuffering, ResumeFromBuffering };

	void reset(bool isLive) {
		live = isLive;
		pct = 100;
		paused = false;
	}

	// Going live drops a buffering pause: the caller resumes if it was paused for buffering.
	void setLive(bool isLive) {
		live = isLive;
		if (live) paused = false;
	}

	// Without the intent there is nothing to resume; with it, a partial buffer holds the start.
	void setWantPlaying(bool want) {
		wantPlaying = want;
		paused = want && !live && pct < 100;
	}

	Action onBuffering(int percent) {
		pct = std::clamp(percent, 0, 100);
		if (live) return Action::None;
		if (pct < 100) {
			if (!wantPlaying || paused) return Action::None;
			paused = true;
			return Action::PauseForBuffering;
		}
		if (!paused) return Action::None;
		paused = false;
		return Action::ResumeFromBuffering;
	}

	[[nodiscard]] int percent() const { return pct; }
	[[nodiscard]] bool isBufferingPaused() const { return paused; }
	[[nodiscard]] bool isLive() const { return live; }

private:
	bool live = false;
	bool wantPlaying = false;
	bool paused = false;
	int pct = 100;
};

// prerolling: opened (or restarted) and not yet prerolled; pipelinePlaying: playbin settled in PLAYING.
inline Status computeStatus(bool hasError, bool ended, bool opened, bool wantPlaying, bool pipelinePlaying,
														bool bufferingPaused, bool prerolling) {
	if (hasError) return Status::Error;
	if (!opened) return Status::Idle;
	if (ended) return Status::Ended;
	if (bufferingPaused || prerolling) return Status::Buffering;
	if (!wantPlaying) return Status::Paused;
	return pipelinePlaying ? Status::Playing : Status::Buffering;
}

// Cast producer pacing: pauses at lead >= W - 2*TD and resumes at lead <= W/2, W = playlistLength * TD, so the
// receiver stays inside the advertised window. Live or non-seekable inputs cannot outrun realtime: they only follow
// the receiver's pause.
class CastPacingPolicy {
public:
	void reset() { paused = false; }

	// Returns whether the producer should be paused.
	bool update(int64_t leadMs, int64_t targetDurationMs, int playlistLength, bool liveOrNonSeekable,
							bool receiverPaused) {
		if (liveOrNonSeekable) return paused = receiverPaused;
		if (targetDurationMs <= 0 || playlistLength <= 0) return paused = false;
		const int64_t window = playlistLength * targetDurationMs;
		const int64_t resumeAt = window / 2;
		// Short windows would invert the thresholds: keep at least one segment of hysteresis.
		const int64_t pauseAt = std::max(window - 2 * targetDurationMs, resumeAt + targetDurationMs);
		if (!paused && leadMs >= pauseAt) paused = true;
		else if (paused && leadMs <= resumeAt) paused = false;
		return paused;
	}

private:
	bool paused = false;
};

} // namespace fermata::policy
