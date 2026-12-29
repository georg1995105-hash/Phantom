#!/usr/bin/env bash
set -euo pipefail
candidate="${PRODUCT_SHA:?Exact product SHA required}"
stable=1368cbbeb6928dfee23d8a5d30138b1add8d3672
baseline=4918afe0e7bd1bf9b587f51059eea6b872b71043
product_paths=(app/src/main app/build.gradle.kts RELEASE_NOTES.md)
evidence="$GITHUB_WORKSPACE/connected-subscription-evidence"
apk_dir="$RUNNER_TEMP/connected-subscription-apks";mkdir -p "$evidence" "$apk_dir"
case "${1:?build or device}" in
build)
    test ! -e app/src/debug/res/raw/owner_fixture_ca.pem
    test ! -e app/src/debug/res/xml/phantom_loopback_network.xml
    restore(){ git restore --source="$candidate" --staged --worktree -- "${product_paths[@]}"; }
    trap restore EXIT
    for v in stable before; do
        if [ "$v" = stable ];then source="$stable";else source="$baseline";fi
        git restore --source="$source" --staged --worktree -- "${product_paths[@]}"
        git diff --exit-code "$source" -- "${product_paths[@]}"
        timeout --signal=TERM --kill-after=15s 780s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke -PstandaloneBeta=true :app:assembleDebug
        mapfile -t apk < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
        test "${#apk[@]}" -eq 1
        cp "${apk[0]}" "$apk_dir/$v.apk"
    done
    restore;trap - EXIT
    git diff --exit-code "$candidate" -- "${product_paths[@]}"
    timeout --signal=TERM --kill-after=15s 900s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke -PstandaloneBeta=true \
       :app:testDebugUnitTest --tests '*ProxyEgressProofTest' --tests '*SubscriptionRefresh*Test' :app:assembleDebug :app:assembleDebugAndroidTest
    mapfile -t apk < <(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk')
    mapfile -t testapk < <(find app/build/outputs/apk/androidTest/debug -maxdepth 1 -name '*.apk')
    test "${#apk[@]}" -eq 1;test "${#testapk[@]}" -eq 1
    cp "${apk[0]}" "$apk_dir/after.apk";cp "${testapk[0]}" "$apk_dir/test.apk"
    printf 'stable=%s\nbaseline=%s\ncandidate=%s\n' "$stable" "$baseline" "$candidate" > "$evidence/source.txt"
    (cd "$apk_dir" && sha256sum ./*.apk) > "$evidence/apk-sha256.txt"
    ;;
device)
    capture(){ code=$?;trap - EXIT;adb logcat -d -s System.out:I '*:S' > "$evidence/runtime.log" || true;adb logcat -b crash -d > "$evidence/crash.txt" || true;exit "$code"; }
    trap capture EXIT
    adb shell svc power stayon true;adb shell input keyevent KEYCODE_WAKEUP;adb shell wm dismiss-keyguard
    adb shell appops set xyz.wraithnet.phantom.beta ACTIVATE_VPN allow || true
    adb install -r "$apk_dir/stable.apk"
    adb shell appops set xyz.wraithnet.phantom.beta ACTIVATE_VPN allow
    adb install -r -t "$apk_dir/test.apk"
    runner=xyz.wraithnet.phantom.beta.test/androidx.test.runner.AndroidJUnitRunner
    case=xyz.wraithnet.phantom.service.ConnectedSubscriptionOriginRegressionTest
    for phase in stable before after;do
        case "$phase" in stable) version=104;;before) adb install -r "$apk_dir/before.apk";version=109;;after) adb install -r "$apk_dir/after.apk";version=110;;esac
        adb logcat -c
        timeout --signal=TERM --kill-after=15s 420s adb shell am instrument -w -e class "$case#activeSubscriptionRefreshAcrossUpgrade" -e phase "$phase" -e expectedVersion "$version" "$runner" | tee "$evidence/$phase.txt"
        grep -F 'OK (1 test)' "$evidence/$phase.txt"
        adb logcat -d -s System.out:I '*:S' > "$evidence/$phase.log"
    done
    grep -F 'PH_SUB_077_CONTROL disconnected=true connected=true sameInstall=true' "$evidence/stable.log"
    grep -F 'PH_SUB_082_REPRO green=true refresh=false serversRetained=true' "$evidence/before.log"
    grep -F 'PH_SUB_083_FIXED sameInstall=true manual=true periodic=true domain=true ip=true reserve=true reconnect=true disconnected=true strictAndBlockDenied=true' "$evidence/after.log"
    ;;
*) exit 2;;
esac