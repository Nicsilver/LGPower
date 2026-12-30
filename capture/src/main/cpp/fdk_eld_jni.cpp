// JNI bridge for the bundled software AAC-ELD encoder (libfdkeld.so).
//
// Class: com.henry.kite.capture.FdkEldNative
// The encoder configuration lives in fdk_eld_encoder.{h,cpp}; this file only
// marshals PCM/bitstream buffers and logs FDK errors.
#include <jni.h>

#include <cstdint>
#include <cstring>

#include "fdk_eld_encoder.h"

#ifdef __ANDROID__
#include <android/log.h>
#define FDK_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "FdkEld", __VA_ARGS__)
#define FDK_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "FdkEld", __VA_ARGS__)
#else
#include <cstdio>
#define FDK_LOGE(...) do { std::fprintf(stderr, "[FdkEld] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define FDK_LOGI(...) do { std::fprintf(stderr, "[FdkEld] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

constexpr int kMaxOutBytes = 4096;

FdkEldEncoder* AsEncoder(jlong handle) {
  return reinterpret_cast<FdkEldEncoder*>(static_cast<intptr_t>(handle));
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_henry_kite_capture_FdkEldNative_nativeCreate(JNIEnv*, jclass) {
  auto* encoder = new FdkEldEncoder();
  if (!encoder->Open()) {
    const int error = encoder->last_error();
    delete encoder;
    FDK_LOGE("encoder open failed (error=%d)", error);
    return 0;
  }
  FDK_LOGI(
      "FDK AAC-ELD encoder ready: %d Hz stereo, %d samples/frame, %d bps, config=%02x%02x%02x%02x",
      FdkEldEncoder::kSampleRate, FdkEldEncoder::kSamplesPerFrame, FdkEldEncoder::kBitRate,
      encoder->Config()[0], encoder->Config()[1], encoder->Config()[2], encoder->Config()[3]);
  return static_cast<jlong>(reinterpret_cast<intptr_t>(encoder));
}

JNIEXPORT void JNICALL Java_com_henry_kite_capture_FdkEldNative_nativeDestroy(JNIEnv*, jclass, jlong handle) {
  FdkEldEncoder* encoder = AsEncoder(handle);
  if (encoder == nullptr) return;
  encoder->Close();
  delete encoder;
}

JNIEXPORT jint JNICALL Java_com_henry_kite_capture_FdkEldNative_nativeConfig(
    JNIEnv* env, jclass, jlong handle, jbyteArray out) {
  FdkEldEncoder* encoder = AsEncoder(handle);
  if (encoder == nullptr || out == nullptr) return -1;
  const jsize capacity = env->GetArrayLength(out);
  const int size = encoder->ConfigSize();
  if (size <= 0 || size > capacity) return -2;
  env->SetByteArrayRegion(out, 0, size, reinterpret_cast<const jbyte*>(encoder->Config()));
  return size;
}

JNIEXPORT jint JNICALL Java_com_henry_kite_capture_FdkEldNative_nativeEncode(
    JNIEnv* env, jclass, jlong handle, jbyteArray pcm, jint pcm_bytes, jbyteArray out) {
  FdkEldEncoder* encoder = AsEncoder(handle);
  if (encoder == nullptr || pcm == nullptr || out == nullptr) return -1;
  if (pcm_bytes != FdkEldEncoder::kPcmBytesPerFrame) return -2;
  if (env->GetArrayLength(pcm) < pcm_bytes) return -3;
  const jsize out_capacity = env->GetArrayLength(out);
  if (out_capacity <= 0) return -4;

  // Copy into an aligned local buffer: INT_PCM is a 16-bit short and JNI byte
  // arrays are not guaranteed to be 2-byte aligned.
  int16_t pcm_buf[FdkEldEncoder::kSamplesPerFrame * FdkEldEncoder::kChannels];
  env->GetByteArrayRegion(pcm, 0, pcm_bytes, reinterpret_cast<jbyte*>(pcm_buf));
  if (env->ExceptionCheck()) return -5;

  uint8_t out_buf[kMaxOutBytes];
  const int capacity = out_capacity < kMaxOutBytes ? static_cast<int>(out_capacity) : kMaxOutBytes;
  const int written = encoder->EncodeFrame(pcm_buf, out_buf, capacity);
  if (written < 0) {
    FDK_LOGE("encode failed (error=%d)", encoder->last_error());
    return written;
  }
  if (written > 0) env->SetByteArrayRegion(out, 0, written, reinterpret_cast<const jbyte*>(out_buf));
  return written;
}

}  // extern "C"
