#!/usr/bin/env bash
# Addressed runtime feedback while a larger FULL candidate is being prepared.
# FULL keeps its original complete suite; this is never a substitute for it.
set -euo pipefail
evidence=native-focus-evidence
mkdir -p "$evidence"
collect() {
    code=$?
    trap - EXIT
    adb logcat -b crash -d > "$evidence/crash.txt" || true
    adb logcat -d -s PhantomNativeSmoke:I PhantomVPN:D PhantomOtaProof:I > "$evidence/runtime.txt" || true
    adb shell ip -6 addr > "$evidence/ipv6-addresses.txt" || true
    adb shell ip -6 route show table all > "$evidence/ipv6-routes.txt" || true
    adb shell dumpsys activity exit-info xyz.wraithnet.phantom > "$evidence/exit-info.txt" || true
    exit "$code"
}
trap collect EXIT
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
timeout --signal=TERM --kill-after=15s 480s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
    :app:assembleDebug :app:assembleDebugAndroidTest
cases=xyz.wraithnet.phantom.service.DualCoreNativeSmokeTest
cases+=,xyz.wraithnet.phantom.service.LocalBridgeAuthenticationTest
cases+=,xyz.wraithnet.phantom.service.XrayCancellationAndroidTest
cases+=,xyz.wraithnet.phantom.service.SingBoxOrphanAndroidTest
cases+=,xyz.wraithnet.phantom.service.TuicUdpBridgeIntegrationTest
cases+=,xyz.wraithnet.phantom.service.TuicEndpointFallbackAndroidTest
cases+=,xyz.wraithnet.phantom.service.VpnProfileSnapshotAndroidTest
cases+=,xyz.wraithnet.phantom.service.ProfileProbeCancellationTest
cases+=,xyz.wraithnet.phantom.service.LatencyProbeAndroidTest
cases+=,xyz.wraithnet.phantom.data.PhantomBackupRestoreTest
cases+=,xyz.wraithnet.phantom.data.OtaDownloadResponseTest
cases+=,xyz.wraithnet.phantom.data.SubscriptionFailureRecoveryTest
cases+=,xyz.wraithnet.phantom.data.CancellableHttpTest
timeout --signal=TERM --kill-after=15s 480s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke \
    "-Pandroid.testInstrumentationRunnerArguments.class=$cases" :app:connectedDebugAndroidTest
