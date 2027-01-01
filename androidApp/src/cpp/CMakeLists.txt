cmake_minimum_required(VERSION 3.22)
set(CMAKE_ANDROID_STL_TYPE c++_static)
project(Fermata C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include(${CMAKE_CURRENT_LIST_DIR}/../../../cmake/modules.cmake)
if(FERMATA_VULKAN)
  # NDK ships Vulkan headers/libvulkan.so since API 24 (our minSdk 28) - same
  # GPU backend as desktop (shared/src/jniMain/cpp/CMakeLists.txt), no CUDA on
  # Android.
  set(GGML_VULKAN
      ON
      CACHE BOOL "" FORCE)
  # ggml-vulkan cross-compiles a host-side "vulkan-shaders-gen" tool via
  # ExternalProject_Add + its own auto-generated host-toolchain.cmake. That
  # generated toolchain sets a host C/C++ compiler but never CMAKE_MAKE_PROGRAM,
  # and (unlike the outer Android build) the Android SDK's bundled ninja isn't
  # on PATH for that nested `cmake -G Ninja` invocation, so configuring it fails
  # with "CMake was unable to find a build program corresponding to Ninja".
  # Supply our own host toolchain file (same shape as ggml's, see
  # ggml/src/ggml-vulkan/cmake/host-toolchain.cmake.in) that also pins
  # CMAKE_MAKE_PROGRAM to the same ninja binary the outer build already uses.
  find_program(
    _host_c_compiler
    NAMES gcc clang
    NO_CMAKE_FIND_ROOT_PATH)
  find_program(
    _host_cxx_compiler
    NAMES g++ clang++
    NO_CMAKE_FIND_ROOT_PATH)
  if(NOT _host_c_compiler
     OR NOT _host_cxx_compiler
     OR NOT CMAKE_MAKE_PROGRAM)
    message(
      FATAL_ERROR
        "Cannot set up host toolchain for ggml-vulkan's vulkan-shaders-gen: "
        "host_c=${_host_c_compiler} host_cxx=${_host_cxx_compiler} make_program=${CMAKE_MAKE_PROGRAM}"
    )
  endif()
  set(_vulkan_shaders_gen_toolchain
      "${CMAKE_BINARY_DIR}/vulkan-shaders-gen-host-toolchain.cmake")
  file(
    WRITE "${_vulkan_shaders_gen_toolchain}"
    "\
set(CMAKE_BUILD_TYPE Release)
set(CMAKE_C_FLAGS -O2)
set(CMAKE_CXX_FLAGS -O2)
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE NEVER)
set(CMAKE_C_COMPILER \"${_host_c_compiler}\")
set(CMAKE_CXX_COMPILER \"${_host_cxx_compiler}\")
set(CMAKE_MAKE_PROGRAM \"${CMAKE_MAKE_PROGRAM}\" CACHE FILEPATH \"\" FORCE)
")
  set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN
      "${_vulkan_shaders_gen_toolchain}"
      CACHE FILEPATH "" FORCE)

  # The NDK ships the Vulkan C headers/loader but not the C++ bindings
  # (vulkan.hpp) that ggml-vulkan.cpp includes; Vulkan-Hpp is fetched by
  # :depends.
  include_directories(${CMAKE_CURRENT_LIST_DIR}/../../../depends/src/Vulkan-Hpp)
endif()

# Static gst-full built by :depends:gstAndroid<Abi>; gst_init() registers its
# plugins and GIO modules.
if(ANDROID_ABI STREQUAL "arm64-v8a")
  set(GST_DIR "${GST_ROOT}/android-arm64")
elseif(ANDROID_ABI STREQUAL "x86_64")
  set(GST_DIR "${GST_ROOT}/android-x86_64")
else()
  message(FATAL_ERROR "Unsupported Android ABI: ${ANDROID_ABI}")
endif()
find_package(PkgConfig REQUIRED)
set(ENV{PKG_CONFIG_LIBDIR}
    "${GST_DIR}/lib/pkgconfig:${GST_DIR}/lib/gstreamer-1.0/pkgconfig")
# Re-run pkg-config whenever gst-full is rebuilt (e.g. after editing
# depends/gst-plugins.txt).
set_property(
  DIRECTORY
  APPEND
  PROPERTY CMAKE_CONFIGURE_DEPENDS
           "${GST_DIR}/lib/pkgconfig/gstreamer-full-1.0.pc")
unset(__pkg_config_checked_GST CACHE)
pkg_check_modules(
  GST
  REQUIRED
  gstreamer-full-1.0
  gstisobmff
  gsthlssink3
  dav1d
  pangocairo)

add_subdirectory(${SRC_DIR} ${CMAKE_CURRENT_BINARY_DIR}/jni)
target_sources(Fermata PRIVATE AndroidJni.cpp)

target_compile_definitions(Fermata PRIVATE ANDROID=1)

# The archives come in as -l flags, which ninja does not track: relink whenever
# gst-full is rebuilt.
set_property(
  TARGET Fermata
  APPEND
  PROPERTY LINK_DEPENDS "${GST_DIR}/.fermata-stamp")

# See fermata.ver: everything except JNI/androidmedia entry points resolves
# locally. Each Rust static plugin (dav1d, isobmff, hlssink3) embeds its own
# core/std copy; identical, first one wins.
target_link_options(
  Fermata PRIVATE
  "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/fermata.ver"
  "-Wl,--allow-multiple-definition")

target_link_libraries(
  Fermata
  android
  log
  EGL
  GLESv2
  OpenSLES
  -Wl,--start-group
  ${GST_STATIC_LDFLAGS}
  -Wl,--end-group
  whisper
  c++_static
  c++abi)
