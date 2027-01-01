#pragma once

// Minimal self-contained unit test harness: TEST registers a case, CHECK records a failure and continues,
// REQUIRE also ends the case. test::run() prints a summary and returns non-zero on any failure.

#include <cstdio>
#include <exception>
#include <vector>

namespace test {

struct Case {
	const char *name;
	void (*body)();
};

struct Abort : std::exception {};

inline std::vector<Case> &cases() {
	static std::vector<Case> all;
	return all;
}

inline int failures = 0;

inline void fail(const char *expr, const char *file, int line) {
	std::fprintf(stderr, "%s:%d: FAILED: %s\n", file, line, expr);
	++failures;
}

struct Registrar {
	Registrar(const char *name, void (*body)()) { cases().push_back({name, body}); }
};

inline int run() {
	int failed = 0;
	for (const auto &c : cases()) {
		const int before = failures;
		try {
			c.body();
		} catch (const Abort &) {
		} catch (const std::exception &e) {
			std::fprintf(stderr, "%s: exception: %s\n", c.name, e.what());
			++failures;
		}
		const bool ok = failures == before;
		failed += !ok;
		std::printf("[%s] %s\n", ok ? "PASS" : "FAIL", c.name);
	}
	std::printf("%zu tests, %d failed\n", cases().size(), failed);
	return failed ? 1 : 0;
}

} // namespace test

#define TEST(name)                                                                                                     \
	static void test_##name();                                                                                           \
	static const test::Registrar registrar_##name{#name, &test_##name};                                                  \
	static void test_##name()
#define CHECK(expr)                                                                                                    \
	do {                                                                                                                 \
		if (!(expr)) test::fail(#expr, __FILE__, __LINE__);                                                                \
	} while (0)
#define REQUIRE(expr)                                                                                                  \
	do {                                                                                                                 \
		if (!(expr)) {                                                                                                     \
			test::fail(#expr, __FILE__, __LINE__);                                                                           \
			throw test::Abort{};                                                                                             \
		}                                                                                                                  \
	} while (0)
