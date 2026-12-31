#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/moviebox"
NDK="${ANDROID_NDK_LATEST_HOME:-$ANDROID_NDK_HOME}"
T="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
export PATH="$T:$PATH"

ABIS=("$@")
if [ "${#ABIS[@]}" -eq 0 ]; then
  ABIS=(armeabi-v7a arm64-v8a x86_64)
fi

export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$T/armv7a-linux-androideabi24-clang"
export CC_armv7_linux_androideabi="$T/armv7a-linux-androideabi24-clang"
export AR_armv7_linux_androideabi="$T/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$T/aarch64-linux-android24-clang"
export CC_aarch64_linux_android="$T/aarch64-linux-android24-clang"
export AR_aarch64_linux_android="$T/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$T/x86_64-linux-android24-clang"
export CC_x86_64_linux_android="$T/x86_64-linux-android24-clang"
export AR_x86_64_linux_android="$T/llvm-ar"
export CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

TARGETS=()
CARGO_FLAGS=()
for abi in "${ABIS[@]}"; do
  case "$abi" in
    armeabi-v7a) tgt="armv7-linux-androideabi" ;;
    arm64-v8a)   tgt="aarch64-linux-android" ;;
    x86_64)      tgt="x86_64-linux-android" ;;
    *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
  esac
  TARGETS+=("$tgt")
  CARGO_FLAGS+=(--target "$tgt")
done

rustup target add "${TARGETS[@]}"
cargo build --release -p moviebox-bridge "${CARGO_FLAGS[@]}"

J=../android-tv/app/src/main/jniLibs
for i in "${!ABIS[@]}"; do
  abi="${ABIS[$i]}"
  tgt="${TARGETS[$i]}"
  file "target/$tgt/release/libmoviebox_bridge.so"
  mkdir -p "$J/$abi"
  cp "target/$tgt/release/libmoviebox_bridge.so" "$J/$abi/libmoviebox_bridge.so"
done
