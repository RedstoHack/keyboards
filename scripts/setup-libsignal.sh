#!/bin/bash
# Fetches Signal's libsignal (pinned tag), applies the Kryptos patch and builds the Android JNI libraries
# (arm64-v8a, armeabi-v7a) into ThirdParty/libsignal/java/android/src/main/jniLibs/.
set -euo pipefail

LIBSIGNAL_TAG="v0.108.8"
LIBSIGNAL_REPO="https://github.com/signalapp/libsignal"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/ThirdParty/libsignal"
PATCH="$ROOT/patches/libsignal-v0.108.8-kryptos.patch"

if [ ! -d "$DEST/.git" ]; then
  echo "▸ Cloning libsignal $LIBSIGNAL_TAG …"
  mkdir -p "$ROOT/ThirdParty"
  git clone --depth 1 --branch "$LIBSIGNAL_TAG" "$LIBSIGNAL_REPO" "$DEST"
  echo "▸ Applying Kryptos patch …"
  ( cd "$DEST" && git apply "$PATCH" )
else
  echo "▸ libsignal already present at $DEST — skipping clone."
fi

echo "▸ Building libsignal JNI shared libs for Android …"
( cd "$DEST" && ./java/build_jni.sh android )
ls -l "$DEST"/java/android/src/main/jniLibs/*/libsignal_jni.so
echo "✓ libsignal ready."
