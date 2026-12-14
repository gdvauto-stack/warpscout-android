#!/usr/bin/env bash
set -euo pipefail
VER="${1:?Укажите версию, например: ./release.sh 1.0.3}"
TAG="android-v${VER#v}"
REPO="gdvauto-stack/warpscout-android"

rm -f android_*.txt project_handoff_dump*.txt network_switch_debug*.txt
node scripts/check-readme.mjs
git add -A
git commit -m "Release ${VER}" || true
git pull --rebase origin android
git push origin android
git tag -f -a "$TAG" -m "Release ${VER}"
git push -f origin "$TAG"
echo "Готово! Тег ${TAG} отправлен в ${REPO}."
sleep 3
gh run list -R "$REPO" --limit 2
