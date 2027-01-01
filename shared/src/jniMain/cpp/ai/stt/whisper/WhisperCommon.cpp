#include "WhisperCommon.h"
#include <algorithm>
#include <cctype>
#include <iterator>
#include <mutex>
#include <stdexcept>

#include "ai/GgmlBackends.h"
#include "base/Log.h"

namespace {
// ISO 639-2 and other aliases; sorted by key.
constexpr std::pair<std::string_view, std::string_view> aliases[] = {
		{"afr", "af"}, {"alb", "sq"}, {"amh", "am"}, {"ara", "ar"}, {"arm", "hy"}, {"asm", "as"}, {"aze", "az"},
		{"bak", "ba"}, {"baq", "eu"}, {"bel", "be"}, {"ben", "bn"}, {"bod", "bo"}, {"bos", "bs"}, {"bre", "br"},
		{"bul", "bg"}, {"bur", "my"}, {"cat", "ca"}, {"ces", "cs"}, {"chi", "zh"}, {"cym", "cy"}, {"cze", "cs"},
		{"dan", "da"}, {"deu", "de"}, {"dut", "nl"}, {"ell", "el"}, {"eng", "en"}, {"est", "et"}, {"eus", "eu"},
		{"fao", "fo"}, {"fas", "fa"}, {"fin", "fi"}, {"fra", "fr"}, {"fre", "fr"}, {"geo", "ka"}, {"ger", "de"},
		{"glg", "gl"}, {"gre", "el"}, {"guj", "gu"}, {"hat", "ht"}, {"hau", "ha"}, {"heb", "he"}, {"hin", "hi"},
		{"hrv", "hr"}, {"hun", "hu"}, {"hye", "hy"}, {"ice", "is"}, {"ind", "id"}, {"isl", "is"}, {"ita", "it"},
		{"jpn", "ja"}, {"kan", "kn"}, {"kat", "ka"}, {"kaz", "kk"}, {"khm", "km"}, {"kor", "ko"}, {"lao", "lo"},
		{"lat", "la"}, {"lav", "lv"}, {"lin", "ln"}, {"lit", "lt"}, {"ltz", "lb"}, {"mac", "mk"}, {"mal", "ml"},
		{"mao", "mi"}, {"mar", "mr"}, {"may", "ms"}, {"mkd", "mk"}, {"mlg", "mg"}, {"mlt", "mt"}, {"mon", "mn"},
		{"mri", "mi"}, {"msa", "ms"}, {"mya", "my"}, {"nep", "ne"}, {"nld", "nl"}, {"nno", "nn"}, {"nor", "no"},
		{"oci", "oc"}, {"pan", "pa"}, {"per", "fa"}, {"pol", "pl"}, {"por", "pt"}, {"pus", "ps"}, {"ron", "ro"},
		{"rum", "ro"}, {"rus", "ru"}, {"san", "sa"}, {"sin", "si"}, {"slk", "sk"}, {"slo", "sk"}, {"slv", "sl"},
		{"sna", "sn"}, {"snd", "sd"}, {"som", "so"}, {"spa", "es"}, {"sqi", "sq"}, {"srp", "sr"}, {"sun", "su"},
		{"swa", "sw"}, {"swe", "sv"}, {"tam", "ta"}, {"tat", "tt"}, {"tel", "te"}, {"tgk", "tg"}, {"tgl", "tl"},
		{"tha", "th"}, {"tib", "bo"}, {"tuk", "tk"}, {"tur", "tr"}, {"ukr", "uk"}, {"urd", "ur"}, {"uzb", "uz"},
		{"vie", "vi"}, {"wel", "cy"}, {"yid", "yi"}, {"yor", "yo"}, {"zho", "zh"}};
} // namespace

whisper_vad_context *loadVadContext(const char *path) {
	if (!path || !*path) return nullptr;
	loadBackends(false);
	std::shared_lock lock(backendMutex);
	if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) throw std::runtime_error("No usable ggml CPU backend");
	auto params = whisper_vad_default_context_params();
	params.n_threads = 1;
	return whisper_vad_init_from_file_with_params(path, params);
}

void logVadCpuLimitation() {
	static std::once_flag once;
	std::call_once(once, [] {
		LOG_I("VAD (silero) runs on CPU; GPU VAD is disabled upstream; main "
					"model unaffected");
	});
}

const std::vector<std::string> &whisperLanguages() {
	static const auto langs = [] {
		std::vector<std::string> v;
		for (int i = 0, n = whisper_lang_max_id(); i <= n; ++i)
			if (const char *l = whisper_lang_str(i)) v.emplace_back(l);
		std::sort(v.begin(), v.end());
		v.insert(v.begin(), "auto");
		return v;
	}();
	return langs;
}

std::string_view iso639Alias(std::string_view code) {
	const auto it = std::lower_bound(std::begin(aliases), std::end(aliases), code,
																	 [](const auto &entry, const auto &key) { return entry.first < key; });
	return it != std::end(aliases) && it->first == code ? it->second : "";
}

std::string toWhisperLang(std::string_view tag) {
	tag = tag.substr(0, tag.find_first_of("-_"));
	std::string code(tag);
	std::transform(code.begin(), code.end(), code.begin(),
								 [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
	if (const auto mapped = iso639Alias(code); !mapped.empty()) return std::string(mapped);
	const auto &langs = whisperLanguages();
	return std::binary_search(langs.begin() + 1, langs.end(), code) || code == "auto" ? code : "";
}

std::pair<whisper_context *, bool> loadWhisperContext(const char *modelPath, bool useGPU) {
	if (!modelPath) throw std::runtime_error("Missing whisper model path");
	loadBackends(useGPU);
	std::shared_lock lock(backendMutex);
	// whisper_init would assert without a CPU device.
	if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) throw std::runtime_error("No usable ggml CPU backend");
	whisper_context_params params = whisper_context_default_params();
	params.use_gpu = false;
	if (useGPU) {
		const auto [device, selected] = selectGpu();
		params.use_gpu = device >= 0;
		if (selected) params.gpu_device = device;
	}
	auto ctx = whisper_init_from_file_with_params(modelPath, params);
	if (!ctx && params.use_gpu) {
		LOG_W("whisper GPU init failed; retrying on CPU");
		params.use_gpu = false;
		ctx = whisper_init_from_file_with_params(modelPath, params);
	}
	if (!ctx) throw std::runtime_error("Failed to load whisper model");
	return {ctx, params.use_gpu};
}

whisper_full_params baseWhisperParams() {
	whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
	params.n_threads = workerThreads();
	params.print_progress = false;
	params.print_timestamps = false;
	return params;
}

// shortcut: multiple of 256 because flash_attn decoder reads GGML_PAD(n_ctx, 256)
// frames and unaligned values expose stale K/V. 1500 pads to 1536, so a jump to the
// cap can expose 36 stale frames (window > ~25 s only). Upgrade: bound window at 1280.
int scaledAudioCtx(int samples) { return std::min(1500, (samples / 320 + 64 + 255) & ~255); }
