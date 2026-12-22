#!/usr/bin/env python3
"""Only remove these two synthetic AVD packages BETWEEN independent A/B pairs; never within a pair."""
import os,re,tempfile,subprocess as sp
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
def ad(*s):return sp.check_output(['adb',*s],text=True,timeout=160).strip()
assert ad('shell','getprop','ro.kernel.qemu')=='1' and ad('shell','getprop','ro.build.version.sdk')=='37'
def cert(p):
 a=sp.check_output([os.environ['ANDROID_HOME']+'/build-tools/35.0.0/apksigner','verify','--print-certs',str(p)],text=True)
 cs=re.findall(r'(?m)^Signer #[0-9]+ certificate SHA-256 digest: ([a-f0-9]{64})$',a);assert len(cs)==1;return cs[0]
import sys
sys.path.insert(0,str(Path('scripts').resolve()))
from qa_android_uid_handover import pkg as probe
assert re.fullmatch(r'[a-zA-Z0-9_.]+',probe) and probe!='xyz.wraithnet.phantom'
for pkg,expected in [('xyz.wraithnet.phantom','signed/new-lab.apk'),(probe,'qa-uid.apk')]:
 line=ad('shell','pm','path',pkg).splitlines();assert len(line)==1 and line[0].startswith('package:/data/app/') and line[0].endswith('/base.apk')
 with tempfile.TemporaryDirectory() as d:
  ap=Path(d)/'installed.apk';ad('pull',line[0][len('package:'):],str(ap));assert cert(ap)==cert(expected)!='86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca'
 assert ad('uninstall',pkg)=='Success'
print('PH_CLEAN_INDEPENDENT_LAB_BOUNDARIES two known ephemeral certificate-bound packages only')
