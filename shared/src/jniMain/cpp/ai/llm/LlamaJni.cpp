#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <optional>
#include <random>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

#include <jni.h>

#include "LlamaModel.h"
#include "base/JniUtils.h"
#include "base/Log.h"
#include "sampling.h"

namespace {
// Tail length of an incomplete UTF-8 sequence.
size_t utf8Tail(const std::string &s) {
	for (size_t i = 1, n = std::min<size_t>(4, s.size()); i <= n; ++i) {
		const auto c = static_cast<unsigned char>(s[s.size() - i]);
		if ((c & 0xC0) == 0x80) continue;
		const size_t len = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
		return len > i ? i : 0;
	}
	return 0;
}

std::string toolCallId() {
	static constexpr char chars[] = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
	thread_local std::mt19937 rng{std::random_device{}()};
	std::uniform_int_distribution<size_t> pick(0, sizeof(chars) - 2);
	std::string id = "call_";
	for (int i = 0; i < 24; ++i) id += chars[pick(rng)];
	return id;
}

struct LlamaSession : LlamaModel {
	struct Checkpoint {
		size_t n;
		common_state_data data;
	};

	// Memory that cannot drop a sequence tail (recurrent, hybrid, SWA) resumes from a checkpoint instead.
	bool partial = false;
	std::vector<llama_token> cached;		 // In memory, in order.
	std::vector<Checkpoint> checkpoints; // Ascending n.

	std::thread worker;
	std::atomic_bool stop = false;
	std::mutex lock;
	std::condition_variable cond;
	std::deque<std::string> events;

	LlamaSession(const std::string &path, bool useGpu, int nCtx) : LlamaModel(path, useGpu, nCtx) {
		partial = llama_model_is_recurrent(model) || llama_model_is_hybrid(model) || llama_model_n_swa(model) > 0;
	}

	~LlamaSession() { finish(); }

	void publish(std::string event) {
		{
			std::lock_guard l(lock);
			if (event[0] == 'D' && !events.empty() && events.back()[0] == 'D') events.back().append(event, 1);
			else events.push_back(std::move(event));
		}
		cond.notify_one();
	}

	std::optional<std::string> poll(int timeoutMs) {
		std::unique_lock l(lock);
		if (!cond.wait_for(l, std::chrono::milliseconds(timeoutMs), [this] { return !events.empty(); })) return {};
		auto e = std::move(events.front());
		events.pop_front();
		return e;
	}

	void finish() {
		stop = true;
		if (worker.joinable()) worker.join();
	}

	void start(std::string msgs, std::string tools, float temp, int maxTokens, bool thinking) {
		finish();
		{
			std::lock_guard l(lock);
			events.clear();
		}
		stop = false;
		worker = std::thread([=, this, msgs = std::move(msgs), tools = std::move(tools)] {
			try {
				run(msgs, tools, temp, maxTokens, thinking);
			} catch (const std::exception &e) {
				LOG_E("llama: %s", e.what());
				publish(std::string("E") + e.what());
			}
		});
	}

