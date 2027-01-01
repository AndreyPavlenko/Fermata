#pragma once

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <functional>
#include <mutex>
#include <unordered_map>
#include <utility>
#include <vector>

namespace fermata::runtime {

// The clock of PlayerHandle::busySinceNs and checkStalls.
inline int64_t steadyNs() {
	return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
			.count();
}

struct PlayerHandle {
	std::function<void()> requestRelease;
	std::function<bool(std::chrono::milliseconds)> awaitReleased;
	// Monotonic ns since the actor became busy with a dispatch, 0 while idle; empty: not monitored.
	std::function<int64_t()> busySinceNs{};
	// Stall transitions, called from the stall monitor thread; must never block on the actor.
	std::function<void(bool)> stalled{};
};

// Pure registry behind registerPlayer/unregisterPlayer/shutdownAllPlayers and the stall monitor. Callbacks and
// handle destructors run outside the mutex, so they may (un)register synchronously.
class PlayerRegistry {
public:
	uint64_t add(PlayerHandle handle) {
		std::lock_guard lock(mutex);
		players.emplace(++lastId, Entry{std::move(handle)});
		return lastId;
	}

	void remove(uint64_t id) {
		decltype(players)::node_type removed; // declared before the lock: destroyed after unlocking
		std::lock_guard lock(mutex);
		removed = players.extract(id);
	}

	// Requests release on every registered player, then joins them within one shared timeout budget.
	bool shutdownAll(std::chrono::milliseconds timeout) {
		const auto deadline = std::chrono::steady_clock::now() + timeout;
		std::vector<PlayerHandle> snapshot;
		{
			std::lock_guard lock(mutex);
			snapshot.reserve(players.size());
			for (const auto &[id, e] : players) snapshot.push_back(e.handle);
		}
		for (const auto &h : snapshot) h.requestRelease();
		bool all = true;
		for (const auto &h : snapshot) {
			const auto left = std::chrono::ceil<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now());
			all &= h.awaitReleased(std::max(left, std::chrono::milliseconds::zero()));
		}
		return all;
	}

	// A player is stalled while its actor stays busy on one dispatch for longer than thresholdNs; each transition is
	// reported once. Single caller (the monitor thread): it alone writes the flags.
	void checkStalls(int64_t nowNs, int64_t thresholdNs) {
		std::vector<std::pair<uint64_t, PlayerHandle>> monitored;
		{
			std::lock_guard lock(mutex);
			for (const auto &[id, e] : players)
				if (e.handle.busySinceNs) monitored.emplace_back(id, e.handle);
		}
		std::vector<std::pair<PlayerHandle *, bool>> changed;
		for (auto &[id, h] : monitored) {
			const int64_t since = h.busySinceNs();
			const bool stalled = since != 0 && nowNs - since > thresholdNs;
			std::lock_guard lock(mutex);
			const auto it = players.find(id);
			if (it == players.end() || it->second.stalled == stalled) continue;
			it->second.stalled = stalled;
			changed.emplace_back(&h, stalled);
		}
		for (const auto &[h, stalled] : changed)
			if (h->stalled) h->stalled(stalled);
	}

private:
	struct Entry {
		PlayerHandle handle;
		bool stalled = false;
	};
	std::mutex mutex;
	std::unordered_map<uint64_t, Entry> players;
	uint64_t lastId = 0;
};

} // namespace fermata::runtime
