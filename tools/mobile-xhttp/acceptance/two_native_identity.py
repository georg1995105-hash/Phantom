#!/usr/bin/env python3
"""Independent byte-for-byte identity gate for NON-DISTRIBUTABLE emulator fixtures."""
import hashlib,os,re,sys,zipfile
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
w={'x86':'1afc9131d576cb1c33c77d8de3bbfb37aa1a6e782115b909bb601537f92a178d','x86_64':'8f5b1795007c9d419bf9d7e9d45ee2aace4b279420a13b6deba8cf6c60b72d1f'}
p=Path(sys.argv[1]);kind=sys.argv[2];kind={'aar':'jni','apk':'lib'}[kind]
assert p.is_file() and not p.is_symlink()
with zipfile.ZipFile(p) as z:
 names=z.namelist();assert len(names)==len(set(names))
 libs={n.split('/')[1]:n for n in names if re.fullmatch(kind+r'/[^/]+/libgojni\.so',n)}
 assert set(libs)==set(w),(str(p),list(libs))
 for arch,n in sorted(libs.items()):
  f=z.read(n);h=hashlib.sha256(f).hexdigest();assert f[:4]==b'\x7fELF' and h==w[arch],(n,h)
  print('PH_LAB_SAME_NATIVE',kind,arch,h)
print('PH_LAB_TWO_ABI_VERIFIED_NEVER_PUBLISH',p.name)