	// Keeps the longest cached prefix of prompt that memory can resume from, leaving at least one token to evaluate.
	size_t reuse(const std::vector<llama_token> &prompt) {
		size_t n = std::mismatch(cached.begin(), cached.end(), prompt.begin(), prompt.end()).first - cached.begin();
		n = std::min(n, prompt.size() - 1);
		if (n < cached.size()) {
			auto mem = llama_get_memory(ctx);
			const int swa = llama_model_n_swa(model);
			// SWA drops a tail fine but may have evicted the window before n.
			if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n), -1) ||
					(swa > 0 && llama_memory_seq_pos_min(mem, 0) > std::max(0, static_cast<int>(n) - swa))) {
				const auto it = std::find_if(checkpoints.rbegin(), checkpoints.rend(), [n](auto &c) { return c.n <= n; });
				if (it != checkpoints.rend() &&
						llama_state_seq_set_data_ext(ctx, it->data.data(), it->data.size(), 0,
																				 LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY) &&
						llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(it->n), -1)) {
					n = it->n;
				} else {
					llama_memory_seq_rm(mem, 0, -1, -1);
					n = 0;
				}
			}
			cached.resize(n);
		}
		std::erase_if(checkpoints, [n](auto &c) { return c.n > n; });
		return n;
	}

	void checkpoint() {
		if (!partial || (!checkpoints.empty() && checkpoints.back().n == cached.size())) return;
		Checkpoint c{cached.size(), {}};
		c.data.resize(llama_state_seq_get_size_ext(ctx, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY));
		llama_state_seq_get_data_ext(ctx, c.data.data(), c.data.size(), 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
		if (checkpoints.size() == 3) checkpoints.erase(checkpoints.begin());
		checkpoints.push_back(std::move(c));
	}

	// False if stopped.
	bool eval(const std::vector<llama_token> &tokens, size_t from, size_t to) {
		for (const size_t step = llama_n_batch(ctx); from < to; from += step) {
			if (stop) return false;
			const auto n = std::min(step, to - from);
			if (llama_decode(ctx,
											 llama_batch_get_one(const_cast<llama_token *>(tokens.data() + from), static_cast<int32_t>(n))))
				throw std::runtime_error("llama_decode failed");
			cached.insert(cached.end(), tokens.data() + from, tokens.data() + from + n);
		}
		return true;
	}

	void run(const std::string &msgs, const std::string &tools, float temp, int maxTokens, bool thinking) {
		common_chat_templates_inputs in;
		in.messages = common_chat_msgs_parse_oaicompat(common_json::parse(msgs));
		in.tools = common_chat_tools_parse_oaicompat(common_json::parse(tools));
		in.parallel_tool_calls = true;
		in.reasoning_format = COMMON_REASONING_FORMAT_AUTO;
		in.enable_thinking = thinking;
		common_chat_session chat(tmpls.get(), vocab, in);
		const auto prompt = common_tokenize(vocab, chat.prompt().str(), true, true);
		const size_t nCtx = llama_n_ctx(ctx);
		if (prompt.size() + std::min(maxTokens, 256) > nCtx) {
			publish("C");
			return;
		}
		// A full context ends the reply as maxTokens does.
		const int limit = static_cast<int>(std::min<size_t>(maxTokens, nCtx - prompt.size()));

		common_params_sampling sp;
		sp.temp = temp;
		sp.top_k = 20;
		sp.top_p = 0.8f;
		sp.min_p = 0;
		chat.apply_sampling(sp);
		const std::unique_ptr<common_sampler, common_sampler_deleter> smpl(common_sampler_init(model, sp));
		if (!smpl) throw std::runtime_error("Failed to init sampler");

		// Next call's prompt usually repeats this one up to the generation prompt, so checkpoint there.
		const size_t from = reuse(prompt);
		const size_t gen = common_tokenize(vocab, chat.generation_prompt(), false, true).size();
		const size_t mark = prompt.size() > gen ? prompt.size() - gen : 0;
		if (mark > from) {
			if (!eval(prompt, from, mark)) return;
			checkpoint();
		}
		if (!eval(prompt, std::max(from, mark), prompt.size())) return;

		const auto &stops = chat.additional_stops();
		std::string text;					 // All generated.
		common_chat_input pending; // Generated, not fed to the parser yet.
		std::vector<std::string> ids;
		common_chat_msg prev = chat.msg();
		for (int i = 0; i < limit; ++i) {
			if (stop) return;
			llama_token tok = common_sampler_sample(smpl.get(), ctx, -1);
			common_sampler_accept(smpl.get(), tok, true);
			if (llama_vocab_is_eog(vocab, tok)) break;
			const auto piece = common_token_to_piece(ctx, tok, sp.preserved_tokens.count(tok) > 0);
			text += piece;
			pending.append(piece, tok);
			const auto hit = std::find_if(stops.begin(), stops.end(), [&](auto &s) {
				return text.find(s, text.size() > piece.size() + s.size() ? text.size() - piece.size() - s.size() : 0) !=
							 std::string::npos;
			});
			if (hit != stops.end()) {
				const size_t cut = text.size() - text.rfind(*hit);
				pending.truncate(pending.size() > cut ? pending.size() - cut : 0);
				break;
			}
			// Holds back what may become a stop string or completes a character.
			const bool hold = utf8Tail(text) || std::any_of(stops.begin(), stops.end(), [&](auto &s) {
													for (size_t k = std::min(s.size() - 1, text.size()); k > 0; --k)
														if (text.compare(text.size() - k, k, s, 0, k) == 0) return true;
													return false;
												});
			if (!hold) {
				auto msg = chat.feed(pending);
				pending = {};
				msg.set_tool_call_ids(ids, toolCallId);
				for (const auto &d : common_chat_msg_diff::compute_diffs(prev, msg))
					if (!d.content_delta.empty()) publish("D" + d.content_delta);
				prev = std::move(msg);
			}
			if (i + 1 < limit) {
				std::vector<llama_token> next{tok};
				if (!eval(next, 0, 1)) return;
			}
		}
		checkpoint();
		auto msg = chat.finish(pending);
		msg.set_tool_call_ids(ids, toolCallId);
		msg.reasoning_content.clear();
		publish("F" + msg.to_json_oaicompat().dump_safe());
	}
};

LlamaSession &session(jlong h) { return *reinterpret_cast<LlamaSession *>(h); }

using jni::guard;
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_addons_ai_LlamaNative_nativeCreate(JNIEnv *env, jobject,
																																													jstring modelPath,
																																													jboolean gpu, jint nCtx) {
	return guard(env,
							 [&] { return reinterpret_cast<jlong>(new LlamaSession(jni::toStdString(env, modelPath), gpu, nCtx)); });
}

extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_addons_ai_LlamaNative_nativeGpu(JNIEnv *, jobject, jlong h) {
	return session(h).gpu;
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_addons_ai_LlamaNative_nativeStart(JNIEnv *env, jobject, jlong h,
																																												jstring messages, jstring tools,
																																												jfloat temperature,
																																												jint maxTokens,
																																												jboolean thinking) {
	guard(env, [&] {
		session(h).start(jni::toStdString(env, messages), jni::toStdString(env, tools), temperature, maxTokens, thinking);
	});
}

extern "C" JNIEXPORT jstring JNICALL Java_me_aap_fermata_addons_ai_LlamaNative_nativePoll(JNIEnv *env, jobject, jlong h,
																																													jint timeoutMs) {
	return guard(env, [&]() -> jstring {
		const auto e = session(h).poll(timeoutMs);
		return e ? jni::toJString(env, *e) : nullptr;
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_addons_ai_LlamaNative_nativeStop(JNIEnv *env, jobject, jlong h) {
	guard(env, [&] { session(h).finish(); });
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_addons_ai_LlamaNative_nativeRelease(JNIEnv *, jobject, jlong h) {
	delete &session(h);
}
