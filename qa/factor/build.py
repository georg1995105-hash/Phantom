import os,subprocess as sp,zipfile,hashlib,shutil,re,tempfile,sys,json
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
root=Path(os.environ['GITHUB_WORKSPACE']).resolve();tmp=Path(os.environ['RUNNER_TEMP']).resolve()
prod=root/'shell-src';sdk=Path(os.environ['ANDROID_HOME']);base=tmp/'factor-qa';base.mkdir(exist_ok=True);assert shutil.disk_usage(base).free>4*1024**3,'insufficient disposable runner free disk'
native='jni/x86_64/libgojni.so';appnative='lib/x86_64/libgojni.so'
def sha(b):return hashlib.sha256(b).hexdigest()
def run(args,cwd=None,env=None):sp.run([str(x) for x in args],cwd=cwd,env=env,check=True)
def out(args,cwd=None,env=None):return sp.check_output([str(x) for x in args],cwd=cwd,env=env,text=True,timeout=60).strip()
def fetch(url,p,d):
 run(['curl','-fsSL','--retry','2','--proto','=https','--proto-redir','=https',url,'-o',p]);assert sha(p.read_bytes())==d
def catalog(p):return {k:sha(z.read(k)) for z in [zipfile.ZipFile(p)] for k in z.namelist() if not k.endswith('/')}
go3=Path(os.environ['PH_GO3']);go4=Path(os.environ['PH_GO4']);assert out([go3/'bin/go','version']).split()[2]=='go1.27.3' and out([go4/'bin/go','version']).split()[2]=='go1.27.4'
assert out(['git','rev-parse','HEAD'],prod)=='7df65131f00b121a306e5e4a5e28dc999207aa32'
stock=base/'upstream.aar';fetch('https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.11.9/libv2ray.aar',stock,'cdfef146218233a31a8b52c8b1016557730d3b63fc121d4c84cacea50e669155')
assert (prod/'app/libs/libbox-minimal.aar').is_file() and (prod/'app/build/generated/nativeAssets/native-provenance.json').is_file(),'Existing sing-box restore required; no new all-ABI build'
recipe=sha(b''.join((prod/'scripts'/n).read_bytes() for n in ('build_libbox_minimal.sh','isolate_libbox_aar.py','patch_sing_android_386.py')))
manifest=json.loads((prod/'app/build/generated/nativeAssets/native-provenance.json').read_text())
assert manifest['recipe_sha256']==recipe and manifest['aar_sha256']==sha((prod/'app/libs/libbox-minimal.aar').read_bytes()),'cache invalid; STOP rather than native rebuild'
with zipfile.ZipFile(prod/'app/libs/libbox-minimal.aar') as z:assert sha(z.read('jni/x86_64/libbox.so'))=='e4c7f6a064b90ca5bdfc1c58bfd22965468e9b94daee28d07d57bb871196613f','unchanged cached sing-box'
asset=prod/'app/src/main/assets';asset.mkdir(exist_ok=True,parents=True)
for nm,d in [('geoip.dat','304ac8a1cbcc8166e4f5a4f32955e4d0fb77a1bd713583e371b30ee27f3659d8'),('geosite.dat','269f7740e328b592376ea99f2adb12f83d5bc17b024e584c8a7b3706ba5c789d')]:
 fetch('https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/202611152204/'+nm,asset/nm,d)
