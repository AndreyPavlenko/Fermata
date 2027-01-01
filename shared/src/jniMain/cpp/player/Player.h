#pragma once

#include <glib.h>

#include <chrono>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "Policy.h"
#include "subtitles/CueStore.h"

struct Callback;

// One actor per player: every command and bus message runs serially on the player's GLib main context thread.
// Commands only enqueue and return; the actor reports through Callback, never from GStreamer streaming threads.
// Subtitle tracks are named by TrackId strings, also the CueStore keys: "emb:<n>" (embedded stream n), "ext:<hash>"
// (external file, see addSubtitleStream), "gen" (Whisper) and "tr:<source id>:<lang>" (translation); empty = off.
// Stream selection; -1 deselects video or audio (e.g. a muted preview). Outside Player: a default argument of it.
struct PlayerSelection {
	static constexpr int DEFAULT_AUDIO = -2;
	int videoTrack = 0;
	int audioTrack = DEFAULT_AUDIO;
	std::string subPrimary;
	std::string subSecondary;
};

struct Player {
	using Selection = PlayerSelection;

	struct Track {
		std::string lang;
		std::string codec;
		std::string name;
		bool operator==(const Track &) const = default;
	};
	struct SubtitleTrack {
		std::string id;
		std::string lang;
		bool text = false; // bitmap tracks cannot be paired
		std::string name;
		bool operator==(const SubtitleTrack &) const = default;
	};
	// Immutable state pushed once per dispatch batch. Invariants: stop -> Idle with a new epoch, no duration and no
	// tracks; error is set iff status == Error; Ended once per epoch; the core never sets a title.
	struct Snapshot {
		int64_t epoch = 0;
		fermata::policy::Status status = fermata::policy::Status::Idle;
		std::string uri;
		int64_t positionMs = 0;
		float speed = 1.0f;
		float volume = 1.0f;
		int64_t audioDelayMs = 0;
		int64_t durationMs = 0;
		bool seekable = false;
		bool live = false;
		int64_t seekTargetMs = -1; // -1 = none
		int32_t bufferingPct = 100;
		uint64_t tracksVersion = 0;
		std::vector<std::string> videoTracks;
		int videoTrack = 0;
		std::vector<Track> audioTracks;
		int audioTrack = 0;
		std::vector<SubtitleTrack> subTracks;
		std::string subTrack;
		std::string subTrack2;
		fermata::policy::PlayerError error;
		std::string subtitleError;
		std::string translationMissing;
		uint64_t cuesVersion = 0; // version of the media's CueStore, see readCues
		int32_t videoWidth = 0;		// negotiated display size, 0 = unknown
		int32_t videoHeight = 0;
		bool stalled = false;
		bool operator==(const Snapshot &) const = default;
	};

	// Creates the pipeline and starts the actor; no I/O.
	explicit Player(std::shared_ptr<Callback> callback);
	// Requests release without waiting; the actor finishes it on its own.
	~Player();
	Player(const Player &) = delete;
	Player &operator=(const Player &) = delete;

