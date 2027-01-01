cmake_minimum_required(VERSION 3.22)
project(Fermata C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(MSVC)
  add_compile_options($<$<COMPILE_LANGUAGE:CXX>:/Zc:__cplusplus>)
endif()

find_package(JNI REQUIRED COMPONENTS AWT)
find_package(PkgConfig REQUIRED)

pkg_check_modules(
  GST
  REQUIRED
  IMPORTED_TARGET
  gstreamer-1.0
  gstreamer-video-1.0
  gstreamer-audio-1.0
  gstreamer-gl-1.0
  pangocairo)
pkg_check_modules(GST_APP REQUIRED IMPORTED_TARGET gstreamer-app-1.0)
find_library(
  BUNDLED_CRYPTO
  NAMES crypto libcrypto
  PATHS ${GST_LIBRARY_DIRS}
  NO_DEFAULT_PATH REQUIRED)

add_subdirectory(${SRC_DIR} ${CMAKE_CURRENT_BINARY_DIR}/jni)
target_sources(${PROJECT_NAME} PRIVATE DesktopJni.cpp)

if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
  target_sources(${PROJECT_NAME} PRIVATE linux/LinuxJni.cpp)
  pkg_check_modules(DBUS REQUIRED dbus-1)
  target_include_directories(${PROJECT_NAME} PRIVATE ${DBUS_INCLUDE_DIRS})
  target_compile_definitions(${PROJECT_NAME} PRIVATE HAS_DBUS)
  target_link_libraries(${PROJECT_NAME} ${DBUS_LIBRARIES})
elseif(CMAKE_SYSTEM_NAME STREQUAL "Windows")
  target_sources(${PROJECT_NAME} PRIVATE win/WindowsJni.cpp
                                         win/WindowsTtsJni.cpp)
  target_link_libraries(
    ${PROJECT_NAME}
    kernel32
    user32
    gdi32
    advapi32
    ole32
    oleaut32
    windowsapp)
endif()

target_include_directories(${PROJECT_NAME} PRIVATE ${JNI_INCLUDE_DIRS})
target_link_libraries(${PROJECT_NAME} ${JNI_LIBRARIES} ${JAVA_AWT_LIBRARY}
                      ${BUNDLED_CRYPTO})
