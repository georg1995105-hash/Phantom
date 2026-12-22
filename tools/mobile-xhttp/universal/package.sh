#!/usr/bin/env bash
set -euo pipefail
curl --retry 3 -fsSL --proto '=https' --proto-redir '=https' -o app/src/main/assets/geoip.dat https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/202611152204/geoip.dat
curl --retry 3 -fsSL --proto '=https' --proto-redir '=https' -o app/src/main/assets/geosite.dat https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/202611152204/geosite.dat
echo '304ac8a1cbcc8166e4f5a4f32955e4d0fb77a1bd713583e371b30ee27f3659d8  app/src/main/assets/geoip.dat' | sha256sum -c -
echo '269f7740e328b592376ea99f2adb12f83d5bc17b024e584c8a7b3706ba5c789d  app/src/main/assets/geosite.dat' | sha256sum -c -
bash scripts/build_libbox_minimal.sh
bash gradlew --no-daemon --max-workers=1 :app:assembleRelease
test -s app/build/outputs/apk/release/app-release-unsigned.apk

python3 scripts/audit_universal_apk.py app/build/outputs/apk/release/app-release-unsigned.apk
