#!/usr/bin/env bash
set -euo pipefail
VER="${1:?Укажите версию, например: ./release.sh 1.0.4}"
CLEAN_VER="${VER#v}"
TAG="android-v${CLEAN_VER}"
REPO="gdvauto-stack/warpscout-android"
APK_DIR="android/app/build/outputs/apk/release"

IFS='.' read -r MAJ MIN PAT <<< "$CLEAN_VER"
VER_CODE=$((MAJ * 1000000 + MIN * 1000 + PAT))

rm -f android_*.txt project_handoff_dump*.txt network_switch_debug*.txt
node scripts/check-readme.mjs

git add -A
git commit -m "Release ${CLEAN_VER}" || true
git pull --rebase origin android
git push origin android
git tag -f -a "$TAG" -m "Release ${CLEAN_VER}"
git push -f origin "$TAG"

env ANDROID_KEYSTORE_PATH="$(pwd)/keystore/release.keystore" \
    ANDROID_KEY_ALIAS="autovpn" \
    ANDROID_KEYSTORE_PASSWORD="android" \
    ANDROID_KEY_PASSWORD="android" \
    WARPSCOUT_VERSION_NAME="$CLEAN_VER" \
    WARPSCOUT_VERSION_CODE="$VER_CODE" \
    bash -c 'cd android && ./gradlew assembleRelease'

gh release delete "$TAG" -R "$REPO" -y 2>/dev/null || true
gh release create "$TAG" \
  "$APK_DIR/app-arm64-v8a-release.apk" \
  "$APK_DIR/app-armeabi-v7a-release.apk" \
  "$APK_DIR/app-universal-release.apk" \
  "$APK_DIR/app-x86_64-release.apk" \
  -R "$REPO" \
  --title "WarpScout Android ${CLEAN_VER}" \
  --notes "Релиз ${CLEAN_VER}"

echo "Готово! Релиз ${TAG} (versionCode=${VER_CODE}) опубликован на GitHub."
