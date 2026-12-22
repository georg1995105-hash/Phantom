#!/usr/bin/env python3
"""Lab-only A/B. The production signed acceptance continues to check the official certificate independently."""
import hashlib,os,re,subprocess as sp,sys
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import app_ab_probe as a,private_upgrade as v
from signed_overlap import retained_pair
old,new=Path('signed/old-lab.apk'),Path('signed/new-lab.apk')
auth=Path('signed/Phantom.apk');prod='86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca'
def cert(p):
 assert p.is_file() and not p.is_symlink()
 z=sp.check_output([os.environ['ANDROID_HOME']+'/build-tools/35.0.0/apksigner','verify','--print-certs',str(p)],text=True)
 cs=re.findall(r'(?m)^Signer #[0-9]+ certificate SHA-256 digest: ([a-f0-9]{64})$',z)
 assert len(cs)==1;return cs[0]
assert hashlib.sha256(auth.read_bytes()).hexdigest()=='140a2e80876c9ab462c76cad95ef528ab5c54ac44e5618a1fcf2d9d7670d277d' and cert(auth)==prod
assert cert(old)==cert(new)!=prod,'Must be the same ephemeral lab signer, never production'
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
assert 'package:'+v.PKG not in v.adb('shell','pm','list','packages',v.PKG).splitlines(),'fresh disposable AVD only'
retained_pair(old,new)
