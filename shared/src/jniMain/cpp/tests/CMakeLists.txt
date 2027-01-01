# Standalone host unit tests for pure native logic: no GStreamer, JNI or ML
# dependencies. cmake -S shared/src/jniMain/cpp/tests -B <build> && cmake
# --build <build> && ctest --test-dir <build>
cmake_minimum_required(VERSION 3.22)
project(FermataNativeTests CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(Threads REQUIRED)
enable_testing()
set(src ${CMAKE_CURRENT_LIST_DIR}/..)

add_executable(
  fermata_unit_tests
  CueStoreTests.cpp
  EuroLangIdTests.cpp
  HlsMasterTests.cpp
  ParakeetLangTests.cpp
  PolicyTests.cpp
  RuntimeTests.cpp
  SubtitleTextTests.cpp
  SurfaceBindingTests.cpp
  TranslationQueueTests.cpp
  VideoScaleTests.cpp
  VttMergeTests.cpp
  ${src}/ai/translate/Translator.cpp)
target_include_directories(fermata_unit_tests PRIVATE ${src})
target_link_libraries(fermata_unit_tests PRIVATE Threads::Threads)
if(MSVC)
  target_compile_options(fermata_unit_tests PRIVATE /W4 /WX)
else()
  target_compile_options(fermata_unit_tests PRIVATE -Wall -Wextra -Werror)
endif()
add_test(NAME fermata_unit_tests COMMAND fermata_unit_tests)

# Player integration tests against the GStreamer build of depends/ (Linux),
# headless with fake sinks.
set(FERMATA_GST_PREFIX
    ""
    CACHE PATH "GStreamer prefix; default: the depends/install Linux build")
if(NOT FERMATA_GST_PREFIX)
  foreach(flavor debug/linux-x64 release/linux-x64)
    set(prefix
        ${CMAKE_CURRENT_LIST_DIR}/../../../../../depends/install/${flavor})
    if(EXISTS ${prefix}/lib/pkgconfig/gstreamer-1.0.pc)
      get_filename_component(FERMATA_GST_PREFIX ${prefix} ABSOLUTE)
      break()
    endif()
  endforeach()
endif()
if(NOT CMAKE_SYSTEM_NAME STREQUAL "Linux" OR NOT FERMATA_GST_PREFIX)
  message(
    STATUS
      "fermata_integration_tests skipped: no Linux GStreamer build in depends/install"
  )
  return()
endif()

find_package(PkgConfig REQUIRED)
set(ENV{PKG_CONFIG_PATH} ${FERMATA_GST_PREFIX}/lib/pkgconfig)
# Not FERMATA_GST: its FERMATA_GST_PREFIX result would replace the prefix above.
pkg_check_modules(
  GST
  REQUIRED
  IMPORTED_TARGET
  gstreamer-1.0
  gstreamer-video-1.0
  gstreamer-audio-1.0
  gstreamer-gl-1.0
  gstreamer-app-1.0
  pangocairo)
add_executable(
  fermata_integration_tests
  PlayerIntegrationTests.cpp
  ${src}/subtitles/BurnIn.cpp
  ${src}/cast/CastPipeline.cpp
  ${src}/player/GsPlayer.cpp
  ${src}/base/Runtime.cpp
  ${src}/player/SubCombiner.cpp
  ${src}/subtitles/SubtitleOverlay.cpp
  ${src}/player/SurfaceBinding.cpp
  ${src}/ai/stt/WhisperElement.cpp)
target_include_directories(fermata_integration_tests PRIVATE ${src})
target_compile_definitions(
  fermata_integration_tests
  PRIVATE FERMATA_GST_PLUGIN_DIR="${FERMATA_GST_PREFIX}/lib/gstreamer-1.0")
target_link_libraries(fermata_integration_tests PRIVATE PkgConfig::GST
                                                        Threads::Threads)
set_target_properties(fermata_integration_tests
                      PROPERTIES BUILD_RPATH ${FERMATA_GST_PREFIX}/lib)
# DT_RPATH, unlike RUNPATH, also resolves the prefix libraries' own
# dependencies.
target_link_options(fermata_integration_tests PRIVATE "-Wl,--disable-new-dtags")
add_test(NAME fermata_integration_tests COMMAND fermata_integration_tests)
set_tests_properties(fermata_integration_tests PROPERTIES TIMEOUT 300)
