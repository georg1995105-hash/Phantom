import re as _re,time as _time
def launch_tv_with_system_intent(v):
 raw=v.adb('shell','am','instrument','-w','-r','qa.phantom.tventry/.Launch')
 m=_re.search(r'(?m)^INSTRUMENTATION_RESULT: resolved=(xyz\.wraithnet\.phantom/[A-Za-z0-9._$]+)\s*$',raw)
 assert m and 'INSTRUMENTATION_CODE: -1' in raw and 'INSTRUMENTATION_RESULT: category=android.intent.category.LEANBACK_LAUNCHER' in raw and 'INSTRUMENTATION_RESULT: action=android.intent.action.MAIN' in raw,raw[:650]
 target=m[1].replace(v.PKG+'/'+v.PKG+'.',v.PKG+'/.');deadline=_time.monotonic()+15
 while True:
  d=v.adb('shell','dumpsys','activity','activities').replace(v.PKG+'/'+v.PKG+'.',v.PKG+'/.')
  if any('mResumedActivity:' in l and target in l for l in d.splitlines()):break
  assert _time.monotonic()<deadline,'TV system intent did not foreground its resolved Activity';_time.sleep(.25)
 print('PH_TV_VERIFIED_SYSTEM_LEANBACK',target,flush=True)

def verify_tv_transfer(v):
 raw=v.adb('shell','am','instrument','-w','-r','-e','mode','transfer','qa.phantom.tventry/.Launch')
 assert 'INSTRUMENTATION_CODE: -1' in raw and 'INSTRUMENTATION_RESULT: verified=1048576_up_1048576_down' in raw,raw[:550]
 print('PH_TV_VERIFIED_ORDINARY_UID up=1048576 down=1048576 challenge response byte-for-byte',flush=True)
 return True
