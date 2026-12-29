#!/usr/bin/env bash
set -euo pipefail
candidate=9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8
baseline=b486739fe65b072eff43264fc99c823c12683592
evidence="$GITHUB_WORKSPACE/owner-regression-evidence"
mkdir -p "$evidence"
p=app/src/main/java/xyz/wraithnet/phantom/data/XrayConfigBuilder.kt
apk_dir="$RUNNER_TEMP/owner-ab-apks"
mkdir -p "$apk_dir"
case "${1:?build or device}" in
build)
    # Product files are exactly the baseline for the first APK, then exact
    # candidate for the second. The QA branch only adds test harnesses.
    restore() { git checkout "$candidate" -- "$p" app/build.gradle.kts RELEASE_NOTES.md; }
    trap restore EXIT
    git checkout "$baseline" -- "$p" app/build.gradle.kts RELEASE_NOTES.md
    git diff --exit-code "$baseline" -- app/src/main app/build.gradle.kts RELEASE_NOTES.md
    timeout --signal=TERM --kill-after=15s 780s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke :app:assembleDebug
    mapfile -t old < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
    test "${#old[@]}" = 1
    cp "${old[0]}" "$apk_dir/before.apk"
    restore
    trap - EXIT
    git diff --exit-code "$candidate" -- app/src/main app/build.gradle.kts RELEASE_NOTES.md
    timeout --signal=TERM --kill-after=15s 780s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
        :app:testDebugUnitTest --tests xyz.wraithnet.phantom.data.ProxyEgressProofTest \
        --tests xyz.wraithnet.phantom.data.SmartNlRouteFidelityTest \
        --tests xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxyTest \
        --tests xyz.wraithnet.phantom.data.SubscriptionRefreshTest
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
    adb install -r "$apk_dir/before.apk"
    adb install -r -t "$apk_dir/test.apk"
    testclass=xyz.wraithnet.phantom.service.OwnerTransportProofRegressionTest
    runner=xyz.wraithnet.phantom.test/androidx.test.runner.AndroidJUnitRunner
    adb shell am instrument -w -e class "$testclass#physicalSymptomOn80AndProxiedRefreshOn81" \
        -e ownerPhase before "$runner" | tee "$evidence/before.txt"
    grep -F 'OK (1 test)' "$evidence/before.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/before.txt"
    adb logcat -d -s System.out:I '*:S' > "$evidence/before.log"
    grep -F 'PH_OWNER_REPRO phase=before status=degraded' "$evidence/before.log"
    grep -F 'PH_OWNER_DIRECT_TRAP_ZERO phase=before staleRouteRevoked=true' "$evidence/before.log"
    test "$(grep -c 'PH_OWNER_TUN_1MIB phase=before tx=1048576 rx=1048576' "$evidence/before.log")" = 2
    adb install -r "$apk_dir/after.apk"
    adb shell am instrument -w -e class "$testclass#physicalSymptomOn80AndProxiedRefreshOn81" \
        -e ownerPhase after "$runner" | tee "$evidence/after.txt"
    grep -F 'OK (1 test)' "$evidence/after.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/after.txt"
    adb shell am instrument -w -e class "$testclass#nativeUnsafeGraphsCannotLeakSubscription" \
        -e ownerPhase after "$runner" | tee "$evidence/unsafe.txt"
    grep -F 'OK (1 test)' "$evidence/unsafe.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/unsafe.txt"
    adb shell am force-stop com.android.launcher3
    adb shell am start -W -a android.settings.SETTINGS >/dev/null
    adb shell am instrument -w -e class "$testclass#verifierOutagePreservesRealUiRefreshAndRecoversSameSession" \
        -e ownerPhase after "$runner" | tee "$evidence/outage.txt"
    grep -F 'OK (1 test)' "$evidence/outage.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/outage.txt"
    adb logcat -d -s System.out:I '*:S' > "$evidence/after.log"
    grep -F 'PH_OWNER_OUTAGE_UI yellow=true refreshPersisted=true greenAfterHttps=true sameSession=true directTrapZero=true' "$evidence/after.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=outage tx=1048576 rx=1048576' "$evidence/after.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=restored tx=1048576 rx=1048576' "$evidence/after.log"
    grep -F 'PH_OWNER_FIXED phase=after status=connected subscription=1 https=true sameInstall=true' "$evidence/after.log"
    grep -F 'PH_OWNER_DIRECT_TRAP_ZERO phase=after staleRouteRevoked=true' "$evidence/after.log"
    test "$(grep -c 'PH_OWNER_TUN_1MIB phase=after tx=1048576 rx=1048576' "$evidence/after.log")" = 2
    grep -F 'PH_OWNER_UNSAFE_NATIVE_ZERO redirect=true reinject=true cycle=true mixedFallback=true legacyRejected=true' "$evidence/after.log"
    ;;
*) exit 2;;
esac
