#include "fdk_eld_encoder.h"

#include <cstring>

#include "aacenc_lib.h"

namespace {

constexpr int kErrorOpen = -1000;
constexpr int kErrorSetParam = -1001;
constexpr int kErrorInit = -1002;
constexpr int kErrorInfo = -1003;
constexpr int kErrorConfig = -1004;
constexpr int kErrorEncode = -1100;

bool IsAirPlayEldConfig(const uint8_t* config, int size) {
  if (config == nullptr || size < 3) return false;
  // mirrored from capture/AudioCodecSupport.kt isAirPlayEldConfig:
  // escaped object 39, 44.1 kHz, stereo and 480-sample ELD -> f8 e8 5x xx
  return config[0] == 0xF8 && config[1] == 0xE8 && (config[2] & 0xF1) == 0x50;
}

}  // namespace

FdkEldEncoder::FdkEldEncoder() = default;

FdkEldEncoder::~FdkEldEncoder() { Close(); }

bool FdkEldEncoder::Open() {
  Close();
  last_error_ = 0;

  HANDLE_AACENCODER encoder = nullptr;
  AACENC_ERROR err = aacEncOpen(&encoder, 0, kChannels);
  if (err != AACENC_OK || encoder == nullptr) {
    last_error_ = kErrorOpen;
    return false;
  }
  handle_ = encoder;

  auto set_param = [&](AACENC_PARAM param, UINT value) -> bool {
    err = aacEncoder_SetParam(encoder, param, value);
    if (err != AACENC_OK) {
      last_error_ = kErrorSetParam;
      Close();
      return false;
    }
    return true;
  };

  if (!set_param(AACENC_AOT, AOT_ER_AAC_ELD)) return false;
  if (!set_param(AACENC_SAMPLERATE, kSampleRate)) return false;
  if (!set_param(AACENC_CHANNELMODE, MODE_2)) return false;
  if (!set_param(AACENC_CHANNELORDER, 1)) return false;
  if (!set_param(AACENC_BITRATE, kBitRate)) return false;
  if (!set_param(AACENC_TRANSMUX, TT_MP4_RAW)) return false;
  if (!set_param(AACENC_SBR_MODE, 0)) return false;
  if (!set_param(AACENC_GRANULE_LENGTH, kSamplesPerFrame)) return false;

  err = aacEncEncode(encoder, nullptr, nullptr, nullptr, nullptr);
  if (err != AACENC_OK) {
    last_error_ = kErrorInit;
    Close();
    return false;
  }

  AACENC_InfoStruct info;
  std::memset(&info, 0, sizeof(info));
  err = aacEncInfo(encoder, &info);
  if (err != AACENC_OK) {
    last_error_ = kErrorInfo;
    Close();
    return false;
  }

  if (info.frameLength != static_cast<UINT>(kSamplesPerFrame) || info.confSize < 4 ||
      info.confSize > static_cast<UINT>(sizeof(config_)) || !IsAirPlayEldConfig(info.confBuf, info.confSize)) {
    last_error_ = kErrorConfig;
    Close();
    return false;
  }

  config_size_ = static_cast<int>(info.confSize);
  std::memset(config_, 0, sizeof(config_));
  std::memcpy(config_, info.confBuf, static_cast<size_t>(config_size_));
  return true;
}

void FdkEldEncoder::Close() {
  if (handle_ != nullptr) {
    HANDLE_AACENCODER encoder = static_cast<HANDLE_AACENCODER>(handle_);
    aacEncClose(&encoder);
    handle_ = nullptr;
  }
  config_size_ = 0;
  std::memset(config_, 0, sizeof(config_));
}

int FdkEldEncoder::EncodeFrame(const int16_t* pcm, uint8_t* out, int out_capacity) {
  if (handle_ == nullptr || pcm == nullptr || out == nullptr || out_capacity <= 0) return kErrorEncode;

  HANDLE_AACENCODER encoder = static_cast<HANDLE_AACENCODER>(handle_);
  const INT pcm_bytes = kPcmBytesPerFrame;
  INT in_id = IN_AUDIO_DATA;
  INT out_id = OUT_BITSTREAM_DATA;
  INT in_size = pcm_bytes;
  INT out_size = out_capacity;
  INT in_el_size = sizeof(INT_PCM);
  INT out_el_size = 1;
  void* in_buf = const_cast<int16_t*>(pcm);
  void* out_buf = out;

  AACENC_BufDesc in_desc;
  AACENC_BufDesc out_desc;
  std::memset(&in_desc, 0, sizeof(in_desc));
  std::memset(&out_desc, 0, sizeof(out_desc));
  in_desc.numBufs = 1;
  in_desc.bufs = &in_buf;
  in_desc.bufferIdentifiers = &in_id;
  in_desc.bufSizes = &in_size;
  in_desc.bufElSizes = &in_el_size;
  out_desc.numBufs = 1;
  out_desc.bufs = &out_buf;
  out_desc.bufferIdentifiers = &out_id;
  out_desc.bufSizes = &out_size;
  out_desc.bufElSizes = &out_el_size;

  AACENC_InArgs in_args;
  AACENC_OutArgs out_args;
  std::memset(&in_args, 0, sizeof(in_args));
  std::memset(&out_args, 0, sizeof(out_args));
  in_args.numInSamples = kSamplesPerFrame * kChannels;

  AACENC_ERROR err = aacEncEncode(encoder, &in_desc, &out_desc, &in_args, &out_args);
  if (err != AACENC_OK) {
    last_error_ = kErrorEncode;
    return kErrorEncode;
  }
  if (out_args.numOutBytes < 0 || out_args.numOutBytes > out_capacity) {
    last_error_ = kErrorEncode;
    return kErrorEncode;
  }
  return out_args.numOutBytes;
}
