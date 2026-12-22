#!/usr/bin/env python3
"""Existing synthetic XHTTP + REALITY over TCP; no live provider and no rebuilding."""
import os,re,subprocess as sp,sys
from pathlib import Path
import private_upgrade as v
import ci_network_handover as h
import app_ab_probe as a
def main():
 if not __debug__:raise RuntimeError('Unoptimized verification required')
 assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted' and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
 assert v.PKG=='xyz.wraithnet.phantom' and 'package:'+v.PKG not in v.adb('shell','pm','list','packages',v.PKG).splitlines(),'fresh disposable AVD only'
 old=Path(os.environ['PHANTOM_ACCEPT_BASE_APK']);new=Path(os.environ['PHANTOM_ACCEPT_APK'])
 sha=os.environ['PHANTOM_ACCEPT_SHA256'];assert re.fullmatch('[a-f0-9]{64}',sha)
 for apk,want in [(old,'140a2e80876c9ab462c76cad95ef528ab5c54ac44e5618a1fcf2d9d7670d277d'),(new,sha)]:
  assert sp.check_output(['sha256sum',str(apk)],text=True).split()[0]==want
  cert=sp.check_output([os.environ['ANDROID_HOME']+'/build-tools/35.0.0/apksigner','verify','--print-certs',str(apk)],text=True)
  assert 'Signer #1 certificate SHA-256 digest: 86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca' in cert
 # This is the existing local ci_protocol_peers fixture, port 34100 + index 7,
 # with local ephemeral credentials. Do not accept external targets, alter the
 # URI, suppress TLS/peer checks, or print even synthetic private material.
 name='VLESS-XHTTP-REALITY'
 h.PEER_PATTERNS[name]=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
 original_uri=h.fixture_uri; orig_install=a.install
 def use_existing(peers,kind):
  assert kind=='VLESS-XHTTP'
  return original_uri(peers,name)
 def install(f,upgrade=True):
  assert f in ('signed/old-lab.apk','signed/new-lab.apk','qa-uid.apk')
  return orig_install(str(old) if f=='signed/old-lab.apk' else str(new) if f=='signed/new-lab.apk' else f,upgrade)
 h.fixture_uri=use_existing;a.install=install
 try:
  failures=[]
  for d in ('cell-wifi','wifi-cell'):
   try:
    sys.argv[1:]=[d];a.main();print('PH_REALITY_SIGNED_PAIR_OK',d,flush=True)
   except (AssertionError,OSError,sp.SubprocessError) as err:
    failures.append(d);print('PH_REALITY_NOT_VERIFIED',d,type(err).__name__,flush=True)
  assert not failures,'Authenticated local XHTTP/TCP pairs not verified: '+','.join(failures)
 finally:a.install=orig_install;h.fixture_uri=original_uri
if __name__=='__main__':main()
