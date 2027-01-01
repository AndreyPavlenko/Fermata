# Piper TTS: libpiper of piper1-gpl, static in Fermata. Not its CMakeLists: it
# builds a shared library and downloads espeak-ng and onnxruntime at configure
# time. Expects DEPS_SRC from whisper.cmake and the shared onnxruntime target.
include(${CMAKE_CURRENT_LIST_DIR}/espeak-ng.cmake)

set(_piper "${DEPS_SRC}/piper1-gpl/libpiper")
# The Chinese phonemizer needs no extra libraries, and piper.cpp references it.
add_library(piper STATIC ${_piper}/src/piper.cpp
                         ${_piper}/src/chinese_phonemizer.cpp)
# SYSTEM: the bundled json.hpp warns.
target_include_directories(piper SYSTEM PUBLIC ${_piper}/include)
# Static: Windows must not dllimport the piper API. Empty like piper.cpp's own
# define, which would otherwise warn on redefinition.
target_compile_definitions(piper PUBLIC BUILDING_LIBPIPER=)
if(MSVC)
  # UTF-8 string literals in the sources.
  target_compile_options(piper PRIVATE /utf-8)
endif()
target_link_libraries(piper PRIVATE espeak-ng onnxruntime)
