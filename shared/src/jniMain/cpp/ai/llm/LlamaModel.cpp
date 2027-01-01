#include "LlamaModel.h"

#include <mutex>
#include <stdexcept>

#include "ai/GgmlBackends.h"
#include "base/Log.h"

LlamaModel::LlamaModel(const std::string &path, bool useGpu, int nCtx, const std::atomic_bool *stop) : gpu(useGpu) {
	static std::once_flag init;
	std::call_once(init, llama_backend_init);
	loadBackends(gpu);
	std::shared_lock backends(backendMutex);
	if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) throw std::runtime_error("No usable ggml CPU backend");
	ggml_backend_dev_t devs[2] = {};
	if (gpu) {
		const auto [index, dev] = selectGpu();
		gpu = index >= 0;
		devs[0] = dev;
	}
	const auto load = [&] {
		auto mp = llama_model_default_params();
		// Null selects every device, as GGML_VK_VISIBLE_DEVICES limits them; empty is CPU only.
		mp.devices = gpu && !devs[0] ? nullptr : devs;
		mp.n_gpu_layers = gpu ? -1 : 0;
		if (stop) {
			mp.progress_callback = [](float, void *s) { return !*static_cast<const std::atomic_bool *>(s); };
			mp.progress_callback_user_data = const_cast<std::atomic_bool *>(stop);
		}
		modelPtr.reset(llama_model_load_from_file(path.c_str(), mp));
		if (stop && *stop) throw Cancelled();
		if (!modelPtr) return false;
		auto cp = llama_context_default_params();
		cp.n_ctx = nCtx;
		cp.n_threads = cp.n_threads_batch = workerThreads();
		cp.no_perf = true;
		ctxPtr.reset(llama_init_from_model(modelPtr.get(), cp));
		if (!ctxPtr) modelPtr.reset();
		return ctxPtr != nullptr;
	};
	if (!load() && gpu) {
		LOG_W("llama GPU init failed; retrying on CPU");
		gpu = false;
		devs[0] = nullptr;
		load();
	}
	if (!ctxPtr) throw std::runtime_error("Failed to load model " + path);
	model = modelPtr.get();
	ctx = ctxPtr.get();
	vocab = llama_model_get_vocab(model);
	tmpls = common_chat_templates_init(model, "");
}
