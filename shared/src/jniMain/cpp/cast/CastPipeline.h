#pragma once

// Casting producer of one remote player: probes the opened media, then on demand streams it as fMP4 HLS into a
// session dir: uridecodebin3 -> passthrough | transcode (+ burnt-in subtitles) -> hlscmafsink, plus a WebVTT
// subtitle rendition (hlswebvttsink). Its own actor (a GLib main context thread), Whisper and cue tap; it shares only
// the CueStore with the local player (CueRegistry by cuesKey) and the process-wide model caches.

#include <chrono>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "player/Player.h"
#include "player/Policy.h"
#include "subtitles/CueStore.h"

namespace fermata::cast {

// What the media opened as a generation has, once its streams are known.
struct Probe {
	std::vector<std::string> videoTracks;
	std::vector<Player::Track> audioTracks;
	std::vector<Player::SubtitleTrack> subTracks; // embedded only
	int64_t durationMs = 0;												// 0 = unknown
	bool seekable = false;
	bool live = false; // GStreamer-live: never prerolls
};

enum class CastEvent : int32_t {
	Ready = 0,			 // text: the session's start, ms; its master playlist and a segment of every playlist are written
	TrackLoaded = 1, // text: an external track or track file, loaded into the store (empty if broken)
	TranslationMissing = 2, // text: the source language without a translation model
	SubtitleError = 3,			// text: the transcription's warning
};

// Called on the actor thread.
struct CastCallback {
	virtual ~CastCallback() = default;
	virtual void onActorStart() {}
	virtual void onActorStop() {}
	virtual void onProbed(int64_t gen, const Probe &probe) {}
	virtual void onEvent(int64_t gen, CastEvent type, const std::string &text) {}
	// The pipeline failed; it stays in NULL until the next open or produce.
	virtual void onError(int64_t gen, const fermata::policy::PlayerError &error) {}
	virtual void onCues(uint64_t version) {}
	// The media of sourceToken is no longer read.
	virtual void onSourceClosed(int64_t sourceToken) {}
};

class CastPipeline {
public:
	// Passthrough limits of the receiver: larger or other video is transcoded to H.264 within maxHeight.
	struct Formats {
		int maxHeight = 1080;
		bool hevc = false; // pass HEVC through
		bool uhd = false;	 // pass through up to 2160p
	};

	// An HLS session: master.m3u8 + video/ + audio/ (+ subs/) in dir, from startMs or the keyframe before it.
	struct Output {
		int64_t media = 0; // the open's gen: a session of other media is dropped
		std::string dir;
		int64_t startMs = 0;
		PlayerSelection selection;
		// [S1] fallback: text subtitles burnt in instead of a WebVTT rendition. Bitmap ones always are.
		bool burnIn = false;
		bool yellow = true; // [S3] the rendition marks the secondary <c.yellow>, else <i>
		int subScale = 100; // burnt-in subtitle size, percent
		unsigned maxFiles = 30;
	};

	// Starts the actor; no I/O.
	explicit CastPipeline(std::shared_ptr<CastCallback> callback);
	// Requests release without waiting.
	~CastPipeline();
	CastPipeline(const CastPipeline &) = delete;
	CastPipeline &operator=(const CastPipeline &) = delete;

	// Opens uri (headers: HTTP name/value pairs; an fd://N uri reads a duplicate of N, reported closed by sourceToken)
	// as generation gen with its cues in the shared store of cuesKey, prerolls it with selection and reports
	// onProbed(gen), or onError(gen). The probed pipeline is held until produce or idle.
	void open(int64_t gen, std::string uri, std::vector<std::string> headers, int64_t sourceToken, std::string cuesKey,
						PlayerSelection selection, Formats formats);
	// Streams the opened media as output, reported by CastEvent::Ready(gen) or onError(gen). The probed pipeline is
	// reused for the same selection without burn-in, any other session restarts from NULL: the gated resume seek to
	// startMs is its only flush.
	void produce(int64_t gen, Output output);
	// No session (NULL), the media of the open's gen stays open: the receiver plays it directly.
	void idle(int64_t media);
	// Closes the media.
	void stop();
	// The shown tracks, primary and secondary; selected external tracks are loaded.
	void setSubtitles(std::string primary, std::string secondary);
	// Receiver position in session time (ms since the start Ready reported) and pause: paces the producer.
	void updateReceiver(int64_t positionMs, bool paused);
	void addSubtitleStream(std::string id, std::string uri, std::vector<std::string> headers, std::string lang);
	// modelPath empty disables transcription.
	void transcribe(std::string modelPath, std::string vadModelPath, std::string lang, bool useGpu, unsigned lookaheadMs);
	void translate(std::string translator, std::string modelsDir, std::string lang, std::string sourceTrack,
								 std::string sourceLang);
	void addCues(std::string id, std::vector<fermata::subs::Cue> cues);
	void setTrackFile(std::string id, std::string uri);

	// Any thread; never waits for the actor.
	[[nodiscard]] fermata::subs::CueSlice readCues(const std::string &id, size_t fromIndex,
																								 uint64_t knownGeneration) const;
	// Any thread: the merged WebVTT file of the tracks (secondary may be empty), see fermata::subs::mergeVtt.
	[[nodiscard]] std::string sidecarVtt(const std::string &primary, const std::string &secondary, bool yellow) const;

	void releaseAsync();
	bool awaitReleased(std::chrono::milliseconds timeout);

private:
	struct Impl;
	std::shared_ptr<Impl> impl;
};

} // namespace fermata::cast
