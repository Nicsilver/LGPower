#!/usr/bin/env bash
# Builds the bundled software AAC-ELD encoder (libfdkeld.so) for Android.
#
#   third_party/fdk-aac/build-android.sh [arm64-v8a] [armeabi-v7a]
#
# Requirements:
#   - Android NDK r28 (default /opt/android-sdk/ndk/28.2.13676358)
#   - CMake >= 3.22 (default /opt/android-sdk/cmake/3.31.6/bin/cmake; host cmake works too)
#
# Outputs (checked in so Gradle/AGP does not need the NDK):
#   capture/src/main/jniLibs/<abi>/libfdkeld.so
#
# The FDK-AAC source is the vendored mstorsjo/fdk-aac snapshot in this
# directory (see README.lgpower.md); only the encoder static library
# (libfdk-aac.a) is linked into libfdkeld.so.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
FDK_SRC="$REPO_ROOT/third_party/fdk-aac"
JNI_SRC="$REPO_ROOT/capture/src/main/cpp"
JNI_OUT="$REPO_ROOT/capture/src/main/jniLibs"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-/opt/android-sdk/ndk/28.2.13676358}}"
if [ -x /opt/android-sdk/cmake/3.31.6/bin/cmake ]; then
  CMAKE="${CMAKE:-/opt/android-sdk/cmake/3.31.6/bin/cmake}"
else
  CMAKE="${CMAKE:-cmake}"
fi
BUILD_ROOT="${FDK_BUILD_DIR:-/tmp/lgpower-fdk-build}"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 4)}"
# Keep the build off the host memory ceiling; FDK is small C++.
if [ "$JOBS" -gt 4 ]; then JOBS=4; fi

if [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
  echo "Android NDK not found at $NDK (set ANDROID_NDK_HOME)" >&2
  exit 1
fi

ABIS=("$@")
if [ ${#ABIS[@]} -eq 0 ]; then
  ABIS=(arm64-v8a armeabi-v7a)
fi

for ABI in "${ABIS[@]}"; do
  case "$ABI" in
    arm64-v8a) TARGET=aarch64-linux-android ;;
    armeabi-v7a) TARGET=armv7a-linux-androideabi ;;
    *) echo "Unsupported ABI: $ABI" >&2; exit 1 ;;
  esac
  echo "== Building libfdkeld.so for $ABI ($TARGET)"
  FDK_BUILD="$BUILD_ROOT/fdk-$ABI"
  WRAP_BUILD="$BUILD_ROOT/wrapper-$ABI"
  rm -rf "$FDK_BUILD" "$WRAP_BUILD"
  mkdir -p "$FDK_BUILD" "$WRAP_BUILD"

  "$CMAKE" -S "$FDK_SRC" -B "$FDK_BUILD" -G "Unix Makefiles" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-26 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=OFF \
    -DBUILD_PROGRAMS=OFF \
    -DFDK_AAC_INSTALL_CMAKE_CONFIG_MODULE=OFF \
    -DFDK_AAC_INSTALL_PKGCONFIG_MODULE=OFF
  "$CMAKE" --build "$FDK_BUILD" --target fdk-aac -j"$JOBS"

  FDK_LIB="$FDK_BUILD/libfdk-aac.a"
  if [ ! -f "$FDK_LIB" ]; then
    echo "libfdk-aac.a not found at $FDK_LIB" >&2
    exit 1
  fi

  "$CMAKE" -S "$JNI_SRC" -B "$WRAP_BUILD" -G "Unix Makefiles" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-26 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DFDK_SRC="$FDK_SRC" \
    -DFDK_LIB="$FDK_LIB"
  "$CMAKE" --build "$WRAP_BUILD" -j"$JOBS"

  mkdir -p "$JNI_OUT/$ABI"
  cp -f "$WRAP_BUILD/libfdkeld.so" "$JNI_OUT/$ABI/libfdkeld.so"
  STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
  if [ -x "$STRIP" ]; then
    # Drop FDK's debug info: 5.2 MB -> ~0.8 MB per ABI.
    "$STRIP" --strip-unneeded "$JNI_OUT/$ABI/libfdkeld.so"
  fi
  echo "== Wrote $JNI_OUT/$ABI/libfdkeld.so ($(stat -c %s "$JNI_OUT/$ABI/libfdkeld.so") bytes)"
done
