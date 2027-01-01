# Builds against the ggml added by llama.cmake.
set(WHISPER_BUILD_EXAMPLES
    OFF
    CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS
    OFF
    CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER
    OFF
    CACHE BOOL "" FORCE)
get_directory_property(_opts COMPILE_OPTIONS)
if(NOT MSVC)
  add_compile_options($<$<NOT:$<CONFIG:Release>>:-O3> -Wno-unused-variable)
endif()
add_subdirectory(${DEPS_SRC}/whisper.cpp ${CMAKE_BINARY_DIR}/whisper.cpp
                 EXCLUDE_FROM_ALL)
set_directory_properties(PROPERTIES COMPILE_OPTIONS "${_opts}")
set_property(TARGET whisper PROPERTY VERSION)
set_property(TARGET whisper PROPERTY SOVERSION)
set_property(TARGET whisper PROPERTY PUBLIC_HEADER)
