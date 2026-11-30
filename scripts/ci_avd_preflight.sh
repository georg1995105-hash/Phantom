#!/usr/bin/env bash
# Validate newly created AVD metadata before boot. No application is installed.
set -euo pipefail
[[ "$PROOF_AVD_NAME" =~ ^phantom-[a-z0-9-]+$ ]]
[[ "$PROOF_API_LEVEL" =~ ^[0-9]+([.][0-9]+)?$ ]]
avd_root=${ANDROID_AVD_HOME:-${ANDROID_USER_HOME:-$HOME/.android}/avd}
evidence=${PROOF_EVIDENCE_DIR:-modern-device-diagnostics}
mkdir -p "$evidence"
cp "$avd_root/$PROOF_AVD_NAME.ini" "$evidence/avd.ini"
cp "$avd_root/$PROOF_AVD_NAME.avd/config.ini" "$evidence/avd-config.ini"
cat "$ANDROID_HOME/cmdline-tools/latest/source.properties" > "$evidence/cmdline-tools.properties"
grep -Fx "target=android-$PROOF_API_LEVEL" "$evidence/avd.ini"
grep -E "^image.sysdir.1[[:space:]]*=[[:space:]]*system-images/android-$PROOF_API_LEVEL/" "$evidence/avd-config.ini"
case "$PROOF_AVD_NAME" in
    phantom-phone-api35-ui|phantom-phone-api37|phantom-phone-api37-ui|phantom-tablet-api37)
        bash scripts/ci_qr_camera.sh
        test -s "$RUNNER_TEMP/phantom-subscription.png"
        ;;
esac
