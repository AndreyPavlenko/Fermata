#include "TestHarness.h"
#include "ai/translate/Translator.h"
#include "base/Log.h"

using namespace std::chrono_literals;

namespace fermata::log {
bool enabled(Level) { return false; }
void print(Level, const char *, int, const char *, ...) {}
} // namespace fermata::log

extern "C" void fermata_lower_worker_priority() {}

namespace {
using Lines = std::vector<std::string>;
using Pairs = std::vector<TranslatedLine>;

struct Call {
	Lines texts;
	Pairs before;
};

// Used by the queue's worker, and by the tests while it is idle.
std::vector<Call> calls;
bool broken = false;

struct StubTranslator final : Translator {
	Lines translate(const Lines &texts, const std::string &, const std::string &tgt, const Pairs &before) override {
		calls.push_back({texts, before});
		if (broken) throw LoadFailed("broken");
		Lines out;
		for (const auto &t : texts) out.emplace_back(t).append(">").append(tgt);
		return out;
	}
};

struct Queue {
	Lines out;
	int missing = 0;
	TranslationQueue queue{[this](const Sentence &s, const std::string &translation, const std::string &tgt) {
													 out.push_back(s.text + '|' + translation + '|' + tgt);
												 },
												 [this](const std::string &) { ++missing; }};

	Queue() {
		calls.clear();
		broken = false;
		queue.configure("llm-cpu", "model", "ru");
	}

	void push(const char *text, unsigned from = 0, const char *lang = "en") { queue.push({text, 0, 1000, lang}, from); }
	void wait() { REQUIRE(queue.waitIdle(10s)); }
};
} // namespace

std::unique_ptr<Translator> createTranslator(const std::string &, const std::string &, const std::atomic_bool *) {
	return std::make_unique<StubTranslator>();
}

TEST(translation_llm_takes_sentences_one_by_one_with_context) {
	Queue q;
	for (const char *text : {"1", "2", "3", "4", "5", "6", "7", "8"}) q.push(text);
	q.wait();
	REQUIRE(calls.size() == 8 && q.out.size() == 8);
	for (const auto &c : calls) CHECK(c.texts.size() == 1);
	CHECK(calls[0].before.empty());
	const Pairs last{{"2", "2>ru"}, {"3", "3>ru"}, {"4", "4>ru"}, {"5", "5>ru"}, {"6", "6>ru"}, {"7", "7>ru"}};
	CHECK(calls[7].before == last);
	CHECK(q.out.front() == "1|1>ru|ru" && q.out.back() == "8|8>ru|ru");
}

TEST(translation_context_resets) {
	Queue q;
	q.push("a");
	q.wait();
	q.queue.clear();
	q.push("b");
	q.wait();
	q.queue.configure("llm-cpu", "model", "de");
	q.push("c");
	q.push("d");
	q.push("e", 0, "fr");
	q.wait();
	REQUIRE(calls.size() == 5);
	CHECK(calls[1].before.empty());
	CHECK(calls[2].before.empty());
	CHECK(calls[3].before.size() == 1 && calls[3].before[0] == TranslatedLine("c", "c>de"));
	CHECK(calls[4].before.empty());
}

TEST(translation_load_failure_waits_for_configure) {
	Queue q;
	broken = true;
	q.push("a");
	q.push("b");
	q.wait();
	CHECK(calls.size() == 1);
	CHECK(q.missing == 0);
	broken = false;
	q.queue.configure("llm-cpu", "model", "ru");
	q.push("c");
	q.wait();
	const Lines expected{"a||ru", "b||ru", "c|c>ru|ru"};
	CHECK(q.out == expected);
}

TEST(translation_accepts_only_the_current_producer) {
	Queue q;
	q.queue.setProducer(1);
	q.push("a", 1);
	q.push("not installed yet", 2);
	q.queue.setProducer(2);
	q.push("replaced", 1);
	q.push("b", 2);
	q.wait();
	q.queue.clear(); // a seek
	q.push("c", 2);
	q.wait();
	q.queue.configure("", "", "");
	q.queue.setProducer(0);
	q.push("removed", 2);
	q.wait();
	const Lines expected{"a|a>ru|ru", "b|b>ru|ru", "c|c>ru|ru"};
	CHECK(q.out == expected);
}
