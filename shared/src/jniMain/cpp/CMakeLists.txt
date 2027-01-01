set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/modules.cmake)

if(NOT FERMATA_VULKAN)
  set(GGML_VULKAN
      OFF
      CACHE BOOL "" FORCE)
elseif(NOT CMAKE_SYSTEM_NAME STREQUAL "Android")
  find_package(Vulkan)
  if(Vulkan_FOUND)
    set(GGML_VULKAN
        ON
        CACHE BOOL "" FORCE)
    message(STATUS "whisper.cpp: enabling GGML_VULKAN (${Vulkan_LIBRARY})")
  elseif(CMAKE_BUILD_TYPE STREQUAL "Release")
    message(
      FATAL_ERROR
        "Release builds must bundle the Vulkan backend: Vulkan headers not found"
    )
  else()
    set(GGML_VULKAN
        OFF
        CACHE BOOL "" FORCE)
    message(STATUS "whisper.cpp: Vulkan not found, using CPU backend")
  endif()
endif()

include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/llama.cmake)
include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/whisper.cmake)
include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/ctranslate2.cmake)
if(FERMATA_SMB)
  include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/libsmb2.cmake)
endif()
if(FERMATA_PIPER OR FERMATA_PARAKEET)
  include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/onnxruntime.cmake)
endif()
if(FERMATA_PIPER)
  include(${CMAKE_CURRENT_LIST_DIR}/../../../../cmake/piper.cmake)
endif()

add_library(
  ${PROJECT_NAME} SHARED
  ${SRC_DIR}/subtitles/BurnIn.cpp
  ${SRC_DIR}/cast/CastPipeline.cpp
  ${SRC_DIR}/media/Downloader.cpp
  ${SRC_DIR}/fs/Fs.cpp
  ${SRC_DIR}/ai/GgmlBackends.cpp
  ${SRC_DIR}/player/GsPlayer.cpp
  ${SRC_DIR}/fs/GstFs.cpp
  ${SRC_DIR}/base/Log.cpp
  ${SRC_DIR}/ai/llm/LlamaJni.cpp
  ${SRC_DIR}/ai/llm/LlamaModel.cpp
  ${SRC_DIR}/ai/translate/LlmTranslator.cpp
  ${SRC_DIR}/media/MetaRetriever.cpp
  ${SRC_DIR}/ai/translate/OpusMtTranslator.cpp
  ${SRC_DIR}/player/PlayerJni.cpp
  ${SRC_DIR}/base/Runtime.cpp
  $<$<BOOL:${FERMATA_SMB}>:${SRC_DIR}/fs/SmbFs.cpp>
  ${SRC_DIR}/ai/stt/SttJni.cpp
  ${SRC_DIR}/player/SubCombiner.cpp
  ${SRC_DIR}/subtitles/SubtitleOverlay.cpp
  ${SRC_DIR}/player/SurfaceBinding.cpp
  ${SRC_DIR}/ai/translate/Translator.cpp
  ${SRC_DIR}/ai/translate/TranslatorFactory.cpp
  ${SRC_DIR}/fs/VfsJni.cpp
  $<$<BOOL:${FERMATA_PARAKEET}>:${SRC_DIR}/ai/stt/parakeet/ParakeetModel.cpp>
  $<$<BOOL:${FERMATA_PARAKEET}>:${SRC_DIR}/ai/stt/parakeet/ParakeetRecognizer.cpp>
  $<$<BOOL:${FERMATA_PARAKEET}>:${SRC_DIR}/ai/stt/parakeet/ParakeetTranscriber.cpp>
  ${SRC_DIR}/ai/stt/SpeechRecognizer.cpp
  ${SRC_DIR}/ai/stt/TranscriberFactory.cpp
  ${SRC_DIR}/ai/stt/whisper/WhisperCommon.cpp
  ${SRC_DIR}/ai/stt/WhisperElement.cpp
  ${SRC_DIR}/ai/stt/whisper/WhisperRecognizer.cpp
  ${SRC_DIR}/ai/stt/whisper/WhisperTranscriber.cpp
  $<$<BOOL:${FERMATA_PIPER}>:${SRC_DIR}/ai/tts/PiperJni.cpp>)

target_include_directories(
  ${PROJECT_NAME} PRIVATE ${GST_INCLUDE_DIRS} ${GST_APP_INCLUDE_DIRS}
                          ${SRC_DIR})

target_compile_options(${PROJECT_NAME} PRIVATE ${GST_CFLAGS_OTHER})
target_compile_definitions(
  ${PROJECT_NAME} PRIVATE $<$<BOOL:${FERMATA_PARAKEET}>:FERMATA_PARAKEET>
                          $<$<BOOL:${FERMATA_SMB}>:FERMATA_SMB>)
target_link_libraries(
  ${PROJECT_NAME}
  ctranslate2
  sentencepiece-static
  llama-common
  $<$<BOOL:${FERMATA_SMB}>:smb2>
  $<$<OR:$<BOOL:${FERMATA_PIPER}>,$<BOOL:${FERMATA_PARAKEET}>>:onnxruntime>
  $<$<BOOL:${FERMATA_PIPER}>:piper>)

if(CMAKE_SYSTEM_NAME STREQUAL "Android")
  # Android supplies GStreamer, Whisper, and static plugins after this
  # subdirectory.
else()
  target_link_libraries(${PROJECT_NAME} PkgConfig::GST PkgConfig::GST_APP
                        whisper ${CMAKE_DL_LIBS})
  set_target_properties(${PROJECT_NAME} PROPERTIES INSTALL_RPATH "$ORIGIN"
                                                   BUILD_WITH_INSTALL_RPATH ON)
  if(NOT MSVC)
    target_link_options(${PROJECT_NAME} PRIVATE "-Wl,--disable-new-dtags")
  endif()
  install(TARGETS ${PROJECT_NAME} whisper ggml ggml-base
                  ${GGML_AVAILABLE_BACKENDS} DESTINATION ${DST_DIR})
  if(TARGET onnxruntime)
    install(
      FILES ${ONNXRUNTIME_LIB}
      DESTINATION ${DST_DIR}
      RENAME ${ONNXRUNTIME_NAME})
  endif()
endif()
