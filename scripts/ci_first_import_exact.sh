#!/usr/bin/env bash
set -euo pipefail
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell am force-stop com.android.launcher3
adb shell am start -W -a android.settings.SETTINGS >/dev/null
test_class='xyz.wraithnet.phantom.aaa.AQuickSubscriptionUiTest'
rc=0
timeout --signal=TERM --kill-after=15s 240s ./gradlew --no-daemon --max-workers=1 -PnativeSmoke "-Pandroid.testInstrumentationRunnerArguments.class=$test_class" :app:connectedDebugAndroidTest || rc=$?
adb logcat -d -s PhantomFirstImport:E '*:S' || true
python3 - <<'PY'
import glob,xml.etree.ElementTree as ET
for p in glob.glob('app/build/outputs/androidTest-results/connected/debug/**/*.xml',recursive=True):
 for t in ET.parse(p).getroot().iter('testcase'):
  fail=t.find('failure')
  if fail is None: print('TEST',t.get('classname'),t.get('name'),'PASS')
  else:
   print('TEST',t.get('classname'),t.get('name'),'FAIL')
   for line in (fail.text or '').splitlines()[:30]:
    if 'QuickSubscriptionUiTest' in line or 'ComposeTimeout' in line:print(line)
PY
exit "$rc"
