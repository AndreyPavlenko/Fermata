#include "GgmlBackends.h"
#include <algorithm>
#include <climits>
#include <cstdlib>
#include <filesystem>
#include <mutex>
#include <thread>

#include "base/Log.h"

#ifdef _WIN32
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <dlfcn.h>
#endif

std::shared_mutex backendMutex;

int workerThreads() {
	if (const char *value = std::getenv("FERMATA_WHISPER_THREADS")) {
		char *end = nullptr;
		long threads = std::strtol(value, &end, 10);
		if (*value && end && !*end && threads > 0 && threads <= INT_MAX) return static_cast<int>(threads);
	}
	const int cores = static_cast<int>(std::thread::hardware_concurrency());
#ifdef __ANDROID__
	return std::clamp(cores * 3 / 4, 1, 8);
#else
	return std::clamp(cores / 2, 1, 8);
#endif
}

// Vulkan is separate because registering it creates an instance and enumerates
// devices, which must not happen while the setting is off.
void loadBackends(bool gpu) {
	static std::once_flag cpuOnce, gpuOnce;
	static const std::filesystem::path dir = []() -> std::filesystem::path {
#ifdef _WIN32
		HMODULE module = nullptr;
		std::wstring name(32768, L'\0');
		if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
														reinterpret_cast<LPCWSTR>(&workerThreads), &module))
			return {};
		name.resize(GetModuleFileNameW(module, name.data(), static_cast<DWORD>(name.size())));
		return std::filesystem::path(name).parent_path();
#else
		Dl_info info{};
		return dladdr(reinterpret_cast<void *>(&workerThreads), &info) && info.dli_fname
							 ? std::filesystem::path(info.dli_fname).parent_path()
							 : std::filesystem::path();
#endif
	}();
	// ggml decodes paths as UTF-8.
	const auto utf8 = [](const std::filesystem::path &path) {
		const auto text = path.u8string();
		return std::string(reinterpret_cast<const char *>(text.data()), text.size());
	};
	std::call_once(cpuOnce, [&] {
		std::unique_lock lock(backendMutex);
		ggml_backend_load_all_from_path(utf8(dir).c_str());
	});
	if (gpu)
		std::call_once(gpuOnce, [&] {
			std::unique_lock lock(backendMutex);
#ifdef _WIN32
			const auto module = dir / "fermata-vulkan.dll";
#else
			const auto module = dir / "libfermata-vulkan.so";
#endif
			if (!ggml_backend_load(utf8(module).c_str())) LOG_W("Vulkan backend unavailable");
		});
}

std::pair<int, ggml_backend_dev_t> selectGpu() {
	static std::once_flag once;
	std::call_once(once, [] {
		const size_t count = ggml_backend_dev_count();
		LOG_I("ggml devices: %zu", count);
		for (size_t i = 0; i < count; ++i) {
			ggml_backend_dev_t dev = ggml_backend_dev_get(i);
			ggml_backend_dev_props props{};
			ggml_backend_dev_get_props(dev, &props);
			ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
			LOG_I("ggml device[%zu]: name=%s description=%s type=%d free=%zu "
						"total=%zu backend=%s",
						i, ggml_backend_dev_name(dev), ggml_backend_dev_description(dev), static_cast<int>(props.type),
						props.memory_free, props.memory_total, reg ? ggml_backend_reg_name(reg) : "<none>");
		}
	});
	if (std::getenv("GGML_VK_VISIBLE_DEVICES")) {
		if (ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU) ||
				ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_IGPU)) {
			LOG_I("GPU device selection controlled by GGML_VK_VISIBLE_DEVICES");
			return {0, nullptr};
		}
		LOG_I("no ggml GPU devices found; using CPU");
		return {-1, nullptr};
	}
	std::pair<int, ggml_backend_dev_t> gpu{-1, nullptr}, igpu{-1, nullptr};
	size_t gpuTotal = 0, igpuTotal = 0;
	int index = 0;
	for (size_t i = 0, n = ggml_backend_dev_count(); i < n; ++i) {
		ggml_backend_dev_t dev = ggml_backend_dev_get(i);
		const auto type = ggml_backend_dev_type(dev);
		if (type != GGML_BACKEND_DEVICE_TYPE_GPU && type != GGML_BACKEND_DEVICE_TYPE_IGPU) continue;
		ggml_backend_dev_props props{};
		ggml_backend_dev_get_props(dev, &props);
		const bool discrete = type == GGML_BACKEND_DEVICE_TYPE_GPU;
		if (auto &best = discrete ? gpuTotal : igpuTotal; props.memory_total > best) {
			best = props.memory_total;
			(discrete ? gpu : igpu) = {index, dev};
		}
		++index;
	}
#ifdef __ANDROID__
	// Adreno reports as integrated, and CPU comparison is not settled there.
	const auto picked = gpu.first >= 0 ? gpu : igpu;
#else
	const auto picked = gpu;
#endif
	if (picked.first >= 0) {
		ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(picked.second);
		LOG_I("selected GPU device %d backend=%s", picked.first, reg ? ggml_backend_reg_name(reg) : "<none>");
	} else {
		LOG_I("no ggml GPU devices found; using CPU");
	}
	return picked;
}
