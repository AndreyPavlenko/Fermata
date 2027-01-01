# llama.cpp owns the process's single ggml (newest ops); whisper.cmake builds
# against it, so include this first.

# Backends are modules loaded at runtime, so a missing GPU or vendor library
# cannot stop the app from starting, and CPU features are picked per machine.
set(BUILD_SHARED_LIBS
    ON
    CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL
    ON
    CACHE BOOL "" FORCE)
set(GGML_NATIVE
    OFF
    CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS
    ON
    CACHE BOOL "" FORCE)
if(NOT ANDROID)
  # Each CPU variant would otherwise NEED libgomp, and CPU loading itself fails
  # without it.
  set(GGML_OPENMP
      OFF
      CACHE BOOL "" FORCE)
  if(APPLE)
    set(CMAKE_INSTALL_RPATH "@loader_path")
  else()
    set(CMAKE_INSTALL_RPATH "$ORIGIN")
  endif()
  set(CMAKE_BUILD_WITH_INSTALL_RPATH ON)
endif()
# ggml only appends to this list, so a reconfigure would keep targets that are
# gone.
unset(GGML_AVAILABLE_BACKENDS CACHE)
foreach(
  _opt
  LLAMA_BUILD_TESTS
  LLAMA_BUILD_TOOLS
  LLAMA_BUILD_EXAMPLES
  LLAMA_BUILD_SERVER
  LLAMA_BUILD_APP
  LLAMA_OPENSSL
  LLAMA_SUBPROCESS
  LLAMA_ALL_WARNINGS)
  set(${_opt}
      OFF
      CACHE BOOL "" FORCE)
endforeach()
set(LLAMA_BUILD_COMMON
    ON
    CACHE BOOL "" FORCE)

# Sources fetched by :depends:fetch (depends/deps.txt).
set(DEPS_SRC "${CMAKE_CURRENT_LIST_DIR}/../depends/src")
if(GGML_VULKAN)
  add_subdirectory(${DEPS_SRC}/SPIRV-Headers ${CMAKE_BINARY_DIR}/spirv-headers
                   EXCLUDE_FROM_ALL)
  set(SPIRV-Headers_DIR
      "${CMAKE_BINARY_DIR}/spirv-headers"
      CACHE PATH "" FORCE)
  file(
    WRITE "${SPIRV-Headers_DIR}/SPIRV-HeadersConfig.cmake"
    "if(NOT TARGET SPIRV-Headers::SPIRV-Headers)\n"
    "    add_library(SPIRV-Headers::SPIRV-Headers ALIAS SPIRV-Headers)\n"
    "endif()\n")
endif()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
# Unoptimized inference runs ~10x slower than real time: generated subtitles
# would always arrive too late, so keep every ggml target optimized outside
# Release too. Restored afterwards, this file is include()d by Fermata's
# directory.
get_directory_property(_opts COMPILE_OPTIONS)
if(NOT MSVC)
  add_compile_options($<$<NOT:$<CONFIG:Release>>:-O3>)
endif()
add_subdirectory(${DEPS_SRC}/llama.cpp/ggml ${CMAKE_BINARY_DIR}/ggml
                 EXCLUDE_FROM_ALL)
# Static llama and common: linked into Fermata, unused code (downloads, HTTP) is
# dropped.
set(BUILD_SHARED_LIBS OFF)
add_subdirectory(${DEPS_SRC}/llama.cpp ${CMAKE_BINARY_DIR}/llama.cpp
                 EXCLUDE_FROM_ALL)
set(BUILD_SHARED_LIBS ON)
set_directory_properties(PROPERTIES COMPILE_OPTIONS "${_opts}")
# Android only packages lib*.so, so a versioned soname would not resolve at
# runtime.
set_property(TARGET ggml ggml-base PROPERTY VERSION)
set_property(TARGET ggml ggml-base PROPERTY SOVERSION)
# Headers would land next to the libraries in DST_DIR.
set_property(TARGET ggml ggml-base PROPERTY PUBLIC_HEADER)
if(WIN32)
  # Mixed toolsets crash in a constexpr mutex constructor (whisper.cpp's fix).
  target_compile_definitions(ggml-base
                             PRIVATE _DISABLE_CONSTEXPR_MUTEX_CONSTRUCTOR)
endif()
if(TARGET ggml-vulkan)
  target_link_libraries(ggml-vulkan PRIVATE SPIRV-Headers::SPIRV-Headers)
  # Not libggml-*: registering Vulkan creates an instance, and the loader's scan
  # must not do that when the setting is off. GgmlBackends loads it explicitly.
  set_target_properties(ggml-vulkan PROPERTIES OUTPUT_NAME fermata-vulkan)
endif()
