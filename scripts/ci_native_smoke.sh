#!/usr/bin/env bash
# Execute in a single shell. The emulator-runner action executes each YAML line
# as a separate command, so a multi-line inline script cannot preserve 'set +e'.
set -uo pipefail
# Compose can drive a view while Android still denies clipboard reads to its
# window. Keep this disposable emulator awake during Gradle and the native tests.
adb shell svc power stayon true || exit $?
adb shell input keyevent KEYCODE_WAKEUP || exit $?
adb shell wm dismiss-keyguard || exit $?
# Run UI clipboard/focus preflight in a fresh emulator session BEFORE
# memory-heavy two-runtime JNI integration tests. AndroidJUnitRunner supports
# 'class' and 'notClass'; neither test is skipped and both commands must pass.
# Compile/package both test APKs separately. On a cold runner dexing and
# packaging consumed most of the 240s preflight deadline before AndroidJUnit
# even started. Keep the existing runtime deadlines and assertions intact.
echo "Preparing debug and instrumentation APKs before runtime deadlines"
timeout --signal=TERM --kill-after=15s 480s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
    :app:assembleDebug :app:assembleDebugAndroidTest
prepare_rc=$?
if [ "$prepare_rc" -ne 0 ]; then
    echo "Android test APK preparation failed (exit=$prepare_rc)"
    exit "$prepare_rc"
fi
# The headless API 35 emulator sometimes leaves the system Quickstep launcher
# in a verified ANR (see Build APK run 45986217826). Returning to that broken
# Home task can prevent ActivityScenario from observing the real onDestroy,
# even after both clipboard/duplicate-import assertions have succeeded.
# Reset ONLY that system launcher on this disposable CI emulator and put the
# Settings activity behind Phantom so its finish() has a responsive target.
# Do not suppress UI failures or relax the real lifecycle assertion.
adb shell am force-stop com.android.launcher3 || exit $?
adb shell am start -W -a android.settings.SETTINGS >/dev/null || exit $?
preflight="xyz.wraithnet.phantom.aaa.AQuickSubscriptionUiTest"
ota="xyz.wraithnet.phantom.data.OtaArtifactAndroidTest"
observer="xyz.wraithnet.phantom.service.SingBoxTransportObserverAndroidTest"
theme="xyz.wraithnet.phantom.ui.ThemeScreenProofUiTest"
timeout --signal=TERM --kill-after=15s 240s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
    "-Pandroid.testInstrumentationRunnerArguments.class=$preflight" :app:connectedDebugAndroidTest
