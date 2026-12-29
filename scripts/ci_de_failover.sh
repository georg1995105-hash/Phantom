#!/usr/bin/env bash
set -euo pipefail

baseline=9cd1cdbd082c2bf1e3a371dfe02098e2b9b432d8
candidate="${PRODUCT_SHA:?Exact product SHA required}"
product_paths=(app/src/main app/build.gradle.kts RELEASE_NOTES.md)
evidence="$GITHUB_WORKSPACE/de-failover-evidence"
apk_dir="$RUNNER_TEMP/de-failover-apks"
mkdir -p "$evidence" "$apk_dir"

version_at() {
    git show "$1:app/build.gradle.kts" | awk '/^[[:space:]]*versionCode = / {print $3; exit}'
}

baseline_version="$(version_at "$baseline")"
candidate_version="$(version_at "$candidate")"
test "$baseline_version" -eq 108
test "$candidate_version" -gt "$baseline_version"

case "${1:?build or device}" in
build)
    test -f app/src/debug/res/raw/owner_fixture_ca.pem
    test ! -e app/src/main/res/raw/owner_fixture_ca.pem
    test ! -e app/src/release/res/raw/owner_fixture_ca.pem
    restore() {
        git restore --source="$candidate" --staged --worktree -- "${product_paths[@]}"
    }
    trap restore EXIT
    stable=1368cbbeb6928dfee23d8a5d30138b1add8d3672
    git restore --source="$stable" --staged --worktree -- "${product_paths[@]}"
    git diff --exit-code "$stable" -- "${product_paths[@]}"
    timeout --signal=TERM --kill-after=15s 780s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke -PstandaloneBeta=true :app:assembleDebug
    mapfile -t stable_apk < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
    test "${#stable_apk[@]}" -eq 1
    cp "${stable_apk[0]}" "$apk_dir/stable.apk"
    printf 'stable=%s\n' "$stable" > "$evidence/control.txt"
    git restore --source="$baseline" --staged --worktree -- "${product_paths[@]}"
    git diff --exit-code "$baseline" -- "${product_paths[@]}"
    timeout --signal=TERM --kill-after=15s 780s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke -PstandaloneBeta=true :app:assembleDebug
    mapfile -t before < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
    test "${#before[@]}" -eq 1
    cp "${before[0]}" "$apk_dir/before.apk"
    restore
    trap - EXIT
    git diff --exit-code "$candidate" -- "${product_paths[@]}"

    timeout --signal=TERM --kill-after=15s 900s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke -PstandaloneBeta=true \
        :app:testDebugUnitTest --tests '*ProxyEgressProofTest' :app:assembleDebug :app:assembleDebugAndroidTest
    mapfile -t after < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
    mapfile -t testapk < <(find app/build/outputs/apk/androidTest/debug -maxdepth 1 -name '*.apk')
    test "${#after[@]}" -eq 1
    test "${#testapk[@]}" -eq 1
    cp "${after[0]}" "$apk_dir/after.apk"
    cp "${testapk[0]}" "$apk_dir/test.apk"
    printf 'baseline=%s\ncandidate=%s\n' "$baseline" "$candidate" > "$evidence/source.txt"
    (cd "$apk_dir" && sha256sum ./*.apk) > "$evidence/apk-sha256.txt"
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
    adb install -r "$apk_dir/stable.apk"
    adb install -r -t "$apk_dir/test.apk"
    testclass=xyz.wraithnet.phantom.service.DeFailoverProofRegressionTest
    runner=xyz.wraithnet.phantom.beta.test/androidx.test.runner.AndroidJUnitRunner
    adb logcat -c
    adb shell am instrument -w -e class "$testclass#stableControl" -e ownerPhase stable "$runner" | tee "$evidence/stable.txt"
    grep -F 'OK (1 test)' "$evidence/stable.txt"
    adb logcat -d -s System.out:I '*:S' > "$evidence/stable.log"
    grep -F 'PH_077_CONTROL primary=true reserve=true sameProfile=true' "$evidence/stable.log"
    adb install -r "$apk_dir/before.apk"
    for phase in before after; do
        if [ "$phase" = before ]; then
            version="$baseline_version"
        else
            version="$candidate_version"
            adb install -r "$apk_dir/after.apk"
        fi
        adb logcat -c
        adb shell am instrument -w -e class "$testclass#germanyFailoverBeforeAndAfter" \
            -e ownerPhase "$phase" -e expectedVersion "$version" "$runner" | tee "$evidence/$phase.txt"
        grep -F 'OK (1 test)' "$evidence/$phase.txt"
        ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/$phase.txt"
        adb logcat -d -s System.out:I '*:S' > "$evidence/$phase.log"
    done
    grep -F 'PH_OWNER_OLD_HTTPS_CONTROL valid=true native=true tlsOriginPlusOne=true' "$evidence/before.log"
    grep -F 'PH_DE_BASELINE tlsFailures=6 tun=true refreshReachedOrigin=false' "$evidence/before.log"
    grep -F 'PH_082_WORKER sameInstall=true fullProfile=true viaReserve=true sniValidated=true' "$evidence/after.log"
    grep -F 'PH_082_SAN wrongHostRejected=true' "$evidence/after.log"
    grep -F 'PH_DE_VERIFIED_HTTPS region=nl' "$evidence/after.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=reserve tx=1048576 rx=1048576' "$evidence/after.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=restored tx=1048576 rx=1048576' "$evidence/after.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=switched tx=1048576 rx=1048576' "$evidence/after.log"
    grep -F 'PH_DE_STANDARD_KEY verifiedHttps=true switchedRoute=true' "$evidence/after.log"
    grep -F 'PH_DE_CANDIDATE primary=true lastFallback=true manualRefresh=true restored=true switched=true directTrapZero=true sameInstall=true stopRevoked=true' "$evidence/after.log"
    adb logcat -c
    adb shell am instrument -w -e class "$testclass#genericScopedFallbackUsesNetworkArrayAndOrderedBranch" \
        -e ownerPhase after -e expectedVersion "$candidate_version" "$runner" | tee "$evidence/generic.txt"
    grep -F 'OK (1 test)' "$evidence/generic.txt"
    ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$evidence/generic.txt"
    adb logcat -d -s System.out:I '*:S' > "$evidence/generic.log"
    grep -F 'PH_OWNER_TUN_1MIB phase=generic tx=1048576 rx=1048576' "$evidence/generic.log"
    grep -F 'PH_DE_GENERIC_SCOPE networkArray=true selectedBranch=fi directTrapZero=true' "$evidence/generic.log"
    ;;
*) exit 2 ;;
esac
