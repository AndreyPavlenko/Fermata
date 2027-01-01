#include "TestHarness.h"
#include "subtitles/CueStore.h"

#include <thread>

using fermata::subs::Cue;
using fermata::subs::CueRegistry;
using fermata::subs::CueStore;

TEST(cueStoreDedupsByStartEndText) {
	CueStore s;
	const uint64_t v1 = s.append("emb:0", {0, 10, "a"});
	CHECK(v1 == 1);
	CHECK(s.append("emb:0", {0, 10, "a"}) == v1); // duplicate: no change
	CHECK(s.append("emb:0", {0, 10, "b"}) == 2);
	CHECK(s.append("emb:0", {0, 11, "a"}) == 3);
	CHECK(s.append("emb:1", {0, 10, "a"}) == 4); // other track
	CHECK(s.snapshotTrack("emb:0") == (std::vector<Cue>{{0, 10, "a"}, {0, 10, "b"}, {0, 11, "a"}}));
	CHECK(s.version() == 4);
}

TEST(cueStoreAppendsOutOfOrderAtTail) {
	CueStore s;
	s.append("gen", {50, 60, "late"});
	s.append("gen", {10, 20, "early"});
	CHECK(s.snapshotTrack("gen") == (std::vector<Cue>{{50, 60, "late"}, {10, 20, "early"}}));
}

TEST(cueStoreReadsIncrementally) {
	CueStore s;
	CHECK(s.readFrom("tr", 0).generation == 0);
	CHECK(s.readFrom("tr", 0).cues.empty());
	for (uint64_t i = 0; i < 3; i++) s.append("tr", {i, i + 1, "c" + std::to_string(i)});
	const auto all = s.readFrom("tr", 0);
	CHECK(all.generation == 1);
	CHECK(all.nextIndex == 3);
	CHECK(all.cues.size() == 3);
	s.append("tr", {9, 10, "c9"});
	const auto next = s.readFrom("tr", all.nextIndex, all.generation);
	CHECK(next.nextIndex == 4);
	CHECK(next.cues == (std::vector<Cue>{{9, 10, "c9"}}));
	CHECK(s.readFrom("tr", 99, all.generation).cues.empty());
	CHECK(s.readFrom("tr", 99, all.generation).nextIndex == 4);
}

TEST(cueStoreReplaceBumpsGeneration) {
	CueStore s;
	s.append("ext:1000", {0, 1, "old"});
	const auto before = s.readFrom("ext:1000", 0);
	const uint64_t v = s.version();
	CHECK(s.replaceTrack("ext:1000", {{1, 2, "x"}, {1, 2, "x"}, {3, 4, "y"}}) == v + 1);
	const auto after = s.readFrom("ext:1000", before.nextIndex, before.generation);
	CHECK(after.generation == before.generation + 1);
	CHECK(after.cues == (std::vector<Cue>{{1, 2, "x"}, {3, 4, "y"}})); // restarted at 0, deduplicated
	s.clearTrack("ext:1000");
	CHECK(s.version() == v + 2);
	const auto cleared = s.readFrom("ext:1000", 2, after.generation);
	CHECK(cleared.generation == after.generation + 1);
	CHECK(cleared.cues.empty());
	CHECK(cleared.nextIndex == 0);
	CHECK(s.append("ext:1000", {1, 2, "x"}) == v + 3); // the dedup index went with the cues
}

TEST(cueStoreConcurrentAppends) {
	CueStore s;
	std::vector<std::thread> writers;
	writers.reserve(4);
	for (int w = 0; w < 4; w++)
		writers.emplace_back([&s, w] {
			for (uint64_t i = 0; i < 500; i++) s.append("gen", {i, i + 1, std::to_string(w % 2)});
		});
	for (auto &t : writers) t.join();
	CHECK(s.snapshotTrack("gen").size() == 1000);
	CHECK(s.version() == 1000);
}

TEST(cueRegistrySharesActive) {
	CueRegistry r;
	const auto a = r.acquire("m");
	const auto b = r.acquire("m");
	CHECK(a == b);
	r.release("m");
	CHECK(r.acquire("m") == a); // still active
	r.release("m");
	r.release("m");
	r.release("unknown");
}

TEST(cueRegistryLruKeepsTwoReleased) {
	CueRegistry r;
	auto a = r.acquire("a");
	a->append("gen", {0, 1, "kept"});
	const auto b = r.acquire("b");
	r.release("a");
	r.release("b");
	const auto again = r.acquire("a");
	CHECK(again == a);
	CHECK(again->snapshotTrack("gen").size() == 1);
	r.release("a"); // released: a, b
	r.acquire("c");
	r.release("c"); // released: c, a; b evicted
	CHECK(r.acquire("b") != b);
	CHECK(r.acquire("a") == a); // released: c
	r.acquire("x");
	r.acquire("y");
	r.release("a"); // released: a, c
	r.release("x"); // released: x, a; c evicted
	r.release("y"); // released: y, x; a evicted
	CHECK(r.acquire("a") != a);
}
