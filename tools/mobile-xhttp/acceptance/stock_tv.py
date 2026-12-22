#!/usr/bin/env python3
"""Android TV's public Leanback launcher category, not a hardcoded Activity or phone launcher."""
import os,re,subprocess,time
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
def ad(*args,timeout=35):
 p=subprocess.run(['adb',*args],capture_output=True,text=True,timeout=timeout)
 return (p.stdout+'\n'+p.stderr).strip()
def sh(*args):return ad('shell',*args)
pkg='xyz.wraithnet.phantom';cat='android.intent.category.LEANBACK_LAUNCHER'
assert sh('getprop','ro.kernel.qemu')=='1' and sh('getprop','ro.build.version.sdk')=='28'
assert 'android.software.leanback' in sh('pm','list','features')
assert 'Success' in ad('install','signed/Phantom.apk',timeout=120)
assert 'versionCode=102' in sh('dumpsys','package',pkg)
z=sh('am','start','-W','-a','android.intent.action.MAIN','-c',cat,'-p',pkg)
print('PH_TV_STOCK_PREVIOUS_SHELL_LAUNCH',z[:650],flush=True)
query=sh('cmd','package','query-activities','--brief','--components','-a','android.intent.action.MAIN','-c',cat,'-p',pkg)
comps=sorted(set(l.strip() for l in query.splitlines() if re.fullmatch(re.escape(pkg)+r'/[.A-Za-z0-9_$]+',l.strip())))
print('PH_TV_STOCK_LAUNCHER_RESULT',query[:800],flush=True);assert len(comps)==1,comps
# Exercise the system launcher selection, not an explicit guessed class: monkey asks the
# system for ACTION_MAIN in the Leanback category and starts that resolved Activity.
sh('am','force-stop',pkg);z=sh('monkey','-v','-p',pkg,'-c',cat,'1')
print('PH_TV_STOCK_SYSTEM_LAUNCH',z[:600],flush=True);assert 'Events injected: 1' in z and 'aborted' not in z.lower()
expected=comps[0].replace(pkg+'/'+pkg+'.',pkg+'/.');deadline=time.monotonic()+15
while True:
 matches=[l for l in sh('dumpsys','activity','activities').splitlines() if 'mResumedActivity:' in l and expected in l.replace(pkg+'/'+pkg+'.',pkg+'/.')]
 if matches:break
 assert time.monotonic()<deadline,'TV tile target did not become foreground: '+str([x.strip()[:190] for x in sh('dumpsys','activity','activities').splitlines() if 'mResumedActivity:' in x][:1])
 time.sleep(.25)
print('PH_TV_STOCK_LAUNCHER_VERIFIED',comps[0],'ordinary public .75; API28 android-tv x86; not hardware',flush=True)
