#!/usr/bin/env python3
"""Normalize ZIP metadata of *our new unsigned* gomobile output, not a signed APK.
Content bytes of Java classes/assets/ELFs stay unchanged. Pin per-ABI evidence.
"""
import hashlib,io,os,pathlib,re,stat,sys,zipfile
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
file=Path(sys.argv[1]); abis={'arm64-v8a','armeabi-v7a','x86','x86_64'}
def digest(b):return hashlib.sha256(b).hexdigest()
def norm(z,jar=False):
 out=io.BytesIO()
 with zipfile.ZipFile(out,'w') as w:
  names=z.namelist();assert len(names)==len(set(names))
  for name in sorted(names):
   assert name and not name.startswith('/') and '\\' not in name and '..' not in pathlib.PurePosixPath(name).parts
   if name.endswith('/'):continue
   info=z.getinfo(name);assert not stat.S_ISLNK(info.external_attr>>16) and info.file_size<500_000_000
   assert not re.fullmatch(r'META-INF/[^/]+\.(SF|RSA|DSA|EC)',name,re.I),'Do not rewrite a signed archive'
   b=z.read(name)
   if name=='classes.jar' and not jar:
    with zipfile.ZipFile(io.BytesIO(b)) as sub:b=norm(sub,True)
   i=zipfile.ZipInfo(name,(2020,1,1,0,0,0));i.create_system=3;i.external_attr=(0o100644<<16);i.compress_type=zipfile.ZIP_STORED
   w.writestr(i,b)
 return out.getvalue()
with zipfile.ZipFile(file) as z:
 libs={n.split('/')[1]:n for n in z.namelist() if re.fullmatch('jni/[^/]+/libgojni.so',n)};assert set(libs)==abis
 for abi,name in sorted(libs.items()):
  b=z.read(name);assert b.startswith(b'\x7fELF');print('PH_UNIVERSAL_SO',abi,digest(b))
 data=norm(z)
with zipfile.ZipFile(io.BytesIO(data)) as z:
 assert z.read('classes.jar').startswith(b'PK');assert all(z.read(n).startswith(b'\x7fELF') for n in libs.values())
tmp=file.with_suffix('.canonical');tmp.write_bytes(data);os.replace(tmp,file)
h=digest(data);print('PH_UNIVERSAL_AAR',h,len(data))
with open(os.environ['GITHUB_OUTPUT'],'a') as f:print('aar='+h,file=f)
