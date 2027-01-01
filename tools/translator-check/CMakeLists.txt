cmake_minimum_required(VERSION 3.22)
project(translator-check C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(ROOT ${CMAKE_CURRENT_LIST_DIR}/../..)
set(SRC ${ROOT}/shared/src/jniMain/cpp)
# GgmlBackends.cpp loads the backends, built as dependencies of ggml, from the
# directory of the executable.
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)
find_package(Vulkan)
set(GGML_VULKAN
    ${Vulkan_FOUND}
    CACHE BOOL "" FORCE)
include(${ROOT}/cmake/llama.cmake)
include(${ROOT}/cmake/whisper.cmake)
include(${ROOT}/cmake/ctranslate2.cmake)
add_executable(
  translator-check
  main.cpp
  ${SRC}/ai/GgmlBackends.cpp
  ${SRC}/ai/llm/LlamaModel.cpp
  ${SRC}/ai/translate/LlmTranslator.cpp
  ${SRC}/ai/translate/OpusMtTranslator.cpp
  ${SRC}/ai/translate/Translator.cpp
  ${SRC}/ai/translate/TranslatorFactory.cpp)
target_include_directories(translator-check PRIVATE ${SRC})
target_link_libraries(translator-check ctranslate2 sentencepiece-static
                      llama-common whisper ${CMAKE_DL_LIBS})
