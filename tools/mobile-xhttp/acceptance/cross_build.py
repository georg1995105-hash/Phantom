#!/usr/bin/env python3
"""Counterfactual only: .76 native + the three exact .75 service files. Never distribute."""
import hashlib,os,shutil,subprocess as sp,sys
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
assert sp.check_output(['git','rev-parse','HEAD'],text=True).strip()=='a246fc8cc9e239b07d9bb4f66197de7098e60082'
assert sp.check_output(['git','-C','stocksrc','rev-parse','HEAD'],text=True).strip()=='e235c4c0d91c8d1555a0ca2f7502a9ad2ba5b04f'
files={'PhantomVpnService.kt':('34cb13e55bfe9ecb926065991cf071b08e3c89a5','959174c2da7fee531e4b3ee1fac47b1ada6a5a2e'),'XrayBridge.kt':('ba2756a38464817e868b0a2ea60746df29111884','3767e328369cedb2b38a0e561752e3aee8952a3a'),'XrayWorkerService.kt':('9f1c3678bbf5f3209a88be2668d8184f0d625235','6f4609f23690765330a63e6a19243209b041a19f')}
directory=Path('app/src/main/java/xyz/wraithnet/phantom/service')
def blob(p):return sp.check_output(['git','hash-object',str(p)],text=True).strip()
tmp=Path(os.environ['RUNNER_TEMP']);apk=Path('app/build/outputs/apk/release/app-release-unsigned.apk');keep=tmp/'measured-two-original.apk';out=tmp/'diagnostic-stock-services.apk';assert apk.is_file() and not keep.exists() and not out.exists()
shutil.copyfile(apk,keep);restore={}
try:
 for name,(stock,new) in files.items():
  p=directory/name;q=Path('stocksrc')/p;assert blob(p)==new and blob(q)==stock
  restore[p]=p.read_bytes();p.write_bytes(q.read_bytes())
 sp.run(['bash','gradlew','--no-daemon','--max-workers=1',':app:assembleRelease'],check=True)
 sp.run([sys.executable,'tools/mobile-xhttp/acceptance/two_native_identity.py',str(apk),'apk'],check=True)
 assert apk.read_bytes()!=keep.read_bytes();shutil.copyfile(apk,out)
finally:
 for p,v in restore.items():p.write_bytes(v)
 shutil.copyfile(keep,apk)
for name,(stock,new) in files.items():assert blob(directory/name)==new
print('PH_DIAGNOSTIC_ONLY stock .75 three Kotlin blobs, exact .76 ELF identities in both emulated ABIs')
