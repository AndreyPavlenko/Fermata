#pragma once

#include "ParakeetLang.h"
#include <algorithm>
#include <array>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <onnxruntime_cxx_api.h>
#include <stdexcept>
#include <string>
#include <vector>

// Shared by the device benchmark and production. Keep the CPU settings identical.
namespace parakeet {

inline Ort::Session session(const std::filesystem::path &path, int threads = 1) {
	static Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "parakeet");
	Ort::SessionOptions options;
	options.SetIntraOpNumThreads(threads);
	options.SetInterOpNumThreads(1);
	// Avoid retaining large intermediate buffers between windows (especially 28 s dictation).
	options.DisableCpuMemArena();
	options.SetGraphOptimizationLevel(ORT_ENABLE_ALL);
	options.AddConfigEntry("session.intra_op.allow_spinning", "0");
	return {env, path.c_str(), options};
}

inline std::vector<std::string> vocabulary(const std::filesystem::path &path) {
	std::ifstream vocab(path);
	std::vector<std::string> pieces(blank + 1);
	for (int i = 0; i <= blank; ++i) {
		std::string line;
		if (!std::getline(vocab, line) || !line.ends_with(" " + std::to_string(i)))
			throw std::runtime_error("Invalid Parakeet vocabulary");
		pieces[i] = line.substr(0, line.rfind(' '));
	}
	if (pieces.back() != "<blk>") throw std::runtime_error("Unexpected blank");
	return pieces;
}

inline std::pair<int64_t, int64_t> validateEncoded(const std::vector<Ort::Value> &encoded) {
	const auto output = encoded[0].GetTensorTypeAndShapeInfo();
	const auto lengthInfo = encoded[1].GetTensorTypeAndShapeInfo();
	if (output.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT ||
			lengthInfo.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 || lengthInfo.GetElementCount() != 1)
		throw std::runtime_error("Unexpected encoder types");
	const auto dims = output.GetShape();
	const auto frames = *encoded[1].GetTensorData<int64_t>();
	if (dims.size() != 3 || dims[0] != 1 || dims[1] != 1024 || frames <= 0 || frames > dims[2])
		throw std::runtime_error("Invalid encoder output");
	return {frames, dims[2]};
}

template <class Abort, class Emit>
void decode(Ort::Session &decoder, const std::vector<Ort::Value> &encoded, const Ort::RunOptions &options,
						const Abort &abort, Emit emit, const LangFilter *filter = nullptr) {
	const auto [frames, stride] = validateEncoded(encoded);
	const auto *features = encoded[0].GetTensorData<float>();
	const char *inputs[] = {"encoder_outputs", "targets", "target_length", "input_states_1", "input_states_2"};
	const char *outputs[] = {"outputs", "output_states_1", "output_states_2"};
	float frame[1024], zero[2 * 640]{};
	int32_t token = blank, length = 1;
	const auto cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
	const auto tensor = [&](auto *data, size_t count, std::initializer_list<int64_t> shape) {
		return Ort::Value::CreateTensor(cpu, data, count, shape.begin(), shape.size());
	};
	Ort::Value args[] = {tensor(frame, 1024, {1, 1024, 1}), tensor(&token, 1, {1, 1}), tensor(&length, 1, {1}),
											 tensor(zero, 1280, {2, 1, 640}), tensor(zero, 1280, {2, 1, 640})};
	int symbols = 0;
	for (int t = 0; t < frames && !abort();) {
		for (int i = 0; i < 1024; ++i) frame[i] = features[i * stride + t];
		auto result = decoder.Run(options, inputs, args, 5, outputs, 3);
		const auto logits = result[0].GetTensorTypeAndShapeInfo();
		if (logits.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || logits.GetElementCount() != blank + 1 + 5)
			throw std::runtime_error("Expected 8193 token and 5 duration logits");
		const auto *scores = result[0].template GetTensorData<float>();
		const auto *durations = scores + blank + 1;
		const int next = selectToken(scores, blank, filter);
		int advance = static_cast<int>(std::max_element(durations, durations + 5) - durations);
		if (next != blank) {
			token = next;
			emit(token, t, advance);
			args[3] = std::move(result[1]);
			args[4] = std::move(result[2]);
			++symbols;
		}
		if (!advance && (next == blank || symbols == 10)) advance = 1;
		if (advance) symbols = 0;
		t += advance;
	}
}

