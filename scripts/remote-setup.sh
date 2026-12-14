#!/usr/bin/env bash
# Runs on a Debian/Ubuntu build host: JDK 17, Gradle, Android SDK + NDK under ~/android, Rust with cargo-ndk.
set -euo pipefail
NDK_VERSION=${NDK_VERSION:-27.2.12479018}
SUDO=; [[ $(id -u) == 0 ]] || SUDO=sudo
$SUDO apt-get update -qq && $SUDO apt-get install -y -qq unzip curl >/dev/null
export PATH=$HOME/.local/bin:$PATH
command -v mise >/dev/null || curl -fsSL https://mise.run | sh >/dev/null
mise use --global java@temurin-17 gradle@8.11.1
eval "$(mise activate bash --shims)"
export ANDROID_HOME=$HOME/android
SDKM=$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager
if [[ ! -x $SDKM ]]; then
  mkdir -p "$ANDROID_HOME/cmdline-tools" && cd "$(mktemp -d)"
  curl -fsSLo clt.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  unzip -qo clt.zip -d "$ANDROID_HOME/cmdline-tools" && mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi
yes | "$SDKM" --licenses >/dev/null || true
"$SDKM" "platforms;android-35" "build-tools;35.0.0" "ndk;$NDK_VERSION" >/dev/null
command -v ~/.cargo/bin/cargo >/dev/null || curl -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal >/dev/null
~/.cargo/bin/rustup target add aarch64-linux-android >/dev/null 2>&1
[[ -x ~/.cargo/bin/cargo-ndk ]] || ~/.cargo/bin/cargo install cargo-ndk --locked -q
echo SETUP-DONE
