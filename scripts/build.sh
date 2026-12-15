#!/usr/bin/env bash
# Build the debug APK into out/reader.apk, locally or on the host in BUILD_HOST / .build-host.
set -euo pipefail
cd "$(dirname "$0")/.."
HOST=${BUILD_HOST:-$(cat .build-host 2>/dev/null || true)}
# separate checkouts building on one host need their own dir, or files from one leak into the other's build
DIR=${BUILD_DIR:-reader}
KEYGEN='keytool -genkeypair -keystore debug.keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -validity 10000 -dname "CN=Android Debug,O=Android,C=US"'
REMOTE_ENV='export PATH=$HOME/.local/bin:$PATH ANDROID_HOME=$HOME/android && eval "$(mise activate bash --shims)"'
mkdir -p out

if [[ -z $HOST ]]; then
  cd android
  [[ -f debug.keystore ]] || eval "$KEYGEN"
  GRADLE=gradle; [[ -x ./gradlew ]] && GRADLE=./gradlew
  $GRADLE -q assembleDebug
  cp app/build/outputs/apk/debug/app-debug.apk ../out/reader.apk
  cd ..
else
  if [[ ! -f android/debug.keystore ]]; then
    ssh "$HOST" "$REMOTE_ENV && cd \$(mktemp -d) && $KEYGEN >/dev/null 2>&1 && cat debug.keystore" > android/debug.keystore
  fi
  (cd android && COPYFILE_DISABLE=1 tar --no-xattrs --exclude=build --exclude=.gradle -czf - app gradle gradlew settings.gradle.kts build.gradle.kts gradle.properties debug.keystore) \
    | ssh "$HOST" "mkdir -p ~/$DIR && cd ~/$DIR && rm -f app/build/outputs/apk/debug/app-debug.apk && tar xzf - && $REMOTE_ENV \
        && ./gradlew --no-daemon -q assembleDebug 2>&1 | grep -E '^e:|What went wrong' -A4; test -f app/build/outputs/apk/debug/app-debug.apk" \
    || { echo "build failed on $HOST (host gone? run make build-host HOST=user@host)" >&2; exit 1; }
  ssh "$HOST" "cat ~/$DIR/app/build/outputs/apk/debug/app-debug.apk" > out/reader.apk
fi
echo "out/reader.apk $( (sha256sum 2>/dev/null || shasum -a 256) < out/reader.apk | cut -c1-8)"
