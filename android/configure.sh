#!/usr/bin/env bash
# EmuCoreC Android arm64 configure.
#
# Configures from core/, the emulator core project root, not from android/ --
# upstream RPCS3 assumes CMAKE_SOURCE_DIR is its tree root (FindWolfSSL.cmake,
# FindZLIB.cmake, 3rdparty/protobuf, 3rdparty/llvm all build paths off it).
# The android/ glue at the repository root is added from core/CMakeLists.txt.
#
# Usage:  android/configure.sh [extra cmake args...]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
case "$(uname -s)" in
  Darwin*) DEFAULT_SDK="$HOME/Library/Android/sdk" ;;
  *) DEFAULT_SDK="$HOME/Android/Sdk" ;;
esac
ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$DEFAULT_SDK}}"
# NDK 29 (clang 21), NOT NDK 28.2 (clang 19.0.1).
# Upstream's stated floor is clang-19 and 28.2 sits exactly on it, but clang
# 19.0.1 mis-analyses fmt::throw_exception -- that is a CTAD struct whose
# constructor AND destructor are [[noreturn]], not a function -- so every switch
# default: that ends in it trips -Werror,-Wreturn-type. It killed 4 TUs in
# ecc_emu (SPUThread.{h,cpp}, SPULLVMRecompiler.cpp, SPUCommonRecompiler.cpp,
# lv2.cpp) at 2510/3123. Verified: all 4 compile with 0 errors under clang 21.
# Do NOT "fix" this with -Wno-error=return-type; the code is fine, the old
# compiler was not. rpcsx-ui-android pins the NDK 29 line for the same reason.
: "${NDK_VERSION:=29.0.14206865}"
: "${CMAKE_VERSION:=3.30.5}"
: "${ANDROID_API:=29}"          # keep in step with the app's minSdk (29) and configure-core.cmd
: "${BUILD_DIR:=$ROOT/build-android}"

NDK="${NDK_DIR:-$ANDROID_SDK/ndk/$NDK_VERSION}"
CM="$ANDROID_SDK/cmake/$CMAKE_VERSION/bin"
CMAKE_EXE="${CMAKE_BIN:-$CM/cmake}"
NINJA_EXE="${NINJA_BIN:-$CM/ninja}"

[ -d "$NDK" ] || { echo "NDK not found: $NDK" >&2; exit 1; }
[ -x "$CMAKE_EXE" ] || CMAKE_EXE="$(command -v cmake || true)"
[ -x "$NINJA_EXE" ] || NINJA_EXE="$(command -v ninja || true)"
[ -x "$CMAKE_EXE" ] || { echo "cmake not found: $CM/cmake" >&2; exit 1; }
[ -x "$NINJA_EXE" ] || { echo "ninja not found: $CM/ninja" >&2; exit 1; }

exec "$CMAKE_EXE" -S "$ROOT/core" -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM="android-$ANDROID_API" \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_MAKE_PROGRAM="$NINJA_EXE" \
  `# wrong-for-cross-compile upstream defaults` \
  -DUSE_NATIVE_INSTRUCTIONS=OFF \
  -DUSE_SDL=OFF \
  -DUSE_SYSTEM_SDL=OFF \
  -DUSE_GAMEMODE=OFF \
  `# no system libs inside the NDK sysroot` \
  -DUSE_SYSTEM_LIBUSB=OFF \
  -DUSE_SYSTEM_CURL=OFF \
  -DUSE_SYSTEM_OPENCV=OFF \
  -DUSE_SYSTEM_FFMPEG=OFF \
  -DUSE_SYSTEM_ZLIB=ON \
  `# desktop-only features` \
  -DUSE_DISCORD_RPC=OFF \
  -DUSE_FAUDIO=OFF \
  -DUSE_LIBEVDEV=OFF \
  `# LLVM 23 from the pinned submodule, statically linked` \
  -DWITH_LLVM=ON \
  -DBUILD_LLVM=ON \
  -DSTATIC_LINK_LLVM=ON \
  `# LTO on: upstream's own default (ThinLTO via CMake IPO). EMUCOREC_LTO=OFF restores the` \
  `# bring-up setup. See android/CMakeLists.txt for the matching glue library settings.` \
  -DUSE_LTO="${EMUCOREC_LTO:-ON}" \
  -DECC_DEBUG_TOOLS:BOOL="${ECC_DEBUG_TOOLS:-OFF}" \
  `# No debug info in Release objects: the .so is stripped anyway, so the shipped binary is` \
  `# unchanged while the build tree shrinks by ~1 GB.` \
  "-DCMAKE_C_FLAGS_RELEASE=-O3 -DNDEBUG -g0" \
  "-DCMAKE_CXX_FLAGS_RELEASE=-O3 -DNDEBUG -g0" \
  -DASMJIT_NO_SHM_OPEN=ON \
  "$@"
