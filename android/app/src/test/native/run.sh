#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# The host test supplies the NDK types and functions used by the two bridge sources.
mkdir "$tmp/android" "$tmp/media"
touch "$tmp"/android/{bitmap,hardware_buffer,log,native_window,native_window_jni}.h \
      "$tmp"/media/{NdkImage,NdkImageReader}.h
platform="$(uname -s | tr '[:upper:]' '[:lower:]')"
"${CXX:-clang++}" -std=c++17 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$platform" -I"$tmp" -I../../main/native \
    frame_capture_test.cpp -o "$tmp/frame_capture_test"
"$tmp/frame_capture_test"
