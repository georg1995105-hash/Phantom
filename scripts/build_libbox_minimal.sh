#!/usr/bin/env bash
# Build only supported libbox capabilities from immutable source/toolchain pins.
# This runs in the unsigned build job; never in a signer or on a VPN server.
set -euo pipefail
project=$(cd "$(dirname "$0")/.." && pwd)
work="${RUNNER_TEMP:-$project/build}/phantom-libbox-build"
output="$project/app/libs/libbox-minimal.aar"
manifest="$project/app/build/generated/nativeAssets/native-provenance.json"
source_sha=c005f35300ce76427dc285481ec5695f5b179cd2
mobile_sha=9f03b8f25789099c5c8abef4a02085da783ba923
go_version=1.26.10
go_hash=ccfe7ae822d2c2f41f4fe7c956199967a4dac22d0ee0d2b2bfdb440aab3b20c5
ndk_version=28.0.13004108
tags=with_quic,with_utls,badlinkname,tfogo_checklinkname0
recipe=$(cat "$0" "$project/scripts/isolate_libbox_aar.py" "$project/scripts/patch_sing_android_386.py" | sha256sum | cut -d' ' -f1)
if python3 - "$output" "$manifest" "$recipe" <<'PY'
import hashlib, json, pathlib, sys
apk, manifest, recipe = sys.argv[1:]
try:
    metadata = json.loads(pathlib.Path(manifest).read_text())
    assert metadata['recipe_sha256'] == recipe
    assert metadata['aar_sha256'] == hashlib.sha256(pathlib.Path(apk).read_bytes()).hexdigest()
except (OSError, ValueError, KeyError, AssertionError):
    sys.exit(1)
PY
then
    echo 'Verified pinned minimal libbox already built.'
    exit 0
fi
test "$(uname -s)" = Linux && test "$(uname -m)" = x86_64
test -n "${ANDROID_HOME:-}"
mkdir -p "$work" "$(dirname "$output")" "$(dirname "$manifest")"
if ! test -x "$work/go/bin/go"; then
    curl --retry 3 -fSL "https://go.dev/dl/go${go_version}.linux-amd64.tar.gz" -o "$work/go.tar.gz"
    echo "$go_hash  $work/go.tar.gz" | sha256sum -c -
    tar -C "$work" -xzf "$work/go.tar.gz"
fi
export PATH="$work/go/bin:$work/bin:$PATH"
export GOTOOLCHAIN=local
export GOBIN="$work/bin"
export GOMAXPROCS=2
export GOFLAGS='-p=2 -mod=readonly'
test "$(go env GOVERSION)" = "go$go_version"
if test -n "${JAVA_HOME_17_X64:-}"; then
    export JAVA_HOME="$JAVA_HOME_17_X64"
    export PATH="$JAVA_HOME/bin:$PATH"
fi
sdkmanager=$(find "$ANDROID_HOME/cmdline-tools" -name sdkmanager -type f | head -1)
test -n "$sdkmanager"
"$sdkmanager" --install "ndk;$ndk_version" "platforms;android-35" "build-tools;35.0.0"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$ndk_version"
grep -F "Pkg.Revision = $ndk_version" "$ANDROID_NDK_HOME/source.properties"
for repository in sing-box gomobile; do
    if test "$repository" = sing-box; then revision=$source_sha; else revision=$mobile_sha; fi
    if ! test -d "$work/$repository/.git"; then
        git init -q "$work/$repository"
        git -C "$work/$repository" remote add origin "https://github.com/SagerNet/$repository.git"
    fi
    git -C "$work/$repository" fetch --depth=1 origin "$revision"
    git -C "$work/$repository" checkout --detach "$revision"
    test "$(git -C "$work/$repository" rev-parse HEAD)" = "$revision"
    test -z "$(git -C "$work/$repository" status --porcelain --untracked-files=no)"
