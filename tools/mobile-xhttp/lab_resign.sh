#!/usr/bin/env bash
# No production credentials. Test same-identity installation upgrade only.
set -euo pipefail
bt="$ANDROID_HOME/build-tools/35.0.0"
out="$PWD/fixture/signed"
test -s "$out/Phantom.apk";test -s app/build/outputs/apk/release/app-release-unsigned.apk
echo "140a2e80876c9ab462c76cad95ef528ab5c54ac44e5618a1fcf2d9d7670d277d  $out/Phantom.apk" | sha256sum -c -
"$bt/apksigner" verify --print-certs "$out/Phantom.apk" | grep -Fx 'Signer #1 certificate SHA-256 digest: 86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca'
key="$RUNNER_TEMP/phantom-qa-test.p12";export QA_PASS="$(openssl rand -hex 21)"
trap 'rm -f -- "$key"' EXIT
keytool -genkeypair -storepass:env QA_PASS -keystore "$key" -alias localqa -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=Isolated handover test only' >/dev/null 2>&1
"$bt/apksigner" sign --ks "$key" --ks-pass env:QA_PASS --out "$out/old-lab.apk" "$out/Phantom.apk"
"$bt/apksigner" sign --ks "$key" --ks-pass env:QA_PASS --out "$out/new-lab.apk" app/build/outputs/apk/release/app-release-unsigned.apk
a=$("$bt/apksigner" verify --print-certs "$out/old-lab.apk" | awk '/Signer #1 certificate SHA-256 digest:/{print $NF}')
b=$("$bt/apksigner" verify --print-certs "$out/new-lab.apk" | awk '/Signer #1 certificate SHA-256 digest:/{print $NF}')
test -n "$a" && test "$a" = "$b" && test "$a" != 86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca
"$bt/aapt" dump badging "$out/old-lab.apk" > "$RUNNER_TEMP/old-info.txt"; grep -F "package: name='xyz.wraithnet.phantom' versionCode='102'" "$RUNNER_TEMP/old-info.txt"
"$bt/aapt" dump badging "$out/new-lab.apk" > "$RUNNER_TEMP/new-info.txt"; grep -F "package: name='xyz.wraithnet.phantom' versionCode='103'" "$RUNNER_TEMP/new-info.txt"
sha256sum "$out/new-lab.apk"