key=base/'lab.p12';run(['keytool','-genkeypair','-alias','lab','-keystore',key,'-storetype','PKCS12','-storepass','local-test-only','-keypass','local-test-only','-keyalg','RSA','-keysize','2048','-dname','CN=Ephemeral Performance QA','-validity','2'])
allcats={};records={};bindings={};ndk=sdk/'ndk/29.0.14206865';assert ndk.is_dir()
for case,go,patch in [('U3',go3,False),('U4',go4,False),('P4',go4,True)]:
 d=base/case;d.mkdir();c=d/'core';l=d/'lite'
 for dst,sr,rev in [(c,'pinned-core','676eaf66f8f05d4d558ee7a74b4736623d3feeb9'),(l,'pinned-lite','b5a377087e74eaa34e86718710b04c50f4b767f5')]:
  run(['git','worktree','add','--detach',dst,rev],root/sr);assert out(['git','rev-parse','HEAD'],dst)==rev
 if patch:run(['python3',prod/'tools/mobile-xhttp/native/apply.py',c,l],prod)
 else:
  # Offline negative control only. Keep the Go/Java ABI of the 0.3.76 shell the same.
  # No upstream TUN/dialer changes in U3/U4. No handover occurs in this test.
  (l/'libv2ray_mobility.go').write_text('package libv2ray\nfunc (x *CoreController) PhysicalXHTTPHandover() {}\n')
 bindir=d/'bin';bindir.mkdir();cache=base/('gocache-'+go.name);cache.mkdir(exist_ok=True)
 env=dict(os.environ,GOROOT=str(go),GOBIN=str(bindir),PATH=str(bindir)+':'+str(go/'bin')+':'+os.environ['PATH'],GOTOOLCHAIN='local',GOCACHE=str(cache),GOMAXPROCS='2',ANDROID_NDK_HOME=str(ndk),SOURCE_DATE_EPOCH='1577836800',TZ='UTC',LC_ALL='C',LANG='C')
 assert out(['go','env','GOVERSION'],env=env)==('go1.27.3' if case=='U3' else 'go1.27.4')
 with zipfile.ZipFile(stock) as z:
  for n in z.namelist():
   if n.startswith('assets/') and not n.endswith('/'):
    p=Path(n).relative_to('assets');assert '..' not in p.parts and not p.is_absolute();dst=l/'assets'/p;dst.parent.mkdir(parents=True,exist_ok=True);dst.write_bytes(z.read(n))
 v='v0.0.0-20261011034528-197770444867'
 def cmd(a):run(a,l,env)
 cmd(['go','mod','edit','-replace=github.com/xtls/xray-core='+str(c)])
 cmd(['go','install','golang.org/x/mobile/cmd/gomobile@'+v]);cmd(['go','install','golang.org/x/mobile/cmd/gobind@'+v]);cmd(['gomobile','init']);cmd(['go','mod','tidy']);cmd(['go','mod','verify'])
 m=sp.check_output(['go','list','-m','-json','all'],cwd=l,env=env,text=True);import json
 dec=json.JSONDecoder();deps=[]
 while m.strip():
  obj,i=dec.raw_decode(m.lstrip());m=m.lstrip()[i:];deps.append((obj['Path'],obj.get('Version'),obj.get('Sum')))
 deps.sort()
 records[case]=deps;assert case=='U3' or records['U3']==deps
 aar=prod/'app/libs/libv2ray.aar';env['GOFLAGS']='-p=2 -buildvcs=false'
 cmd(['gomobile','bind','-target=android/amd64','-androidapi','24','-trimpath',"-ldflags=-s -w -buildid= -checklinkname=0",'-o',aar,'./'])
 with zipfile.ZipFile(aar) as z:
  assert [k for k in z.namelist() if k.startswith('jni/') and k.endswith('.so')]==[native];elf=z.read(native);(d/'engine.so').write_bytes(elf);jar=d/'classes.jar';jar.write_bytes(z.read('classes.jar'))
 assert 'physicalXHTTPHandover()' in out(['javap','-classpath',jar,'libv2ray.CoreController'])
 # Generated Java debug line tables may differ between the no-op Go stub and real Go method.
 # Require *executable* Java, descriptors, native method set and JNI exports to match before reusing one JAR.
 with zipfile.ZipFile(jar) as z:
  classes=sorted(k[:-6].replace('/','.') for k in z.namelist() if k.endswith('.class'))
  assert classes
 code=out(['javap','-classpath',jar,'-p','-s','-c','-constants',*classes])
 def bytecode_line(x):
  lhs,sep,rhs=x.strip().partition('//')
  return ' '.join(re.sub(r'#\d+','#N',lhs).split())+sep+rhs.strip()
 code='\n'.join(bytecode_line(x) for x in code.splitlines() if x.strip() and not x.startswith('Compiled from '))
 nm=ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm'
 syms=sorted(t.split()[-1] for t in out([nm,'-D','--defined-only',d/'engine.so']).splitlines() if t.split() and (t.split()[-1].startswith('Java_') or t.split()[-1]=='JNI_OnLoad'));assert syms and classes
 bindings[case]=(classes,code,syms)
 if case=='U3':
  commonaar=base/'common.aar';shutil.copyfile(aar,commonaar)
 else:
  cc,xc,nc=bindings['U3']
  if (classes,code,syms)!=(cc,xc,nc):
   from difflib import unified_diff
   print('PH_FACTOR_BINDING_MISMATCH','classlist',classes==cc,'JNI symbols',syms==nc,'Java code',code==xc,'first opcode/descriptor diffs',[l[:180] for l in unified_diff(xc.splitlines(),code.splitlines()) if l.startswith(('+','-'))][:12],flush=True)
   raise RuntimeError('Cannot make a faithful single-ELF comparison using these generated wrappers')
  # The AAR is locally freshly compiled, not an official signed APK. Source APK is assembled normally after this.
  with zipfile.ZipFile(commonaar) as zin,zipfile.ZipFile(aar,'w') as zout:
   for item in zin.infolist():zout.writestr(item,elf if item.filename==native else zin.read(item.filename))
 with zipfile.ZipFile(aar) as zz,zipfile.ZipFile(commonaar) as cz:
  assert zz.namelist()==cz.namelist() and all(zz.read(k)==cz.read(k) for k in cz.namelist() if k!=native) and zz.read(native)==elf
 print('PH_FACTOR_BINDINGS',case,'same class/bytecode/API and JNI exports',len(classes),len(syms),flush=True)
 run(['bash','gradlew','-PnativeSmoke=true','--no-daemon','--max-workers=1',':app:assembleRelease'],prod)
 unsigned=prod/'app/build/outputs/apk/release/app-release-unsigned.apk';built=base/(case+'.apk')
 with zipfile.ZipFile(unsigned) as z:
  so=[k for k in z.namelist() if k.startswith('lib/') and k.endswith('.so')];assert all(k.startswith('lib/x86_64/') for k in so) and appnative in so and sha(z.read(appnative))==sha(elf) and sha(z.read('lib/x86_64/libbox.so'))=='e4c7f6a064b90ca5bdfc1c58bfd22965468e9b94daee28d07d57bb871196613f'
 allcats[case]=catalog(unsigned)
 if case!='U3':
  assert allcats[case].keys()==allcats['U3'].keys()
  diff=[k for k in allcats[case] if allcats[case][k]!=allcats['U3'][k]]
  assert diff==[appnative],('not a controlled single ELF delta',diff)
 signer=sdk/'build-tools/35.0.0/apksigner'
 run([signer,'sign','--ks',key,'--ks-key-alias','lab','--ks-pass','pass:local-test-only','--out',built,unsigned])
 cert=out([signer,'verify','--print-certs',built]);line=next(x for x in cert.splitlines() if 'Signer #1 certificate SHA-256 digest:' in x)
 assert '86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca' not in line
 if case=='U3':commoncert=line
 else:assert line==commoncert
 print('PH_FACTOR_BUILD',case,'Go',out(['go','env','GOVERSION'],env=env),'overlay',patch,'x86 engine',sha(elf),'all other APK entries and QA certificate same; no official APK modified','module_count',len(deps),flush=True)
 if case=='U3':shutil.rmtree(cache)
for cc in base.glob('gocache-*'):
 if cc.is_dir():shutil.rmtree(cc)
print('PH_FACTOR_MATCH',allcats['P4'][appnative]=='8f5b1795007c9d419bf9d7e9d45ee2aace4b279420a13b6deba8cf6c60b72d1f','P4 equals signed 076 x86_64 from previous verified artifact; U3 includes deliberate QA-only ABI shim and is not official .75',flush=True)
