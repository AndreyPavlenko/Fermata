# Piper's phonemizer, static in Fermata. Only the library: :depends:espeakData
# compiles the data of the same revision on the host. Expects DEPS_SRC from
# whisper.cmake. Overrides whisper.cmake's cached ON; its old
# cmake_minimum_required must honor that.
set(BUILD_SHARED_LIBS OFF)
set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
foreach(
  _opt
  USE_ASYNC
  USE_MBROLA
  USE_LIBSONIC
  USE_LIBPCAUDIO
  USE_KLATT
  USE_SPEECHPLAYER
  COMPILE_INTONATIONS
  ENABLE_TESTS
  ESPEAK_BUILD_MANPAGES)
  set(${_opt}
      OFF
      CACHE BOOL "" FORCE)
endforeach()
get_directory_property(_opts COMPILE_OPTIONS)
if(NOT MSVC)
  # strtok in voices.c.
  add_compile_options(-Wno-deprecated-declarations)
endif()
add_subdirectory(${DEPS_SRC}/espeak-ng ${CMAKE_BINARY_DIR}/espeak-ng
                 EXCLUDE_FROM_ALL)
set_directory_properties(PROPERTIES COMPILE_OPTIONS "${_opts}")
unset(BUILD_SHARED_LIBS)