	// headers: name/value pairs of the HTTP requests. sourceToken is reported by Callback::onSourceClosed once
	// the pipeline no longer reads the media (0 = none). An fd://N uri plays a duplicate of N, so N may be closed
	// once its token is reported. startMs > 0 prerolls paused at that position before playing; at or past the known
	// duration it starts from 0. cuesKey is the stable media identity of the shared CueStore (empty = uri).
	// selection is applied before playing: streams once known, subtitle slots at once (external ones once added).
	void prepare(std::string uri, std::vector<std::string> headers, int64_t sourceToken = 0, int64_t startMs = 0,
							 std::string cuesKey = "", Selection selection = {});
	void play();
	void pause();
	void stop();
	// Coalesced: the latest wins, at most one flushing seek in flight. Not accurate: nearest keyframe.
	void seekTo(uint64_t posMs, bool accurate = true);
	void setAudioDelay(int64_t delayNs);
	void setSpeed(float speed);
	void setVolume(float volume);
	// With more than one HLS variant, videoTracks is "Auto" then the variants by descending bandwidth: 0 is
	// adaptive, k pins variant k through hlsdemux2's min/max-bitrate.
	void setVideoStream(int index);
	// Caps adaptive (HLS/DASH) variants at bps, 0 = unlimited; a pinned variant (setVideoStream) wins.
	void setMaxBitrate(uint32_t bps);
	// Caps adaptive (HLS/DASH) variants at a width x height display in landscape (0 = unlimited per axis); a pinned
	// variant wins.
	void setMaxVideoSize(uint32_t width, uint32_t height);
	// -1 deselects audio, unless there is no video.
	void setAudioStream(int index);
	// Shows primary (white, bottom) and secondary (yellow, top) track ids. Bitmap tracks are never paired.
	// The applied pair is reported by the snapshot.
	void setSubtitleStreams(std::string primary, std::string secondary = "");
	// Local subtitle font size in percent of the default.
	void setSubtitleScale(int scale);
	// VideoScale id (VideoScale.h); out of range: BestFit.
	void setVideoScale(int scale);
	// Registers the external subtitle file uri as track id ("ext:...") until the next prepare; loaded once selected.
	// headers: name/value pairs of the HTTP requests.
	void addSubtitleStream(std::string id, std::string uri, std::vector<std::string> headers, std::string lang);
	// modelPath empty disables transcription. lookaheadMs is how far ahead of
	// playback whisper receives audio.
	void transcribe(std::string modelPath, std::string vadModelPath, std::string lang, bool useGpu, guint lookaheadMs);
	// Translates sourceTrack to lang (empty = off) from sourceLang (ISO 639-1, empty = unknown) as track
	// "tr:<sourceTrack>:<lang>" with the translator and its models in modelsDir. Generated and embedded sources are
	// translated natively; external ones are fed by addCues and setTrackFile.
	void translate(std::string translator, std::string modelsDir, std::string lang, std::string sourceTrack = "gen",
								 std::string sourceLang = "");
	// Appends cues to track id of the current media.
	void addCues(std::string id, std::vector<fermata::subs::Cue> cues);
	// Replaces the cues of track id by the subtitle file uri (path or URI), e.g. a finished translation.
	void setTrackFile(std::string id, std::string uri);

	// Plain text cues of track id of the current media from fromIndex on, see CueStore::readFrom.
	// Any thread; never waits for the actor.
	[[nodiscard]] fermata::subs::CueSlice readCues(const std::string &id, size_t fromIndex,
																								 uint64_t knownGeneration) const;

	// Surface calls run on the caller's thread through SurfaceBinding, never on the actor.
	void attachSurface(uintptr_t handle);
	// Replaces expectedHandle by fallbackHandle; false if the GL thread did not drop it within timeoutMs.
	bool detachSurface(uintptr_t expectedHandle, uintptr_t fallbackHandle, int64_t timeoutMs);
	void exposeSurface();

	// Blocks until every command enqueued before it ran and a resulting snapshot was pushed. Tests only.
	void sync();
	// Tears the pipeline down to NULL on the actor, then stops it. Idempotent; later commands are dropped.
	void releaseAsync();
	// True once released and the actor stopped.
	bool awaitReleased(std::chrono::milliseconds timeout);

private:
	struct Impl;
	std::shared_ptr<Impl> impl;
};

// Called on the actor thread unless noted.
struct Callback {
	virtual ~Callback() = default;
	// First and last calls on the actor thread.
	virtual void onActorStart() {}
	virtual void onActorStop() {}
	virtual void onSnapshot(const Player::Snapshot &s) {}
	// Called from the stall monitor thread.
	virtual void onStalled(bool stalled) {}
	// The pipeline reached NULL: the media of sourceToken is no longer read.
	virtual void onSourceClosed(int64_t sourceToken) {}
};
