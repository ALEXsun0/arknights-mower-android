#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# The host test supplies the NDK types and functions used by the bridge sources.
mkdir "$tmp/android" "$tmp/media"
touch "$tmp"/android/{bitmap,hardware_buffer,log,native_window,native_window_jni,sharedmem}.h \
      "$tmp"/media/{NdkImage,NdkImageReader}.h
platform="$(uname -s | tr '[:upper:]' '[:lower:]')"
"${CXX:-clang++}" -std=c++17 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$platform" -I"$tmp" -I../../main/native \
    frame_capture_test.cpp ../../main/native/bridge_pixels.cpp -o "$tmp/frame_capture_test"
"$tmp/frame_capture_test"

"${CXX:-clang++}" -std=c++17 -O2 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -I../../main/native bridge_pixels_test.cpp ../../main/native/bridge_pixels.cpp -o "$tmp/bridge_pixels_test"
"$tmp/bridge_pixels_test"

"${CXX:-clang++}" -std=c++17 -I"$tmp" -fsanitize=address,undefined -fno-sanitize-recover=all \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$platform" -I../../main/native \
    worker_channel_test.cpp ../../main/native/worker_channel.cpp -o "$tmp/worker_channel_test"
"$tmp/worker_channel_test"
