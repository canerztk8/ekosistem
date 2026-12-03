#!/usr/bin/env bash
# Yeni sürümü yayımlar: imzalı Android APK'sı, Windows kurulumu ve latest.json üretir,
# ardından GitHub Release açıp dosyaları yükler (gh CLI oturumu gerekir).
#
# Önce sürüm numarasını iki yerde artırın:
#   desktop/src-tauri/tauri.conf.json  → "version"
#   android/app/build.gradle.kts       → versionCode (tam sayı) ve versionName
# ve RELEASE_NOTES.md dosyasına bu sürümün değişikliklerini yazın. Ardından:
#   scripts/release.sh
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION=$(node -p "require('./desktop/src-tauri/tauri.conf.json').version")
ANDROID_VERSION=$(grep -o 'versionName = "[^"]*"' android/app/build.gradle.kts | cut -d'"' -f2)
if [ "$VERSION" != "$ANDROID_VERSION" ]; then
  echo "HATA: Sürümler farklı: masaüstü $VERSION, Android $ANDROID_VERSION" >&2
  exit 1
fi

# Gradle 8.14.8 dört parçalı Java sürümlerini okuyamadığı için JDK 21 gerekir.
if [ -z "${JAVA_HOME:-}" ] || ! "$JAVA_HOME/bin/java" -version 2>&1 | grep -q '"21\.'; then
  for d in "$HOME"/.gradle/jdks/temurin-21/*/; do
    [ -x "$d/bin/java" ] && export JAVA_HOME="$(cd "$d" && pwd)" && break
  done
fi

(cd android && ./gradlew assembleRelease)
(cd desktop && ./build-release.sh)

APK="android/app/build/outputs/apk/release/Ekosistem-${VERSION}.apk"
cp android/app/build/outputs/apk/release/app-release.apk "$APK"
SETUP="desktop/target/release/bundle/nsis/Ekosistem_${VERSION}_x64-setup.exe"

gh release create "v$VERSION" \
  "$SETUP" "$SETUP.sig" desktop/target/release/bundle/latest.json "$APK" \
  --title "v$VERSION" --notes-file RELEASE_NOTES.md
echo "Yayımlandı: https://github.com/canerztk8/ekosistem/releases/tag/v$VERSION"
