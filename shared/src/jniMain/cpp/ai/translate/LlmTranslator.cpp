#include "LlmTranslator.h"

#include <algorithm>
#include <cctype>
#include <filesystem>
#include <map>
#include <mutex>
#include <system_error>

#include "ai/llm/LlamaModel.h"
#include "ai/stt/AsrModelPath.h"
#include "base/Log.h"
#include "whisper.h"

namespace {
constexpr int contextSize = 2048;
// Limits of a chunk (source tokens) and of the lines preceding it (tokens of both sides).
constexpr size_t maxLines = 8, maxTokens = 400;
constexpr size_t maxBefore = 6, maxBeforeTokens = 300;
// Upper bound for "\n{n}." along with the text the token ending the previous line had before its newline.
constexpr size_t numberTokens = 8;

struct Line {
	size_t index;
	std::string text;
	size_t limit; // of generated tokens
};

void check(const std::atomic_bool *stop) {
	if (stop && *stop) throw Cancelled();
}

std::unique_lock<std::timed_mutex> acquire(std::timed_mutex &mux, const std::atomic_bool *stop) {
	std::unique_lock lock(mux, std::defer_lock);
	while (!lock.try_lock_for(std::chrono::milliseconds(50))) check(stop);
	return lock;
}

/** English name of a language, empty if whisper does not know it. */
std::string language(const std::string &code) {
	const int id = whisper_lang_id(code.c_str());
	if (id < 0) return {};
	std::string name = whisper_lang_str_full(id);
	name[0] = static_cast<char>(std::toupper(static_cast<unsigned char>(name[0])));
	return name;
}

/** On one line, trimmed. */
std::string clean(std::string text) {
	std::replace_if(text.begin(), text.end(), [](char c) { return c == '\n' || c == '\r'; }, ' ');
	text.resize(whisper_text::trimEnd(text).size());
	return text.erase(0, text.find_first_not_of(" \t"));
}
} // namespace

struct LlmTranslator::Engine : LlamaModel {
	using LlamaModel::LlamaModel;
	std::timed_mutex next; // Held while waiting for mux, or a translator of many chunks would starve the others.
	std::timed_mutex mux;
};

LlmTranslator::LlmTranslator(std::string path, bool gpu, const std::atomic_bool *stop)
		: path(std::move(path)), gpu(gpu), stop(stop) {}

LlmTranslator::~LlmTranslator() = default;