done
(
    cd "$work/gomobile"
    go install -trimpath ./cmd/gomobile ./cmd/gobind
)
(
    cd "$work/sing-box"
    # Keep upstream checkout/module sums immutable. Patch only a private copy
    # of the pinned dependency, selected through an alternate module file.
    sing_version=v0.9.7-0.20261023115459-5dc452e537bf
    sing_dir=$(go mod download -json "github.com/sagernet/sing@$sing_version" | python3 -c 'import json,sys; print(json.load(sys.stdin)["Dir"])')
    rm -rf "$work/sing-android-compat"
    cp -a "$sing_dir" "$work/sing-android-compat"
    chmod -R u+w "$work/sing-android-compat"
    python3 "$project/scripts/patch_sing_android_386.py" "$work/sing-android-compat"
    python3 "$project/scripts/check_android_socketcall.py" "$work/sing-android-compat"
    cp go.mod "$work/sing-box-android.mod"
    cp go.sum "$work/sing-box-android.sum"
    go mod edit -modfile="$work/sing-box-android.mod" \
        -replace="github.com/sagernet/sing=$work/sing-android-compat"
    export GOFLAGS="$GOFLAGS -modfile=$work/sing-box-android.mod"
    export CGO_LDFLAGS='-Wl,-z,max-page-size=16384'
    gomobile bind -v -o "$work/libbox-original.aar" \
        -target android/arm,android/arm64,android/386,android/amd64 -androidapi 26 \
        -javapkg io.nekohasekai -libname box -trimpath -buildvcs=false \
        -tags "$tags" \
        -ldflags '-X github.com/sagernet/sing-box/constant.Version=1.14.4 -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=' \
        ./experimental/libbox
)
echo 'lief==1.0.0 --hash=sha256:41ff868f5328fc8e5237a9e1f4718590e0ee9180c1422b3e4948b7116ba4517c' > "$work/lief.txt"
python3 -m pip install --no-cache-dir --user --only-binary=:all: --no-deps --require-hashes -r "$work/lief.txt"
python3 "$project/scripts/isolate_libbox_aar.py" "$work/libbox-original.aar" "$work/libbox-isolated.aar"
python3 - "$work/libbox-isolated.aar" "$output" "$manifest" "$recipe" "$source_sha" "$mobile_sha" "$go_version" "$ndk_version" "$tags" <<'PY'
import hashlib, io, json, pathlib, sys, zipfile
source, output, manifest, recipe, revision, mobile, go, ndk, tags = sys.argv[1:]
def stable_zip(entries):
    result = io.BytesIO()
    with zipfile.ZipFile(result, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for name, value in sorted(entries):
            item = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            item.compress_type = zipfile.ZIP_DEFLATED
            item.external_attr = 0o644 << 16
            z.writestr(item, value)
    return result.getvalue()
with zipfile.ZipFile(source) as z:
    entries = [(name, z.read(name)) for name in z.namelist()]
normalized = []
for name, blob in entries:
    if name == 'classes.jar':
        with zipfile.ZipFile(io.BytesIO(blob)) as jar:
            blob = stable_zip([(item, jar.read(item)) for item in jar.namelist()])
    normalized.append((name, blob))
elf = {name: {'bytes': len(blob), 'sha256': hashlib.sha256(blob).hexdigest()}
       for name, blob in normalized if name.endswith('/libbox.so')}
assert {name.split('/')[1] for name in elf} == {'armeabi-v7a','arm64-v8a','x86','x86_64'}, elf
data = stable_zip(normalized)
pathlib.Path(output).write_bytes(data)
provenance = dict(upstream='SagerNet/sing-box', upstream_commit=revision,
    version='1.14.4', gomobile_commit=mobile, go=go, ndk=ndk, android_api=26,
    build_tags=tags.split(','), recipe_sha256=recipe,
    aar_sha256=hashlib.sha256(data).hexdigest(), elf=elf,
    jni_namespace='sb (scripts/isolate_libbox_aar.py)')
provenance['compatibility_patches'] = ['sing-android-386-socketcall-v1']
pathlib.Path(manifest).write_text(json.dumps(provenance, indent=2, sort_keys=True)+'\n')
print(json.dumps(provenance, indent=2, sort_keys=True))
PY
