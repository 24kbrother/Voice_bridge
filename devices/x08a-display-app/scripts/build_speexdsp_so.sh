#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/.."
NDK_CLANG="/usr/lib/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi26-clang"
SRC_DIR="/root/build_speexdsp/speexdsp-SpeexDSP-1.2.1"

scp native/speex_aec_jni.c root@10.0.0.60:/root/build_speexdsp/speex_aec_jni.c

ssh root@10.0.0.60 "set -euo pipefail
cat > ${SRC_DIR}/include/speex/speexdsp_config_types.h <<'EOF'
#ifndef __SPEEX_TYPES_H__
#define __SPEEX_TYPES_H__
#include <stdint.h>
typedef int16_t spx_int16_t;
typedef uint16_t spx_uint16_t;
typedef int32_t spx_int32_t;
typedef uint32_t spx_uint32_t;
#endif
EOF

${NDK_CLANG} -O3 -fPIC -shared -mfloat-abi=softfp -mfpu=neon \
  -DFLOATING_POINT -DUSE_KISS_FFT -DEXPORT=\"\" \
  -I${SRC_DIR}/include -I${SRC_DIR}/libspeexdsp \
  ${SRC_DIR}/libspeexdsp/mdf.c \
  ${SRC_DIR}/libspeexdsp/preprocess.c \
  ${SRC_DIR}/libspeexdsp/fftwrap.c \
  ${SRC_DIR}/libspeexdsp/kiss_fft.c \
  ${SRC_DIR}/libspeexdsp/kiss_fftr.c \
  ${SRC_DIR}/libspeexdsp/filterbank.c \
  /root/build_speexdsp/speex_aec_jni.c \
  -lm -llog \
  -o /root/build_speexdsp/libspeexdsp_aec.so

file /root/build_speexdsp/libspeexdsp_aec.so
nm -D -u /root/build_speexdsp/libspeexdsp_aec.so
"

mkdir -p app/src/main/jniLibs/armeabi-v7a
scp root@10.0.0.60:/root/build_speexdsp/libspeexdsp_aec.so app/src/main/jniLibs/armeabi-v7a/libspeexdsp_aec.so
ls -lh app/src/main/jniLibs/armeabi-v7a/libspeexdsp_aec.so
