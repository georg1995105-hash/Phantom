#!/usr/bin/env bash
set -euo pipefail
bt="$ANDROID_HOME/build-tools/35.0.0"
if ! test -f "$ANDROID_HOME/platforms/android-35/android.jar"; then "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install 'platforms;android-35'; fi
jar="$ANDROID_HOME/platforms/android-35/android.jar"
d=$(mktemp -d)
mkdir -p "$d/classes" "$d/dex" "$d/src/pro/veor/qa/mobility"
cp scripts/qa_android_uid/Probe.java "$d/src/pro/veor/qa/mobility/Probe.java"
javac --release 8 -cp "$jar" -d "$d/classes" "$d/src/pro/veor/qa/mobility/Probe.java"
(cd "$d/classes" && jar cf "$d/classes.jar" .)
"$bt/d8" --min-api 26 --lib "$jar" --output "$d/dex" "$d/classes.jar"
"$bt/aapt" package -f -M scripts/qa_android_uid/AndroidManifest.xml -I "$jar" -F "$d/base.apk"
(cd "$d/dex" && zip -q "$d/base.apk" classes.dex)
"$bt/zipalign" -f -p 4 "$d/base.apk" "$d/aligned.apk"
export QA_KS_PASS="$(openssl rand -hex 18)"
keytool -genkeypair -keystore "$d/probe.p12" -storepass:env QA_KS_PASS -alias qa -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=Ephemeral isolated QA' >/dev/null 2>&1
"$bt/apksigner" sign --ks "$d/probe.p12" --ks-pass env:QA_KS_PASS --out qa-uid.apk "$d/aligned.apk"
"$bt/apksigner" verify qa-uid.apk
