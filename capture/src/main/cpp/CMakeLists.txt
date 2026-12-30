cmake_minimum_required(VERSION 3.22)
project(fdkeld CXX)

# Built by third_party/fdk-aac/build-android.sh; AGP only consumes the
# prebuilt .so files in capture/src/main/jniLibs/<abi>/.
set(FDK_SRC "" CACHE PATH "Path to the vendored fdk-aac source tree")
set(FDK_LIB "" CACHE FILEPATH "Path to the static libfdk-aac.a for this ABI")

if(NOT EXISTS "${FDK_SRC}/cpp/libAACenc/include/aacenc_lib.h")
  message(FATAL_ERROR "FDK_SRC does not point at fdk-aac (got '${FDK_SRC}')")
endif()
if(NOT EXISTS "${FDK_LIB}")
  message(FATAL_ERROR "FDK_LIB not found: '${FDK_LIB}'")
endif()

add_library(fdkeld SHARED
  fdk_eld_jni.cpp
  fdk_eld_encoder.cpp
)

target_include_directories(fdkeld PRIVATE
  "${FDK_SRC}/cpp/libAACenc/include"
  "${FDK_SRC}/cpp/libSYS/include"
)

target_compile_options(fdkeld PRIVATE
  -O2
  -fvisibility=hidden
  -ffunction-sections
  -fdata-sections
  -Wall
  -Wextra
  -Wno-unused-parameter
)

target_link_options(fdkeld PRIVATE
  -Wl,--gc-sections
  -Wl,--exclude-libs,ALL
  -Wl,--no-undefined
)

target_link_libraries(fdkeld PRIVATE "${FDK_LIB}")
if(ANDROID)
  target_link_libraries(fdkeld PRIVATE log)
endif()
