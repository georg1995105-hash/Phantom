#!/usr/bin/env python3
"""Same public application ID and retained H3 profile in one installation on the same API37 AVD."""
import os,time,re,subprocess,sys
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import app_ab_probe as a,private_upgrade as v,ci_network_handover as h,universal_transport as t
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
def seen(pkg):return 'package:'+pkg in v.adb('shell','pm','list','packages',pkg).splitlines()
assert not seen(v.PKG) and not seen(a.pkg),'fresh lab VM required; will not clear prior data'
def cold(label):
 end=time.monotonic()+70
 while True:
  if h.short_probe():
   try:v.verify_tun_transfer();return
   except (AssertionError,subprocess.TimeoutExpired):pass
  assert time.monotonic()<end,label+' cold precondition did not reach actual synthetic origin'
  time.sleep(1)
def diag(label,origins):
 client=v.adb('logcat','-d','-t','1500')
 peerpath=Path(os.environ['RUNNER_TEMP'])/'peers'/'peers.log'
 peer=peerpath.read_text(errors='replace')[-100000:] if peerpath.is_file() else ''
 for name,text in (('android',client),('peer',peer)):
  # Only aggregate local synthetic diagnostics. No packet payloads, identifiers, configs or endpoints.
  counts={k:sum(k in l.lower() for l in text.splitlines()) for k in ('quic','reset','connection closed','timeout','network lost','network available','broken pipe')}
  print('PH_H3_STRUCTURAL_DELTA',label,name,{k:v-origins.get(name,{}).get(k,0) for k,v in counts.items()},flush=True);origins[name]=counts
def measure(tag):
 c={};samples={}
 for dest in (h.CELL,h.WIFI):
  src=h.WIFI if dest==h.CELL else h.CELL
  diag('before_'+tag+'_'+dest,c)
  r=a.check(tag+'_'+dest,src,dest);samples[dest]=r
  diag('after_'+tag+'_'+dest,c)
  assert r['fresh'].startswith('http=ok udp=ok:')
  f=a.check('fresh_'+tag+'_'+dest,dest,dest,True);assert f.get('pass')=='true'
 return samples
a.initial(h.WIFI);a.install('signed/old-lab.apk',False);a.install('qa-uid.apk',False);o=a.identity();assert o['versionCode']=='102'
v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
t.import_profile('VLESS-XHTTP-H3','SameInstallH3');cold('old102');profile=v.active()[1]
before=measure('old102_H3');t.disconnect()
a.initial(h.WIFI);a.install('signed/new-lab.apk');n=a.identity();assert n['versionCode']=='103'
assert all(o[k]==n[k] for k in ('appId','userId','firstInstallTime','dataDir'))
v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('SameInstallH3');v.ui('Подключить VPN',click=True);v.ui('Подключено');cold('new103');assert v.active()[1]==profile;v.adb('shell','input','keyevent','KEYCODE_HOME')
after=measure('new103_H3')
regressions=[]
for dest in (h.CELL,h.WIFI):
 print('PH_H3_PAIRED',dest,before[dest]['streams'],after[dest]['streams'],flush=True)
 for which in ('upload','download'):
  ok=which+'=ok:1048576'
  if ok in before[dest]['streams'] and ok not in after[dest]['streams']:regressions.append(dest+':'+which)
 bins=re.search(r'bins8=\[([0-9, ]+)\]',after[dest]['udp']);assert bins and len(bins[1].split(','))==8 and min(map(int,bins[1].split(',')[2:]))>=8
assert all(x+'=ok:1048576' in before[h.WIFI]['streams'] for x in ('upload','download')),'Did not reproduce the verified stock H3 reverse continuation in this paired run'
if regressions:
 # Controlled cross-over, never a distributable product: identical candidate
 # native ELF, stock Android service/bridge/worker; no per-flow signals or
 # passive NetworkCallback additions. Same saved profile, uid and handset state.
 t.disconnect();a.initial(h.WIFI);a.install('signed/diagnostic-stock-services.apk')
 assert all(o[k]==a.identity()[k] for k in ('appId','userId','firstInstallTime','dataDir'))
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('SameInstallH3');v.ui('Подключить VPN',click=True);v.ui('Подключено');cold('diagnostic_stock_android');assert v.active()[1]==profile;v.adb('shell','input','keyevent','KEYCODE_HOME')
 dresult=measure('diagnostic_stock_android_new_native')
 for dest in (h.CELL,h.WIFI):print('PH_CROSSOVER_ONLY',dest,before[dest]['streams'],after[dest]['streams'],dresult[dest]['streams'],flush=True)
 raise AssertionError('Actual candidate failed matched stock H3 active stream preservation: '+','.join(regressions))
print('PH_H3_PAIRED_VERIFIED old and new same installation, maintained stock reverse streams; ordinary app on AVD only',flush=True)
