#!/usr/bin/env bash
# Cross-compile rust/reader-android for arm64, locally or on the host in BUILD_HOST / .build-host, into the app's jniLibs.
set -euo pipefail
cd "$(dirname "$0")/.."
HOST=${BUILD_HOST:-$(cat .build-host 2>/dev/null || true)}
NDK_VERSION=${NDK_VERSION:-27.2.12479018}
SO=target/aarch64-linux-android/release/libreader_android.so
OUT=android/app/src/main/jniLibs/arm64-v8a
mkdir -p "$OUT"

if [[ -z $HOST ]]; then
  export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME or ANDROID_NDK_HOME}/ndk/$NDK_VERSION}
  command -v cargo-ndk >/dev/null || { echo "cargo-ndk missing: cargo install cargo-ndk && rustup target add aarch64-linux-android" >&2; exit 1; }
  (cd rust && cargo ndk -t arm64-v8a --platform 28 build --release -p reader-android)
  cp "rust/$SO" "$OUT/"
else
  (cd rust && COPYFILE_DISABLE=1 tar --no-xattrs --exclude=target -czf - .) \
    | ssh "$HOST" "mkdir -p ~/reader-rust && cd ~/reader-rust && tar xzf - \
        && export ANDROID_NDK_HOME=\$HOME/android/ndk/$NDK_VERSION PATH=\$HOME/.cargo/bin:\$PATH \
        && cargo ndk -t arm64-v8a --platform 28 build --release -p reader-android 2>&1 | grep -E '^(error|warning: unused)|Finished' ; \
        test -f $SO"
  ssh "$HOST" "cat ~/reader-rust/$SO" > "$OUT/libreader_android.so"
fi
ls -la "$OUT/libreader_android.so"
