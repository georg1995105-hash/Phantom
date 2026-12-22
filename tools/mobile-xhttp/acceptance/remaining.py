#!/usr/bin/env python3
"""Local QA only. No signed release or publication; never touches real credentials or devices."""
import json,os,re,sys,time,subprocess
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import app_ab_probe as a,private_upgrade as v,ci_network_handover as h,universal_transport as t
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
def cell_precondition():
 # Do not extend or retry the measured handover. This is only BEFORE the
 # independent pair as the emulator's telephony stack starts cold.
 for i in range(3):
  try:a.initial(h.CELL);print('PH_CELL_READY_BEFORE_PAIR',i+1,flush=True);return
  except AssertionError:
   if i==2:raise
   time.sleep(5)
kind=sys.argv[1]
if kind=='reverse':
 cell_precondition();sys.argv[1:]=['cell-wifi'];a.main()
elif kind=='reality':
 # Same test driver, with the original synthetic authenticated production-like
 # profile produced by ci_protocol_peers (its certificate/private keys remain local).
 h.PEER_PATTERNS['VLESS-XHTTP-REALITY']=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
 original=h.fixture_uri
 def local(peers,kind):
  assert kind=='VLESS-XHTTP'
  return original(peers,'VLESS-XHTTP-REALITY')
 h.fixture_uri=local
 fail=[]
 try:
  for d in ('cell-wifi','wifi-cell'):
   try:
    if d=='cell-wifi':cell_precondition()
    sys.argv[1:]=[d];a.main();print('PH_LAB_AUTHENTICATED_XHTTP_PASS',d,flush=True)
   except (AssertionError,OSError,subprocess.SubprocessError) as e:
    print('PH_LAB_AUTHENTICATED_NOT_VERIFIED',d,type(e).__name__,str(e)[:160] if '://' not in str(e) else 'omitted',flush=True);fail.append(d)
  assert not fail,'Authenticated local XHTTP failed: '+str(fail)
 finally:h.fixture_uri=original
else:raise RuntimeError('No such addressable case')
