#!/usr/bin/env bash
# Build the test caller of Android's actual TV launch API; not a Phantom APK.
set -euo pipefail
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
tool="$ANDROID_HOME/build-tools/35.0.0"
jar="$ANDROID_HOME/platforms/android-35/android.jar"; test -f "$jar"
src="$GITHUB_WORKSPACE/tools/mobile-xhttp/acceptance/tv-system/Launch.java"
tmp="$(mktemp -d "$RUNNER_TEMP/tv-system-launch.XXXXXX")"; chmod 700 "$tmp"
trap 'rm -rf -- "$tmp"' EXIT
cd "$tmp"; mkdir java dex
cat > AndroidManifest.xml <<'TVMANIFEST'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="qa.phantom.tventry" android:versionCode="1" android:versionName="1">
 <uses-permission android:name="android.permission.INTERNET"/><uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/><uses-sdk android:minSdkVersion="21" android:targetSdkVersion="28"/><application android:hasCode="true" android:debuggable="false" android:label="Ephemeral TV launcher fixture"/>
 <instrumentation android:name=".Launch" android:targetPackage="qa.phantom.tventry"/>
</manifest>
TVMANIFEST
javac -encoding UTF-8 -source 8 -target 8 -classpath "$jar" -d java "$src"
"$tool/d8" --min-api 21 --lib "$jar" --output dex java/qa/phantom/tventry/Launch.class
"$tool/aapt2" link -I "$jar" --manifest AndroidManifest.xml -o shell.apk
cp dex/classes.dex .; zip -q -0 shell.apk classes.dex
"$tool/zipalign" -f 4 shell.apk aligned.apk
export PH_LAB_KEYPASS="$(head -c 28 /dev/urandom | base64)"
keytool -genkeypair -alias ephemeral -keystore lab.p12 -storetype PKCS12 -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=Ephemeral Android TV QA' -storepass:env PH_LAB_KEYPASS -keypass:env PH_LAB_KEYPASS >/dev/null 2>&1
"$tool/apksigner" sign --ks lab.p12 --ks-pass env:PH_LAB_KEYPASS --out "$GITHUB_WORKSPACE/fixture/tv-system-launch.apk" aligned.apk
unset PH_LAB_KEYPASS
"$tool/apksigner" verify "$GITHUB_WORKSPACE/fixture/tv-system-launch.apk"
