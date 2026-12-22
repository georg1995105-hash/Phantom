#!/usr/bin/env python3
"""Measure the actual public .75 using the same ordinary Android UID helper as the universal candidate."""
import os,re,sys,time,subprocess
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import app_ab_probe as a,private_upgrade as v,ci_network_handover as h,universal_transport as t
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
# The first universal pair never got a default cellular network. Wait for actual Android
# telephony registration before testing, never fake an observation or run a transition
# after a missing precondition. Do not retain both networks or alter any carrier policy.
v.adb('shell','svc','data','enable')
def netstat():
 z=v.adb('shell','dumpsys','connectivity')
 print('PH_STOCK_CELL_STATE',[(k,len(re.findall(k,z))) for k in ('TRANSPORT_CELLULAR','CELLULAR','TRANSPORT_WIFI','VALIDATED')],flush=True)
netstat()
err=None
for i in range(3):
 try:a.initial(h.CELL);err=None;break
 except (AssertionError,RuntimeError) as e:
  err=e;netstat();time.sleep(5)
if err:raise RuntimeError('SOURCE_CELLULAR_PRECONDITION not established after actual Android connectivity polling') from err
print('PH_CELL_PRECONDITION_CONFIRMED',flush=True)
a.initial(h.WIFI);a.install('signed/Phantom.apk',False);a.install('qa-uid.apk',False)
assert a.identity()['versionCode']=='102'
v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
t.import_profile('VLESS-XHTTP-H3','StockH3')
# The release's 'connected' status can precede its H3 peer being able to carry
# an application transfer. Record that interval explicitly; do not measure an
# existing-flow handover until a real initial 1 MiB BOTH ways actually passed.
start=time.monotonic();attempts=small=0;last='not_started'
while time.monotonic()-start<70:
 attempts+=1
 if h.short_probe():
  small+=1
  try:
   v.verify_tun_transfer();last='verified';break
  except (AssertionError,subprocess.TimeoutExpired):last='full_transfer_failed'
 else:last='small_request_failed'
 time.sleep(1)
print('PH_STOCK_H3_COLD_DATAPATH',last,'attempts',attempts,'small_ok',small,'ms',round(1000*(time.monotonic()-start)),flush=True)
if last!='verified':
 raw=v.adb('logcat','-d','-t','1500')
 for key in ('handshake','certificate','timeout','refused','reset','quic','unreachable'):
  print('PH_H3_DIAG',key,sum(key in l.lower() for l in raw.splitlines()),flush=True)
 raise AssertionError('Stock H3 never became ready for the long-flow measurement; not a handover result')

for dest in (h.CELL,h.WIFI):
 src=h.WIFI if dest==h.CELL else h.CELL
 r=a.check('stock_H3',src,dest)
 assert r['fresh'].startswith('http=ok udp=ok:')
 print('PH_STOCK_H3_MEASURED',src,dest,'streams='+r['streams'],'udp='+r['udp'],flush=True)
 q=a.check('fresh_stock_H3',dest,dest,True);assert q.get('pass')=='true','Stock could not start a complete new transfer'