preflight_rc=$?
ota_rc=""
observer_rc=""
if [ "$preflight_rc" -eq 0 ]; then
    python3 scripts/ci_prepare_ota_proof.py app/build/outputs/apk/release/phantom-universal-release.apk
    ota_rc=$?
    if [ "$ota_rc" -eq 0 ]; then
        timeout --signal=TERM --kill-after=15s 240s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
            "-Pandroid.testInstrumentationRunnerArguments.class=$ota" \
            -Pandroid.testInstrumentationRunnerArguments.otaProofRoot=/data/local/tmp/phantom-ota-proof \
            :app:connectedDebugAndroidTest
        ota_rc=$?
    fi
    mkdir -p ota-evidence
    if [ -d app/build/outputs/androidTest-results ]; then
        cp -a app/build/outputs/androidTest-results ota-evidence/android-test-results || true
    fi
    adb logcat -d -s PhantomOtaProof:I > ota-evidence/android.log || true
    if [ "$ota_rc" -eq 124 ] || [ "$ota_rc" -eq 137 ]; then
        # Timeout is still a failed gate. Retire its instrumentation process so
        # it cannot continue writing while the independent native suite starts.
        adb shell am force-stop xyz.wraithnet.phantom || true
    fi
    adb shell rm -rf /data/local/tmp/phantom-ota-proof || true
    # A real blackholed QUIC handshake and the expanded layout regression need
    # their own bounded observation; all cases remain mandatory.
    # Keep the existing 480s native-suite deadline unchanged; this exact test
    # remains mandatory and cannot be hidden by the subsequent independent suite.
    timeout --signal=TERM --kill-after=15s 90s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
        "-Pandroid.testInstrumentationRunnerArguments.class=$observer,$theme" :app:connectedDebugAndroidTest
    observer_rc=$?
    mkdir -p full-native-evidence/targeted-regressions
    if [ -d app/build/outputs/androidTest-results ]; then
        cp -a app/build/outputs/androidTest-results full-native-evidence/targeted-regressions/ || true
    fi
    adb logcat -d -s PhantomTransport:I '*:S' > full-native-evidence/targeted-regressions/events.log || true
    if [ "$observer_rc" -eq 124 ] || [ "$observer_rc" -eq 137 ]; then
        adb shell am force-stop xyz.wraithnet.phantom || true
    fi
    # Isolate the slow real-network probes and cross-process VPN suites.
    # Preserve the remaining suite's deadline, all assertions and all failures.
    probes="xyz.wraithnet.phantom.service.LatencyProbeAndroidTest,xyz.wraithnet.phantom.service.DualCoreNativeSmokeTest"
    timeout --signal=TERM --kill-after=15s 480s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
        "-Pandroid.testInstrumentationRunnerArguments.class=$probes" :app:connectedDebugAndroidTest
    probes_rc=$?
    mkdir -p full-native-evidence/transport
    if [ -d app/build/outputs/androidTest-results ]; then
        cp -a app/build/outputs/androidTest-results full-native-evidence/transport/ || true
    fi
    if [ "$probes_rc" -ne 0 ]; then
        adb shell am force-stop xyz.wraithnet.phantom || true
    fi
    timeout --signal=TERM --kill-after=15s 480s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
        "-Pandroid.testInstrumentationRunnerArguments.notClass=$preflight,$ota,$observer,$theme,$probes" :app:connectedDebugAndroidTest
    rc=$?
    if [ "$probes_rc" -ne 0 ]; then rc=$probes_rc; fi
else
    rc=$preflight_rc
fi
echo "Android isolated UI preflight: $preflight_rc; real APK delta proof: ${ota_rc:-not-run}; native observer and layout regressions: ${observer_rc:-not-run}; all remaining instrumentation: $rc"
if [ -n "$ota_rc" ] && [ "$ota_rc" -ne 0 ]; then rc=$ota_rc; fi
if [ -n "$observer_rc" ] && [ "$observer_rc" -ne 0 ]; then rc=$observer_rc; fi
# Preserve only synthetic visual test evidence from this disposable emulator.
mkdir -p theme-screens
adb pull /sdcard/Pictures/PhantomThemeProof/. theme-screens/ || true
adb logcat -d -s PhantomUserAgent:I PhantomLatencyTest:I PhantomLatency:D
if [ "$rc" -ne 0 ]; then
    echo "Android smoke test failed (exit=$rc; preflight deadline 240s, remaining tests 480s)"
    echo "::group::PHANTOM ANDROID JNI DIAGNOSTICS"
    adb logcat -d -v threadtime | grep -E -A 100 -B 16 'PhantomNativeSmoke|FATAL EXCEPTION|Fatal signal|JNI DETECTED ERROR|UnsatisfiedLinkError|NoClassDefFoundError|No implementation found|AndroidRuntime|Abort message|A/libc|libbox.so|libgojni.so' | tail -n 650 || true
    echo "=== TEST RESULT XML ==="
    find app/build/outputs/androidTest-results -name '*.xml' -exec sh -c 'echo ==== "$1"; head -c 30000 "$1"; echo' _ {} \; 2>/dev/null || true
    echo "=== TEST RESULTS LIST ==="
    find app/build/outputs/androidTest-results app/build/reports/androidTests -type f 2>/dev/null | head -n 35 || true
    echo "::endgroup::"
fi
exit "$rc"