std::vector<std::string> LlmTranslator::translate(const std::vector<std::string> &texts, const std::string &src,
																									const std::string &tgt, const std::vector<TranslatedLine> &before) {
	const auto from = language(src), to = language(tgt);
	if (from.empty() || to.empty()) return {};
	if (!engine) {
		std::error_code ec;
		if (!std::filesystem::exists(utf8Path(path), ec)) return {};
		static std::timed_mutex loading;
		static std::map<std::pair<std::string, bool>, std::weak_ptr<Engine>> engines;
		const auto lock = acquire(loading, stop);
		auto &shared = engines[{path, gpu}];
		engine = shared.lock();
		if (!engine) {
			LOG_I("Loading translation model %s", path.c_str());
			try {
				engine = std::make_shared<Engine>(path, gpu, contextSize, stop);
			} catch (const Cancelled &) {
				throw;
			} catch (const std::exception &e) {
				throw LoadFailed(e.what());
			}
			shared = engine;
		}
	}

	auto *ctx = engine->ctx;
	auto *vocab = engine->vocab;
	const auto tokenize = [vocab](const std::string &text) { return common_tokenize(vocab, text, false); };
	const auto decode = [&](llama_token *tokens, size_t n) {
		if (!llama_decode(ctx, llama_batch_get_one(tokens, static_cast<int32_t>(n)))) return;
		check(stop);
		throw std::runtime_error("llama_decode failed");
	};

	auto out = texts; // Blank and failed lines stay as they are.
	std::vector<TranslatedLine> context;
	// A failed line comes back as its source: as an example it would teach the model to copy.
	const auto remember = [&](std::string source, std::string translation) {
		if (!source.empty() && !translation.empty() && source != translation)
			context.emplace_back(std::move(source), std::move(translation));
	};
	for (const auto &[source, translation] : before) remember(clean(source), clean(translation));

	for (size_t i = 0; i < texts.size();) {
		std::vector<Line> chunk;
		size_t required = 0;
		for (size_t sum = 0; i < texts.size() && chunk.size() < maxLines; ++i) {
			auto text = clean(texts[i]);
			if (text.empty()) continue;
			const size_t n = tokenize(text).size();
			if (!chunk.empty() && sum + n > maxTokens) break;
			sum += n;
			chunk.push_back({i, std::move(text), 2 * n + 16});
			required += chunk.back().limit + numberTokens;
		}
		if (chunk.empty()) break;

		size_t first = context.size();
		for (size_t sum = 0; first > 0 && context.size() - first < maxBefore; --first) {
			const auto &[source, translation] = context[first - 1];
			sum += tokenize(source).size() + tokenize(translation).size();
			if (sum > maxBeforeTokens) break;
		}
		context.erase(context.begin(), context.begin() + static_cast<std::ptrdiff_t>(first));

		std::unique_lock<std::timed_mutex> lock;
		{
			const auto turn = acquire(engine->next, stop);
			lock = acquire(engine->mux, stop);
		}
		const auto render = [&] {
			common_chat_msg msg;
			msg.role = "user";
			msg.content.append("Translate these consecutive ")
					.append(from)
					.append(" movie subtitle lines into natural ")
					.append(to)
					.append(". Keep the numbering, one output line per input line. Output only the translation.\n");
			std::string prefill;
			size_t n = 0;
			for (const auto &[source, translation] : context) {
				const auto number = std::to_string(++n) + ". ";
				msg.content.append("\n").append(number).append(source);
				prefill.append(number).append(translation).append("\n");
			}
			prefill += std::to_string(n + 1) + '.';
			for (const auto &line : chunk) msg.content += '\n' + std::to_string(++n) + ". " + line.text;
			common_chat_templates_inputs in;
			in.messages.push_back(std::move(msg));
			in.enable_thinking = false;
			std::vector<llama_token> prompt;
			// Control tokens are parsed only in the text of the template.
			const auto append = [&](const std::string &text, bool control) {
				const auto tokens = common_tokenize(vocab, text, prompt.empty(), control);
				prompt.insert(prompt.end(), tokens.begin(), tokens.end());
			};
			const auto chat = common_chat_templates_apply(engine->tmpls.get(), in);
			for (const auto &part : chat.prompt.parts) append(part.text, !part.is_input);
			append(prefill, false);
			return prompt;
		};
		const auto fits = [&](const auto &prompt) { return prompt.size() + required <= llama_n_ctx(ctx); };
		auto prompt = render();
		if (!fits(prompt)) {
			context.clear();
			prompt = render();
			if (!fits(prompt)) continue;
		}

		auto reset = [](llama_context *c) { llama_set_abort_callback(c, nullptr, nullptr); };
		const std::unique_ptr<llama_context, decltype(reset)> abortable(stop ? ctx : nullptr);
		if (stop)
			llama_set_abort_callback(
					ctx, [](void *s) { return static_cast<const std::atomic_bool *>(s)->load(); },
					const_cast<std::atomic_bool *>(stop));
		size_t number = context.size() + 1;
		llama_memory_clear(llama_get_memory(ctx), false);
		decode(prompt.data(), prompt.size());
		for (auto &line : chunk) {
			std::string text, piece;
			bool done = false;
			for (size_t n = 0; n < line.limit && !done; ++n) {
				check(stop);
				const float *logits = llama_get_logits_ith(ctx, -1);
				auto token = static_cast<llama_token>(std::max_element(logits, logits + llama_vocab_n_tokens(vocab)) - logits);
				piece = llama_vocab_is_eog(vocab, token) ? "\n" : common_token_to_piece(vocab, token, false);
				if (const auto end = piece.find('\n'); end != std::string::npos) {
					piece.resize(end);
					done = true;
				} else {
					decode(&token, 1);
				}
				text += piece;
			}
			if (&line != &chunk.back()) {
				// The token with the newline is not decoded, so neither is the text it starts with.
				auto next = tokenize((done ? piece : "") + '\n' + std::to_string(++number) + '.');
				decode(next.data(), next.size());
			}
			if (!done) continue;
			if (text = clean(std::move(text)); !text.empty()) out[line.index] = text;
			remember(std::move(line.text), std::move(text));
		}
	}
	return out;
}
