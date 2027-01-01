#pragma once

#include <shared_mutex>
#include <utility>

#include "ggml-backend.h"

// The backend registry has no lock and loading a backend mutates it, while
// model loading and the first whisper_full with VAD read it on other threads.
extern std::shared_mutex backendMutex;

/** Inference thread count, FERMATA_WHISPER_THREADS overrides. */
int workerThreads();

/** Loads the CPU backends once, and the GPU one once when requested; locks backendMutex itself. */
void loadBackends(bool gpu);

/**
 * Under a shared backendMutex lock: the best GPU and its index among GPU and IGPU devices, as whisper's gpu_device
 * counts; {0, nullptr} if GGML_VK_VISIBLE_DEVICES selects; {-1, nullptr} if there is none.
 */
std::pair<int, ggml_backend_dev_t> selectGpu();
