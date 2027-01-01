#include <chrono>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <iostream>
#include <mutex>
#include <string_view>

#include "ai/translate/Translator.h"
#include "base/Log.h"

namespace fermata::log {
bool enabled(Level) { return true; }
void print(Level, const char *, int, const char *fmt, ...) {
	va_list args;
	va_start(args, fmt);
	vfprintf(stderr, fmt, args);
	va_end(args);
	fputc('\n', stderr);
}
} // namespace fermata::log

extern "C" void fermata_lower_worker_priority() {}

int main(int argc, char **argv) {
	const bool batch = argc == 6 && std::string_view(argv[5]) == "batch";
	if (argc != 5 && !batch) {
		fprintf(stderr,
						"Usage: %s opusmt|llm-gpu|llm-cpu <models dir or GGUF file> <src> <tgt> [batch] < lines\n"
						"Translates line by line, or all the lines in one call; \\n in a line is a line break.\n",
						argv[0]);
		return 1;
	}
	std::vector<std::string> lines;
	for (std::string line; std::getline(std::cin, line);) {
		for (size_t i; (i = line.find("\\n")) != std::string::npos;) line.replace(i, 2, "\n");
		lines.push_back(std::move(line));
	}
	if (lines.empty()) return 1;
	const std::string impl = argv[1], path = argv[2], src = argv[3], tgt = argv[4];
	const auto translator = createTranslator(impl, path);
	if (!translator) return 1;
	const auto translate = [&](const std::vector<std::string> &texts, const std::vector<TranslatedLine> &before) {
		const auto start = std::chrono::steady_clock::now();
		auto out = translator->translate(texts, src, tgt, before);
		const std::chrono::duration<double, std::milli> ms = std::chrono::steady_clock::now() - start;
		return std::pair(std::move(out), ms.count());
	};

	const auto [first, loadMs] = translate({lines[0]}, {});
	if (first.empty()) {
		fprintf(stderr, "No model\n");
		return 2;
	}
	printf("%.0f ms with loading\n", loadMs);
	if (batch) {
		const auto [out, ms] = translate(lines, {});
		for (const auto &line : out) printf("%s\n", line.c_str());
		printf("%zu of %zu lines, %.0f ms\n", out.size(), lines.size(), ms);
		if (out.size() != lines.size()) return 2;
	} else {
		std::vector<TranslatedLine> before;
		for (const auto &line : lines) {
			const auto [out, ms] = translate({line}, before);
			if (out.size() != 1) return 2;
			printf("%s -> %s (%.0f ms)\n", line.c_str(), out[0].c_str(), ms);
			if (before.size() == 6) before.erase(before.begin());
			before.emplace_back(line, out[0]);
		}
	}

	// Order, untranslated passthrough and the one-time missing model report.
	std::mutex mux;
	std::condition_variable cv;
	std::vector<std::string> got;
	std::vector<std::string> missing;
	TranslationQueue queue(
			[&](const Sentence &s, const std::string &translation, const std::string &) {
				std::lock_guard lock(mux);
				got.push_back(s.text + "|" + translation);
				cv.notify_all();
			},
			[&](const std::string &lang) {
				std::lock_guard lock(mux);
				missing.push_back(lang);
				cv.notify_all();
			});
	queue.configure(impl, path, tgt);
	queue.push({lines[0], 0, 1000, src});
	queue.push({"a", 1000, 2000, "xx"});
	queue.push({"b", 2000, 3000, "xx"});
	queue.push({"c", 3000, 4000, ""});
	std::unique_lock lock(mux);
	cv.wait_for(lock, std::chrono::minutes(1), [&] { return got.size() == 4 && !missing.empty(); });
	const bool ok = got.size() == 4 && got[0] == lines[0] + "|" + first[0] && got[1] == "a|" && got[2] == "b|" &&
									got[3] == "c|" && missing == std::vector<std::string>{"xx"};
	printf("queue: %s\n", ok ? "ok" : "FAILED");
	return ok ? 0 : 3;
}
