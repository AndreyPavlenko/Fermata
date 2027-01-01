# Subtitle translation: CTranslate2 (ruy GEMM, no OpenMP) and SentencePiece,
# linked statically into Fermata, so nothing new has to be packaged. Their
# submodules come from depends/deps.txt; patches/CTranslate2 makes it use them.
# Expects DEPS_SRC from whisper.cmake.
set(BUILD_SHARED_LIBS OFF)
set(BUILD_TESTING OFF)
# Subprojects with an old cmake_minimum_required must honor the variables above;
# CMake 4+ rejects < 3.5 (clog, cpu_features).
set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
set(CMAKE_POLICY_VERSION_MINIMUM 3.5)
get_directory_property(_opts COMPILE_OPTIONS)
# Like ggml: an unoptimized translator would always lag behind playback.
if(NOT MSVC)
  add_compile_options($<$<NOT:$<CONFIG:Release>>:-O3>)
  # Vendored code, only for the subprojects below.
  add_compile_options(
    -Wno-deprecated-literal-operator
    -Wno-unused-parameter
    -Wno-unused-variable
    -Wno-unused-const-variable
    -Wno-inconsistent-missing-override
    -Wno-sign-compare
    -Wno-reorder-ctor
    -Wno-deprecated-declarations)
endif()

set(CPUINFO_LIBRARY_TYPE
    static
    CACHE STRING "" FORCE)
foreach(_opt
        CPUINFO_BUILD_TOOLS CPUINFO_BUILD_UNIT_TESTS CPUINFO_BUILD_MOCK_TESTS
        CPUINFO_BUILD_BENCHMARKS CPUINFO_BUILD_PKG_CONFIG)
  set(${_opt}
      OFF
      CACHE BOOL "" FORCE)
endforeach()
add_subdirectory(${DEPS_SRC}/cpuinfo ${CMAKE_BINARY_DIR}/cpuinfo
                 EXCLUDE_FROM_ALL)
set(RUY_MINIMAL_BUILD
    ON
    CACHE BOOL "" FORCE)
add_subdirectory(${DEPS_SRC}/ruy ${CMAKE_BINARY_DIR}/ruy EXCLUDE_FROM_ALL)
add_subdirectory(${DEPS_SRC}/spdlog ${CMAKE_BINARY_DIR}/spdlog EXCLUDE_FROM_ALL)
if(CMAKE_SYSTEM_PROCESSOR MATCHES "(x86_64)|(amd64)|(AMD64)")
  add_subdirectory(${DEPS_SRC}/cpu_features ${CMAKE_BINARY_DIR}/cpu_features
                   EXCLUDE_FROM_ALL)
endif()

set(WITH_MKL
    OFF
    CACHE BOOL "" FORCE)
set(WITH_RUY
    ON
    CACHE BOOL "" FORCE)
set(OPENMP_RUNTIME
    NONE
    CACHE STRING "" FORCE)
set(BUILD_CLI
    OFF
    CACHE BOOL "" FORCE)
add_subdirectory(${DEPS_SRC}/CTranslate2 ${CMAKE_BINARY_DIR}/ctranslate2
                 EXCLUDE_FROM_ALL)
# CTranslate2 unsets CMAKE_POSITION_INDEPENDENT_CODE and forces /MT on static
# Windows builds.
set_target_properties(
  ctranslate2
  PROPERTIES POSITION_INDEPENDENT_CODE ON
             MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>DLL")
# Its bundled headers (half, json) must not warn in consumers. SYSTEM property
# needs CMake 3.25.
get_target_property(_inc ctranslate2 INTERFACE_INCLUDE_DIRECTORIES)
set_property(
  TARGET ctranslate2
  APPEND
  PROPERTY INTERFACE_SYSTEM_INCLUDE_DIRECTORIES ${_inc})

set(SPM_ENABLE_SHARED
    OFF
    CACHE BOOL "" FORCE)
set(SPM_ENABLE_TCMALLOC
    OFF
    CACHE BOOL "" FORCE)
add_subdirectory(${DEPS_SRC}/sentencepiece ${CMAKE_BINARY_DIR}/sentencepiece
                 EXCLUDE_FROM_ALL)
target_include_directories(sentencepiece-static
                           INTERFACE ${DEPS_SRC}/sentencepiece/src)
if(ANDROID)
  # Its logging; the Android Gradle plugin also links its tools.
  target_link_libraries(sentencepiece-static INTERFACE log)
endif()

set_directory_properties(PROPERTIES COMPILE_OPTIONS "${_opts}")
unset(BUILD_SHARED_LIBS)
unset(BUILD_TESTING)
unset(CMAKE_POLICY_VERSION_MINIMUM)
