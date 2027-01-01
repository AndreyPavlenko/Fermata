#pragma once

// Pure subtitle cue storage shared by the player cores: per-track append logs of plain text cues in media time, so
// seeks never invalidate them. Thread-safe; the store mutex is a leaf lock.

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <initializer_list>
#include <list>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace fermata::subs {

struct Cue {
	uint64_t startMs = 0;
	uint64_t endMs = 0;
	std::string text;
	bool operator==(const Cue &) const = default;
};

struct CueSlice {
	uint64_t generation = 0;
	size_t nextIndex = 0;
	std::vector<Cue> cues;
};

// Readers keep (generation, nextIndex) and read on; a new generation (replaced or cleared track) restarts at 0.
class CueStore {
public:
	// Appends cue at the track's tail unless the same (start, end, text) is there; returns version().
	uint64_t append(const std::string &trackKey, Cue cue) {
		std::lock_guard lock(m);
		Track &t = tracks[trackKey];
		if (add(t, std::move(cue))) ver.fetch_add(1, std::memory_order_acq_rel);
		return ver.load(std::memory_order_acquire);
	}

	// Replaces the track by cues (deduplicated in order) as a new generation; returns version().
	uint64_t replaceTrack(const std::string &trackKey, std::vector<Cue> cues) {
		std::lock_guard lock(m);
		Track &t = reset(trackKey);
		t.cues.reserve(cues.size());
		for (Cue &c : cues) add(t, std::move(c));
		return ver.fetch_add(1, std::memory_order_acq_rel) + 1;
	}

	void clearTrack(const std::string &trackKey) {
		std::lock_guard lock(m);
		reset(trackKey);
		ver.fetch_add(1, std::memory_order_acq_rel);
	}

	// Cues from fromIndex on; from 0 if knownGeneration (0 = any) is not the track's.
	CueSlice readFrom(const std::string &trackKey, size_t fromIndex, uint64_t knownGeneration = 0) const {
		std::lock_guard lock(m);
		const auto it = tracks.find(trackKey);
		if (it == tracks.end()) return {};
		const Track &t = it->second;
		if (knownGeneration != 0 && knownGeneration != t.generation) fromIndex = 0;
		const size_t from = std::min(fromIndex, t.cues.size());
		return {t.generation, t.cues.size(), {t.cues.begin() + static_cast<std::ptrdiff_t>(from), t.cues.end()}};
	}

	std::vector<Cue> snapshotTrack(const std::string &trackKey) const {
		std::lock_guard lock(m);
		const auto it = tracks.find(trackKey);
		return it == tracks.end() ? std::vector<Cue>() : it->second.cues;
	}

	// Bumped by every change of any track.
	uint64_t version() const { return ver.load(std::memory_order_acquire); }

private:
	struct Track {
		uint64_t generation = 1;
		std::vector<Cue> cues;
		// Cue hash -> indices: keeps bulk loads O(N) without a second copy of the texts.
		std::unordered_multimap<size_t, size_t> index;
	};

	static size_t hash(const Cue &c) {
		size_t h = std::hash<std::string>{}(c.text);
		for (const uint64_t v : {c.startMs, c.endMs})
			h ^= std::hash<uint64_t>{}(v) + static_cast<size_t>(0x9e3779b97f4a7c15ULL) + (h << 6) + (h >> 2);
		return h;
	}

	// Caller holds m.
	static bool add(Track &t, Cue cue) {
		const size_t h = hash(cue);
		for (auto [i, end] = t.index.equal_range(h); i != end; ++i)
			if (t.cues[i->second] == cue) return false;
		t.index.emplace(h, t.cues.size());
		t.cues.push_back(std::move(cue));
		return true;
	}

	// Caller holds m.
	Track &reset(const std::string &trackKey) {
		Track &t = tracks[trackKey];
		++t.generation;
		t.cues.clear();
		t.index.clear();
		return t;
	}

	mutable std::mutex m;
	std::unordered_map<std::string, Track> tracks;
	std::atomic<uint64_t> ver{0};
};

// cuesKey (stable media identity) -> store. Each core acquires on open and releases on stop or the next open; the
// last kLruCapacity released stores are kept, so a handover (local stop, remote open) reacquires the same one.
class CueRegistry {
public:
	static constexpr size_t kLruCapacity = 2;

	std::shared_ptr<CueStore> acquire(const std::string &key) {
		std::lock_guard lock(m);
		if (const auto it = active.find(key); it != active.end()) {
			++it->second.refs;
			return it->second.store;
		}
		std::shared_ptr<CueStore> store;
		if (const auto it = std::find_if(released.begin(), released.end(), [&](const auto &e) { return e.first == key; });
				it != released.end()) {
			store = std::move(it->second);
			released.erase(it);
		} else {
			store = std::make_shared<CueStore>();
		}
		active.emplace(key, Entry{store, 1});
		return store;
	}

	void release(const std::string &key) {
		std::lock_guard lock(m);
		const auto it = active.find(key);
		if (it == active.end() || --it->second.refs) return;
		released.emplace_front(key, std::move(it->second.store));
		active.erase(it);
		if (released.size() > kLruCapacity) released.pop_back();
	}

	static CueRegistry &instance() {
		static CueRegistry registry;
		return registry;
	}

private:
	struct Entry {
		std::shared_ptr<CueStore> store;
		size_t refs = 0;
	};

	std::mutex m;
	std::unordered_map<std::string, Entry> active;
	std::list<std::pair<std::string, std::shared_ptr<CueStore>>> released; // most recent first
};

} // namespace fermata::subs
