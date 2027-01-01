# Prebuilt onnxruntime for Piper and Parakeet, extracted by :depends:onnxruntime
# (desktop) and :depends:onnxruntimeAndroid. Sets ONNXRUNTIME_LIB and, for
# packaging, its runtime file name ONNXRUNTIME_NAME.
if(TARGET onnxruntime)
  return()
endif()

set(_ort "${CMAKE_CURRENT_LIST_DIR}/../depends/install/onnxruntime")
if(ANDROID)
  set(_ort "${_ort}/android")
  set(ONNXRUNTIME_NAME libonnxruntime.so)
  set(ONNXRUNTIME_LIB "${_ort}/jni/${ANDROID_ABI}/${ONNXRUNTIME_NAME}")
elseif(WIN32)
  set(_ort "${_ort}/windows-x64")
  set(ONNXRUNTIME_NAME onnxruntime.dll)
  set(ONNXRUNTIME_LIB "${_ort}/lib/${ONNXRUNTIME_NAME}")
else()
  set(_ort "${_ort}/linux-x64")
  # The soname, packaged under this name.
  set(ONNXRUNTIME_NAME libonnxruntime.so.1)
  file(REAL_PATH "${_ort}/lib/${ONNXRUNTIME_NAME}" ONNXRUNTIME_LIB)
endif()
if(NOT EXISTS "${ONNXRUNTIME_LIB}")
  message(FATAL_ERROR "onnxruntime not found: ${ONNXRUNTIME_LIB}")
endif()

add_library(onnxruntime SHARED IMPORTED)
set_target_properties(
  onnxruntime PROPERTIES IMPORTED_LOCATION "${ONNXRUNTIME_LIB}"
                         INTERFACE_INCLUDE_DIRECTORIES "${_ort}/include")
if(WIN32)
  set_target_properties(onnxruntime PROPERTIES IMPORTED_IMPLIB
                                               "${_ort}/lib/onnxruntime.lib")
endif()
