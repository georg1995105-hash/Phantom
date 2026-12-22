from pathlib import Path
import shutil
q=Path('fixture/scripts/ci_protocol_peers.py');s=q.read_text();old='    def do_GET(self):\n';assert s.count(old)==1
s=s.replace(old,old+'''        if self.path == "/qa-stream-segment":
            self.protocol_version = "HTTP/1.1"
            self.close_connection = False
            self.send_response(200)
            self.send_header("Content-Length", "1048576")
            self.send_header("X-Test-Peer", "synthetic-076")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            chunk = b"Z" * 65536
            for i in range(16):
                self.wfile.write(chunk)
            return
''')
compile(s,str(q),'exec');q.write_text(s)
shutil.copyfile('qa/steady076/Probe.java','fixture/scripts/qa_android_uid/Probe.java')
shutil.copyfile('tools/mobile-xhttp/app_ab_probe.py','fixture/scripts/app_ab_probe.py')
shutil.copyfile('qa/steady076/run.py','fixture/scripts/steady076.py')

# Read the actual signed payloads on the same hosted runner, after pinned hash/signer checks.
import zipfile,hashlib,subprocess as sp,os,tempfile,re
def digest(b):return hashlib.sha256(b).hexdigest()
catalog={};build={};assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
for tag,path in [('075','old.apk'),('076','new.apk')]:
 with zipfile.ZipFile(path) as z, tempfile.TemporaryDirectory() as td:
  cat={};catalog[tag]=cat;meta={};build[tag]=meta
  for n in z.namelist():
   if n.startswith('lib/') and n.endswith('.so'):
    b=z.read(n);cat[n]=digest(b)
    if n.startswith('lib/x86_64/'):
     dst=Path(td)/Path(n).name;dst.write_bytes(b)
     rr=sp.run(['go','version','-m',str(dst)],capture_output=True,text=True,timeout=15)
     ls=rr.stdout.splitlines();info={'go':'unknown','flags':{},'deps':{}}
     if ls:
      m=re.search(r': (go[0-9][^ ]*)$',ls[0]);info['go']=m.group(1) if m else 'unknown'
      for l in ls[1:]:
       f=l.strip().split()
       if len(f)>2 and f[0] in ('dep','mod'):info['deps'][f[1]]=f[2]
       if len(f)>1 and f[0]=='build' and '=' in f[1]:
        k,v=f[1].split('=',1)
        if k in ('-compiler','-buildmode','GOOS','GOARCH','GOAMD64','CGO_ENABLED','GOEXPERIMENT'):info['flags'][k]=v
     meta[n]=info
 keys=sorted(k for k in cat if k.startswith('lib/x86_64/'));print('PH_NATIVE',tag,'x86_64',[(k,cat[k]) for k in keys],flush=True)
for path in sorted(set(build['075'])|set(build['076'])):
 a=build['075'].get(path,{});b=build['076'].get(path,{})
 if not a or not b:print('PH_NATIVE_LIB_DIFFERENT_SET',path);continue
 if a['go']=='unknown' and b['go']=='unknown':continue
 adep=a['deps'];bdep=b['deps'];changes=[k for k in sorted(adep.keys()|bdep.keys()) if adep.get(k)!=bdep.get(k)]
 print('PH_NATIVE_META',path,a['go'],b['go'],'flags',a['flags'],b['flags'],'deps counts',len(adep),len(bdep),'changed',len(changes),'changes',[(k,adep.get(k),bdep.get(k)) for k in changes[:12]],flush=True)
for abi in ('arm64-v8a','armeabi-v7a','x86','x86_64'):
 ks=[k for k in sorted(catalog['075'].keys()|catalog['076'].keys()) if k.startswith('lib/'+abi+'/')]
 print('PH_NATIVE_COMPARE',abi,len(ks),'changed',[Path(k).name for k in ks if catalog['075'].get(k)!=catalog['076'].get(k)],flush=True)
