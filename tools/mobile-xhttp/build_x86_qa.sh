#!/usr/bin/env bash
# Isolated Android experiment. This is not a distributable engine or APK.
set -euo pipefail
p=$(pwd)
core="$p/pinned-core"; lite="$p/pinned-lite"
test "$(git -C "$core" rev-parse HEAD)" = 676eaf66f8f05d4d558ee7a74b4736623d3feeb9
test "$(git -C "$lite" rev-parse HEAD)" = b5a377087e74eaa34e86718710b04c50f4b767f5
python3 tools/mobile-xhttp/native/apply.py "$core" "$lite"
test -n "$RUNNER_TEMP"; export GOBIN="$RUNNER_TEMP/ph-mob-bin"; mkdir -p "$GOBIN" app/libs app/src/main/assets "$lite/assets"
export PATH="$GOBIN:$PATH" GOMAXPROCS=2 GOTOOLCHAIN=local
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"
sdk=$(find "$ANDROID_HOME/cmdline-tools" -type f -name sdkmanager | sort -V | tail -1)
"$sdk" --install 'ndk;29.0.14206865' 'platforms;android-35' 'build-tools;35.0.0' 'platform-tools'
curl --retry 3 -fsSL --proto '=https' --proto-redir '=https' 'https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.11.9/libv2ray.aar' -o "$RUNNER_TEMP/ph-stock.aar"
echo "cdfef146218233a31a8b52c8b1016557730d3b63fc121d4c84cacea50e669155  $RUNNER_TEMP/ph-stock.aar" | sha256sum -c -
python3 - "$RUNNER_TEMP/ph-stock.aar" "$lite/assets" <<'PYASSET'
import sys,zipfile
from pathlib import Path
with zipfile.ZipFile(sys.argv[1]) as z:
 for name in z.namelist():
  if not name.startswith('assets/') or name.endswith('/'):continue
  p=Path(name).relative_to('assets');assert '..' not in p.parts and not p.is_absolute()
  dst=Path(sys.argv[2])/p;dst.parent.mkdir(parents=True,exist_ok=True);dst.write_bytes(z.read(name))
PYASSET
v=v0.0.0-20261011034528-197770444867
(cd "$lite" && go mod edit -replace="github.com/xtls/xray-core=$core" &&
 go install "golang.org/x/mobile/cmd/gomobile@$v" &&
 go install "golang.org/x/mobile/cmd/gobind@$v" &&
 gomobile init && go mod tidy && GOFLAGS='-p=2' gomobile bind -target=android/amd64 -androidapi 24 -trimpath -ldflags='-s -w -buildid= -checklinkname=0' -o "$p/app/libs/libv2ray.aar" ./)
test -s app/libs/libv2ray.aar
unzip -p app/libs/libv2ray.aar classes.jar > "$RUNNER_TEMP/mobile-bind.jar"
javap -classpath "$RUNNER_TEMP/mobile-bind.jar" libv2ray.CoreController | grep -F 'physicalXHTTPHandover()'
curl --retry 3 -fsSL --proto '=https' --proto-redir '=https' -o app/src/main/assets/geoip.dat https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/202611152204/geoip.dat
curl --retry 3 -fsSL --proto '=https' --proto-redir '=https' -o app/src/main/assets/geosite.dat https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/202611152204/geosite.dat
echo '304ac8a1cbcc8166e4f5a4f32955e4d0fb77a1bd713583e371b30ee27f3659d8  app/src/main/assets/geoip.dat' | sha256sum -c -
echo '269f7740e328b592376ea99f2adb12f83d5bc17b024e584c8a7b3706ba5c789d  app/src/main/assets/geosite.dat' | sha256sum -c -
bash scripts/build_libbox_minimal.sh
bash gradlew -PnativeSmoke=true --no-daemon --max-workers=1 :app:testDebugUnitTest :app:assembleRelease
python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
reports = [ET.parse(p).getroot() for p in Path("app/build/test-results/testDebugUnitTest").glob("TEST-*.xml")]
for suite in ("PhysicalHandoverPolicyTest", "LinkRotationTest", "SubscriptionMutationsTest", "VpnResumeProfileTest"):
 r, = [r for r in reports if r.attrib["name"].endswith("."+suite)]
 assert int(r.attrib["tests"]) > 0 and not any(int(r.attrib[k]) for k in ("skipped", "errors", "failures"))
 print(suite, r.attrib["tests"], "passed")
print("JVM total",sum(int(r.attrib["tests"]) for r in reports))
PY
test -s app/build/outputs/apk/release/app-release-unsigned.apk
