# Optional native modules, switched by Gradle's -Pdisable=<name>[,<name>].
include_guard(GLOBAL)
option(FERMATA_PIPER "Piper TTS" ON)
option(FERMATA_PARAKEET "Parakeet speech recognition" ON)
option(FERMATA_SMB "SMB file system" ON)
option(FERMATA_VULKAN "Vulkan backend of ggml" ON)
