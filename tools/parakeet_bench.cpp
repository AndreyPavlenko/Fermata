// Linux x64 and Android arm64 ORT gate. Build and run with parakeet_bench.py.
#include "../shared/src/jniMain/cpp/ai/stt/parakeet/ParakeetTdt.h"
#include <sys/resource.h>

#include <algorithm>
#include <chrono>
#include <ctime>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <thread>
#include <vector>

using namespace std::chrono;
using Clock = steady_clock;

namespace {
constexpr int rate = 16000;

long peakKiB() {
	rusage usage{};
	if (getrusage(RUSAGE_SELF, &usage)) throw std::runtime_error("getrusage failed");
	return usage.ru_maxrss;
}

Ort::Session session(const char *path, int threads = 1) {
	auto model = parakeet::session(path, threads);
	std::cout << path << " peak KiB=" << peakKiB() << '\n';
	for (bool input : {true, false}) {
		const auto names = input ? model.GetInputNames() : model.GetOutputNames();
		for (size_t i = 0; i < names.size(); ++i) {
			auto type = input ? model.GetInputTypeInfo(i) : model.GetOutputTypeInfo(i);
			auto info = type.GetTensorTypeAndShapeInfo();
			std::cout << (input ? "  in " : "  out ") << names[i] << " type=" << info.GetElementType();
			for (auto d : info.GetShape()) std::cout << ' ' << d;
			std::cout << '\n';
		}
	}
	return model;
}

} // namespace

int main() try {
	std::cout << std::unitbuf;
	if (setpriority(PRIO_PROCESS, 0, 5)) std::cerr << "setpriority failed\n";
	const int cores = std::thread::hardware_concurrency();
#ifdef __ANDROID__
	const int threads = std::clamp(cores * 3 / 4, 1, 8);
#else
	const int threads = std::clamp(cores / 2, 1, 8);
#endif
	const auto version = Ort::GetVersionString();
	std::cout << "ORT " << version << " encoder threads=" << threads << '\n';
	if (version != "1.31.1") throw std::runtime_error("Expected ORT 1.31.1");
	auto mel = session("nemo128.onnx");
	auto encoder = session("encoder-model.int8.onnx", threads);
	auto decoder = session("decoder_joint-model.int8.onnx");
	const auto cpuMemory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
	const auto tensor = [&](auto *data, size_t count, std::initializer_list<int64_t> shape) {
		return Ort::Value::CreateTensor(cpuMemory, data, count, shape.begin(), shape.size());
	};
	std::vector<float> audio(28 * rate);
	if (!std::ifstream("speech.f32", std::ios::binary)
					 .read(reinterpret_cast<char *>(audio.data()), audio.size() * sizeof(float)))
		throw std::runtime_error("Expected 28 seconds of 16 kHz speech");
	const auto pieces = parakeet::vocabulary("vocab.txt");
	const auto run = [&](int seconds, bool showText = false) {
		int64_t count = seconds * rate;
		const char *wave[] = {"waveforms", "waveforms_lens"}, *features[] = {"features", "features_lens"};
		const char *signal[] = {"audio_signal", "length"}, *encoded[] = {"outputs", "encoded_lengths"};
		Ort::Value data[] = {tensor(audio.data(), count, {1, count}), tensor(&count, 1, {1})};
		const auto start = Clock::now();
		auto m = mel.Run(Ort::RunOptions{nullptr}, wave, data, 2, features, 2);
		const auto preprocessed = Clock::now();
		auto e = encoder.Run(Ort::RunOptions{nullptr}, signal, m.data(), 2, encoded, 2);
		const auto inferred = Clock::now();
		std::vector<int> tokens;
		parakeet::decode(
				decoder, e, Ort::RunOptions{nullptr}, [] { return false; },
				[&](int token, int, int) { tokens.push_back(token); });
		const auto end = Clock::now();
		const auto ms = [](auto d) { return duration<double, std::milli>(d).count(); };
		std::cout << seconds << "s mel=" << ms(preprocessed - start) << " encoder=" << ms(inferred - preprocessed)
							<< " TDT=" << ms(end - inferred) << " total_ms=" << ms(end - start) << " tokens=" << tokens.size()
							<< " peak_KiB=" << peakKiB() << '\n';
		if (tokens.empty()) throw std::runtime_error("No speech decoded");
		if (showText) {
			for (int token : tokens) std::cout << pieces[token];
			std::cout << '\n';
		}
		return ms(end - start);
	};
	std::cout << "Warmup\n";
	run(5, true);
	for (int seconds : {5, 10, 15, 20, 28}) run(seconds);
	for (int window : {15, 10}) {
		std::cout << "Sustained " << window << "s at 2s cadence\n";
		const auto start = Clock::now();
		const auto cpu = std::clock();
		std::vector<double> times;
		for (int i = 0; i < 30; ++i) {
			std::this_thread::sleep_until(start + seconds(2 * i));
			times.push_back(run(window));
		}
		const auto wall = duration<double>(Clock::now() - start).count();
		std::sort(times.begin(), times.end());
		std::cout << "median_ms=" << (times[14] + times[15]) / 2 << " max_ms=" << times.back()
							<< " overruns=" << std::count_if(times.begin(), times.end(), [](double ms) { return ms > 2000; })
							<< " wall_seconds=" << wall << " CPU_seconds=" << double(std::clock() - cpu) / CLOCKS_PER_SEC << '\n';
		if (times.back() < 1500) break;
	}
	return 0;
} catch (const std::exception &e) {
	std::cerr << e.what() << '\n';
	return 1;
}
