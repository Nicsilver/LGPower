// Software AAC-ELD encoder for AirPlay screen audio, backed by Fraunhofer FDK-AAC.
//
// Fixed to the single configuration AirPlay mirroring negotiates:
//   AOT 39 (AAC-ELD), 44.1 kHz, stereo, 480 samples/frame, 256 kbps,
//   TT_MP4_RAW (no ADTS), SBR off.
// The resulting AudioSpecificConfig is f8 e8 50 00 (44.1 kHz / 480-sample ELD).
#ifndef LGPOWER_FDK_ELD_ENCODER_H
#define LGPOWER_FDK_ELD_ENCODER_H

#include <cstddef>
#include <cstdint>

class FdkEldEncoder {
 public:
  static constexpr int kSampleRate = 44100;
  static constexpr int kChannels = 2;
  static constexpr int kSamplesPerFrame = 480;
  static constexpr int kBitRate = 256000;
  static constexpr int kPcmBytesPerFrame = kSamplesPerFrame * kChannels * 2;

  FdkEldEncoder();
  ~FdkEldEncoder();

  FdkEldEncoder(const FdkEldEncoder&) = delete;
  FdkEldEncoder& operator=(const FdkEldEncoder&) = delete;

  // Creates and configures the encoder. Returns false on failure; last_error()
  // then holds the FDK AACENC_ERROR (or a negative local code).
  bool Open();
  void Close();
  bool IsOpen() const { return handle_ != nullptr; }

  // AudioSpecificConfig (f8 e8 50 00); valid after Open().
  const uint8_t* Config() const { return config_; }
  int ConfigSize() const { return config_size_; }

  // Encodes exactly one 480-sample interleaved stereo S16LE frame (1920 bytes).
  // Returns the number of payload bytes written (1..capacity), 0 when the
  // encoder buffered the frame without emitting output, or a negative error.
  int EncodeFrame(const int16_t* pcm, uint8_t* out, int out_capacity);

  int last_error() const { return last_error_; }

 private:
  void* handle_ = nullptr;
  uint8_t config_[16] = {0};
  int config_size_ = 0;
  int last_error_ = 0;
};

#endif  // LGPOWER_FDK_ELD_ENCODER_H