template <class Abort, class Emit>
void decodeBeam(Ort::Session &decoder, const std::vector<Ort::Value> &encoded, const Ort::RunOptions &options,
								const Abort &abort, const std::vector<std::string> &pieces, const LangFilter *filter,
								const HintTrie *hints, Emit emit) {
	const auto [frames64, stride] = validateEncoded(encoded);
	const int frames = static_cast<int>(frames64);
	const int beamSize = frames > 125 ? 2 : 4;
	const auto *features = encoded[0].GetTensorData<float>();
	const char *inputs[] = {"encoder_outputs", "targets", "target_length", "input_states_1", "input_states_2"};
	const char *outputs[] = {"outputs", "output_states_1", "output_states_2"};
	const auto cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
	const auto tensor = [&](auto *data, size_t count, std::initializer_list<int64_t> shape) {
		return Ort::Value::CreateTensor(cpu, data, count, shape.begin(), shape.size());
	};
	const bool activeFilter = filter && filter->active() && filter->kind.size() == blank;
	const bool activeHints = hints && !hints->empty();
	constexpr float hintBoost = 2.5f;

	struct Emitted {
		int token;
		size_t frame;
		size_t duration;
	};
	struct Hyp {
		float score = 0.0f;
		int32_t lastToken = blank;
		std::vector<Emitted> tokens;
		std::array<float, 1280> h{}, c{};
		int trieState = 0;
		float pendingHintBoost = 0.0f;
	};
	const auto sameTokens = [](const Hyp &a, const Hyp &b) {
		if (a.tokens.size() != b.tokens.size()) return false;
		for (size_t i = 0; i < a.tokens.size(); ++i)
			if (a.tokens[i].token != b.tokens[i].token) return false;
		return true;
	};

	std::vector<std::vector<Hyp>> buckets(frames + 5);
	buckets[0].emplace_back();
	std::vector<Hyp> finished;
	float frame[1024];
	int32_t length = 1;

	for (int t = 0; t < frames && !abort(); ++t) {
		auto &hyps = buckets[t];
		if (hyps.empty()) continue;
		std::sort(hyps.begin(), hyps.end(), [](const Hyp &a, const Hyp &b) { return a.score > b.score; });
		std::vector<Hyp> current;
		current.reserve(beamSize);
		for (auto &h : hyps) {
			if (std::none_of(current.begin(), current.end(), [&](const Hyp &u) { return sameTokens(u, h); }))
				current.push_back(std::move(h));
			if (static_cast<int>(current.size()) >= beamSize) break;
		}
		hyps.clear();

		for (int i = 0; i < 1024; ++i) frame[i] = features[i * stride + t];

		for (int step = 0; step < 6 && !current.empty() && !abort(); ++step) {
			std::vector<Hyp> nextSameFrame;
			for (const auto &hyp : current) {
				if (abort()) return;
				int32_t tok = hyp.lastToken;
				Ort::Value args[] = {tensor(frame, 1024, {1, 1024, 1}), tensor(&tok, 1, {1, 1}), tensor(&length, 1, {1}),
														 tensor(const_cast<float *>(hyp.h.data()), 1280, {2, 1, 640}),
														 tensor(const_cast<float *>(hyp.c.data()), 1280, {2, 1, 640})};
				auto result = decoder.Run(options, inputs, args, 5, outputs, 3);
				const auto logits = result[0].GetTensorTypeAndShapeInfo();
				if (logits.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || logits.GetElementCount() != blank + 1 + 5)
					throw std::runtime_error("Expected 8193 token and 5 duration logits");
				const auto *scores = result[0].template GetTensorData<float>();
				const auto *durations = scores + blank + 1;
				const auto flp = factorLogits(scores, blank, activeFilter ? filter : nullptr);

				const int bestDur = static_cast<int>(std::max_element(durations, durations + 5) - durations);
				const int bestNonZeroDur = static_cast<int>(std::max_element(durations + 1, durations + 5) - durations);
				const int blankAdv = bestDur == 0 ? 1 : bestDur;
				{
					Hyp nh = hyp;
					nh.score += flp.blankLp;
					if (t + blankAdv >= frames) finished.push_back(std::move(nh));
					else buckets[t + blankAdv].push_back(std::move(nh));
				}

				if (flp.blankLp > -0.05f) continue; // High-confidence silence frame.

				const bool allowHint = activeHints && flp.blankLp < -0.15f;
				std::array<std::pair<float, int>, 6> top;
				top.fill({-std::numeric_limits<float>::infinity(), -1});
				for (int i = 0; i < blank; ++i) {
					float lp;
					if (activeFilter) {
						const TokKind k = filter->kind[i];
						if (k == TokKind::Special || k == TokKind::BlockedLetter) continue;
						lp = k == TokKind::AllowedLetter ? flp.letterOffset + scores[i] + filter->bias[i] : scores[i] - flp.logZAll;
					} else {
						if (isSpecialPiece(i, pieces[i])) continue;
						lp = scores[i] - flp.logZAll;
					}
					float hBonus = 0.0f;
					if (allowHint) {
						if (hints->nodes[hyp.trieState].find(i) >= 0) hBonus = hintBoost;
						else if (hyp.trieState != 0)
							hBonus = hints->nodes[0].find(i) >= 0 ? hintBoost - hyp.pendingHintBoost : -hyp.pendingHintBoost;
					}
					const float v = lp + hBonus;
					if (v > top.back().first) {
						top.back() = {v, i};
						for (size_t k = top.size() - 1; k > 0 && top[k].first > top[k - 1].first; --k)
							std::swap(top[k], top[k - 1]);
					}
				}

				const auto *outH = result[1].template GetTensorData<float>();
				const auto *outC = result[2].template GetTensorData<float>();
				const int adv = bestDur == 0 && step == 5 ? bestNonZeroDur : bestDur;
				for (auto [v, id] : top) {
					if (id < 0 || v < flp.blankLp - 5.0f) continue;
					int nextTrie = 0;
					float nextPending = 0.0f;
					if (allowHint) {
						if (int nxt = hints->nodes[hyp.trieState].find(id); nxt >= 0) {
							nextTrie = nxt;
							nextPending = hints->nodes[nxt].terminal ? 0.0f : hyp.pendingHintBoost + hintBoost;
						} else if (int nxt0 = hints->nodes[0].find(id); nxt0 >= 0) {
							nextTrie = nxt0;
							nextPending = hints->nodes[nxt0].terminal ? 0.0f : hintBoost;
						}
					}
					Hyp nh;
					nh.score = hyp.score + v;
					nh.lastToken = id;
					nh.tokens = hyp.tokens;
					nh.tokens.push_back({id, static_cast<size_t>(t), static_cast<size_t>(adv)});
					std::memcpy(nh.h.data(), outH, sizeof(nh.h));
					std::memcpy(nh.c.data(), outC, sizeof(nh.c));
					nh.trieState = nextTrie;
					nh.pendingHintBoost = nextPending;
					if (adv == 0) nextSameFrame.push_back(std::move(nh));
					else if (t + adv >= frames) finished.push_back(std::move(nh));
					else buckets[t + adv].push_back(std::move(nh));
				}
			}
			if (static_cast<int>(nextSameFrame.size()) > beamSize) {
				std::partial_sort(nextSameFrame.begin(), nextSameFrame.begin() + beamSize, nextSameFrame.end(),
													[](const Hyp &a, const Hyp &b) { return a.score > b.score; });
				nextSameFrame.resize(beamSize);
			}
			current = std::move(nextSameFrame);
		}
	}

	if (abort() || finished.empty()) return;
	for (auto &h : finished) h.score -= h.pendingHintBoost;
	std::sort(finished.begin(), finished.end(), [](const Hyp &a, const Hyp &b) { return a.score > b.score; });

	size_t bestIdx = 0;
	if (activeFilter && finished.size() > 1 && !finished[0].tokens.empty()) {
		const float bestScore = finished[0].score;
		float bestCombined = -std::numeric_limits<float>::infinity();
		const size_t limit = std::min<size_t>(finished.size(), beamSize);
		for (size_t i = 0; i < limit; ++i) {
			if (finished[i].tokens.empty() || bestScore - finished[i].score > 4.0f) continue;
			std::string txt;
			for (const auto &tok : finished[i].tokens) {
				std::string_view p = pieces[tok.token];
				if (p.starts_with("▁")) {
					if (!txt.empty()) txt.push_back(' ');
					p.remove_prefix(3);
				}
				txt.append(p);
			}
			const auto det = EuroLangId::detect(txt);
			float langBonus = 0.0f;
			if (det.margin >= 15 && !det.lang.empty()) langBonus = det.lang == filter->lang ? 1.5f : -1.5f;
			if (const float combined = finished[i].score + langBonus; combined > bestCombined) {
				bestCombined = combined;
				bestIdx = i;
			}
		}
	}
	for (const auto &tok : finished[bestIdx].tokens) emit(tok.token, tok.frame, tok.duration);
}
} // namespace parakeet
