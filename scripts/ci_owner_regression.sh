#!/usr/bin/env bash
set -euo pipefail
candidate=9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8
evidence="$GITHUB_WORKSPACE/owner-regression-evidence"
mkdir -p "$evidence"
apk_dir="$RUNNER_TEMP/owner-ab-apks"
mkdir -p "$apk_dir"
case "${1:?build or device}" in
build)
    # The exact .80→.81 A/B and unchanged product JVM suite already passed
    # in 52528645895 (artifact18146908785). Build only the remaining QA
    # candidate with the fresh isolated TLS CA; no baseline build.
    git diff --exit-code "$candidate" -- app/src/main app/build.gradle.kts RELEASE_NOTES.md
    test -f app/src/debug/res/raw/owner_fixture_ca.pem
    test ! -e app/src/main/res/raw/owner_fixture_ca.pem
    test ! -e app/src/release/res/raw/owner_fixture_ca.pem
    timeout --signal=TERM --kill-after=15s 780s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
        :app:assembleDebug :app:assembleDebugAndroidTest
    mapfile -t current < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
    mapfile -t testapk < <(find app/build/outputs/apk/androidTest/debug -maxdepth 1 -name '*.apk')
    test "${#current[@]}" = 1
    test "${#testapk[@]}" = 1
    cp "${current[0]}" "$apk_dir/after.apk"
    cp "${testapk[0]}" "$apk_dir/test.apk"
    sha256sum "$apk_dir/"*.apk | tee "$evidence/apk-sha256.txt"
    ;;
device)
    capture() {
        code=$?
        trap - EXIT
        adb logcat -d -s System.out:I PhantomVPN:D PhantomTransport:I '*:S' > "$evidence/runtime.log" || true
        adb logcat -b crash -d > "$evidence/crash.txt" || true
        exit "$code"
    }
    trap capture EXIT
    adb shell svc power stayon true
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
    adb install -r "$apk_dir/after.apk"
    adb install -r -t "$apk_dir/test.apk"
    testclass=xyz.wraithnet.phantom.service.OwnerTransportProofRegressionTest
    runner=xyz.wraithnet.phantom.test/androidx.test.runner.AndroidJUnitRunner
    adb shell am instrument -w -e class "$testclass#nativeMixedFallbackAndLegacyRemainDenied" \
        -e ownerPhase after "$runner" | tee "$evidence/remaining-unsafe.txt"
    grep -F 'OK (1 test)' "$evidence/remaining-unsafe.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/remaining-unsafe.txt"
    adb logcat -d -s System.out:I '*:S' > "$evidence/remaining-unsafe.log"
    grep -F 'PH_OWNER_REMAINING_NATIVE_ZERO mixedFallback=true legacyRejected=true' "$evidence/remaining-unsafe.log"
    adb shell am force-stop com.android.launcher3
    adb shell am start -W -a android.settings.SETTINGS >/dev/null
    adb shell am instrument -w -e class "$testclass#verifierOutagePreservesRealUiRefreshAndRecoversSameSession" \
        -e ownerPhase after "$runner" | tee "$evidence/outage.txt"
    grep -F 'OK (1 test)' "$evidence/outage.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/outage.txt"
    adb logcat -d -s System.out:I '*:S' > "$evidence/outage.log"
    grep -F 'PH_OWNER_OUTAGE_UI yellow=true refreshPersisted=true greenAfterHttps=true sameSession=true directTrapZero=true' "$evidence/outage.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=outage tx=1048576 rx=1048576' "$evidence/outage.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=restored tx=1048576 rx=1048576' "$evidence/outage.log"
    ;;
*) exit 2;;
esac
