#!/usr/bin/env bash
# Source-first universal derivative. No release/signing permissions.
# Inputs and recipe pins must match on a second independent hosted runner.
set -euo pipefail
p=$(pwd)
core="$p/pinned-core"; lite="$p/pinned-lite"
test "$(git -C "$core" rev-parse HEAD)" = 676eaf66f8f05d4d558ee7a74b4736623d3feeb9
test "$(git -C "$lite" rev-parse HEAD)" = b5a377087e74eaa34e86718710b04c50f4b767f5
python3 tools/mobile-xhttp/native/apply.py "$core" "$lite"
test "$(go env GOVERSION)" = go1.27.4
java -version 2>&1 | grep -q '21.0.13'
export SOURCE_DATE_EPOCH=1577836800 TZ=UTC LC_ALL=C LANG=C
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
 gomobile init && go mod tidy && go mod verify && GOFLAGS='-p=2 -buildvcs=false' gomobile bind -target=android -androidapi 24 -trimpath -ldflags='-s -w -buildid= -checklinkname=0' -o "$p/app/libs/libv2ray.aar" ./)
test -s app/libs/libv2ray.aar
unzip -p app/libs/libv2ray.aar classes.jar > "$RUNNER_TEMP/mobile-bind.jar"
javap -classpath "$RUNNER_TEMP/mobile-bind.jar" libv2ray.CoreController | grep -F 'physicalXHTTPHandover()'

python3 tools/mobile-xhttp/universal/canonical_aar.py app/libs/libv2ray.aar
