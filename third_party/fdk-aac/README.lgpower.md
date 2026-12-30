# Vendored Fraunhofer FDK-AAC (software AAC-ELD encoder)

LGPower bundles a software AAC-ELD encoder so AirPlay mirroring sound works on
phones whose MediaCodec list has no usable AAC-ELD encoder (for example some
Vivo/MediaTek phones). LG's webOS AirPlay receiver accepts ALAC screen audio
but does not render it; it plays 480-sample AAC-ELD, which this library
produces.

## Source

- Upstream: <https://github.com/mstorsjo/fdk-aac>
- Commit: `ec82feb39662ac77e24ee9b324d5962e91bc79c5` (post-3.0.0; `ChangeLog` 3.0.0)
- Snapshot date: 2026-12-30
- The tree is unmodified except for this file, `build-android.sh` and
  `LICENSE-FDK-AAC.txt` copy. `NOTICE` is upstream's complete license text and
  must be redistributed with binaries and source.
- Only the `fdk-aac` encoder/decoder static library is linked into
  `libfdkeld.so`; the `xhe-aac` target and CLI utilities are not built. All
  source is kept here to satisfy the license's source-availability condition.

## License / patent note

FDK-AAC is distributed under the **Software License for The Fraunhofer FDK AAC
Codec Library for Android** (see `NOTICE`). It is not an OSI license: it
disclaims patent grants and requires the complete source and license text to
accompany binary redistribution. AAC patent licensing (Via Licensing /
Fraunhofer) may be required for commercial distribution. The encoder is bundled
in this public fork at the maintainer's choice; review the licence and any
patent obligations before redistributing it.

## Build

The prebuilt JNI libraries are checked in under
`capture/src/main/jniLibs/<abi>/libfdkeld.so` so Gradle/AGP does not need the
NDK. To rebuild them:

```bash
# NDK r28 + CMake
third_party/fdk-aac/build-android.sh arm64-v8a armeabi-v7a
```

The script builds `libfdk-aac.a` per ABI with the NDK toolchain, then links it
with `capture/src/main/cpp/fdk_eld_jni.cpp` and `fdk_eld_encoder.cpp` into
`libfdkeld.so` (static libc++, stripped by AGP in release).

## Configuration

Fixed to AirPlay mirroring screen audio (`capture/src/main/cpp/fdk_eld_encoder.cpp`):

| Parameter | Value |
|---|---|
| AOT | 39 (AAC-ELD) |
| Sample rate / channels | 44.1 kHz / stereo |
| Samples per frame | 480 (10.88 ms) |
| Bitrate | 256 kbps |
| Transport | TT_MP4_RAW (no ADTS) |
| SBR | off |
| AudioSpecificConfig | `f8 e8 50 00` |

The JNI entry points are `com.henry.kite.capture.FdkEldNative`; the Kotlin
capture path is `capture/src/main/java/com/henry/kite/capture/FdkEldAudioEncoder.kt`.
