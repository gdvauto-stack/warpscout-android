#!/usr/bin/env bash
set -euo pipefail
VER="${1:?Укажите версию}"
CLEAN_VER="${VER#v}"
TAG="android-v${CLEAN_VER}"
REPO="gdvauto-stack/warpscout-android"
APK_DIR="android/app/build/outputs/apk/release"

IFS='.' read -r MAJ MIN PAT <<< "$CLEAN_VER"
VER_CODE=$((MAJ * 1000000 + MIN * 1000 + PAT))

rm -rf dist android_*.txt project_handoff_dump*.txt network_switch_debug*.txt full_vpn_diag*.txt today_audit_report*.txt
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
    bash -c 'cd android && ./gradlew --stop && ./gradlew assembleRelease --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2g -XX:MaxMetaspaceSize=512m"'

mkdir -p dist
cp "$APK_DIR/app-arm64-v8a-release.apk" "dist/warpscout-android_${CLEAN_VER}_arm64-v8a.apk"
cp "$APK_DIR/app-armeabi-v7a-release.apk" "dist/warpscout-android_${CLEAN_VER}_armeabi-v7a.apk"
cp "$APK_DIR/app-x86_64-release.apk" "dist/warpscout-android_${CLEAN_VER}_x86_64.apk"
cp "$APK_DIR/app-universal-release.apk" "dist/warpscout-android_${CLEAN_VER}_universal.apk"

gh release delete "$TAG" -R "$REPO" -y 2>/dev/null || true
gh release create "$TAG" dist/*.apk -R "$REPO" --title "WarpScout Android ${CLEAN_VER}" --notes "Релиз ${CLEAN_VER}: исправлено автообновление в приложении и работа Telegram (IPv4 + проверка DC)"
rm -rf dist
