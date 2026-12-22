"""Real ordinary Android application UID, default sockets and explicit VPN sockets as an independent control."""
import os,json,re,secrets,shlex,subprocess as sp,time
from pathlib import Path
import private_upgrade as v
import ci_network_handover as h
pkg='pro.veor.qa.mobility'
def appfile(op,key):
 return sp.run(['adb','shell','run-as',pkg,'test','-f','files/'+op+key],capture_output=True,timeout=5).returncode==0
def workers():
 raw=v.adb('shell','ps','-A','-o','NAME,PID')
 return sorted({tuple(l.split()) for l in raw.splitlines() if re.fullmatch(r'xyz\.wraithnet\.phantom(?::[a-zA-Z0-9_]+)?\s+\d+',l.strip())})
def main():
 assert v.PKG=='xyz.wraithnet.phantom' and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
 for apk in ('signed/Phantom.apk','qa-uid.apk'):sp.run(['adb','install','-r',apk],check=True,timeout=180)
 h.toggle('data',True);h.toggle('wifi',True);h.wait_route(h.WIFI);assert not h.short_probe()
 v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
 uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),os.environ['PHANTOM_QA_TRANSPORT'])
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 v.ui('PersonalUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено');since,profile=v.active();tun=h.tunnels()
 assert len(tun)==1;v.adb('shell','input','keyevent','KEYCODE_HOME')
 failed=[]
 for source,target,mode in ((h.CELL,h.WIFI,'no'),(h.WIFI,h.CELL,'no')):
  h.toggle('data',True);h.toggle('wifi',source==h.WIFI);before=h.wait_route(source,tun);assert h.short_probe()
  token=secrets.token_hex(16);h.control('Start',token);pre=workers()
  proc=sp.Popen(['adb','shell','am','instrument','-w','-r','-e','token',token,'-e','bind',mode,pkg+'/.Probe'],stdout=sp.PIPE,stderr=sp.STDOUT,text=True)
  try:
   end=time.monotonic()+42
   while not (h.control('Ready',token) and appfile('down',token) and appfile('udp',token)):
    if proc.poll() is not None:
     safe=[l for l in proc.stdout.read().splitlines() if l.startswith('INSTRUMENTATION_RESULT: error=')];raise AssertionError('ordinary UID setup '+str(safe))
    assert time.monotonic()<end,'Regular UID could not open all three TUN flows before handover'
    time.sleep(.15)
   t0=time.monotonic();h.toggle('wifi',target==h.WIFI);after=h.wait_for_change(before,target,tun);t1=time.monotonic()
   h.control('Release',token);v.adb('shell','run-as',pkg,'touch','files/go'+token)
   tail,_=proc.communicate(timeout=76)
   out={m[1]:m[2] for l in tail.splitlines() if (m:=re.fullmatch(r'INSTRUMENTATION_RESULT: (identity|streams|udp|fresh|events|end|pass|error)=(.*)',l))}
   post=workers();print('PH_UID',source,target,mode,'physical_ms',round((t1-t0)*1000),'same_tun',h.tunnels()==tun,'same_workers',pre==post,'workers_before',pre,'workers_after',post,flush=True)
   for k in ('identity','streams','udp','fresh','events','end','pass','error'):print('PH_UID_'+k.upper(),mode,out.get(k,'-')[:480],flush=True)
   assert out.get('identity','').startswith('ordinary_uid:') and h.tunnels()==tun
   if out.get('pass')!='true':failed.append((source,target,mode))
  finally:
   if proc.poll() is None:proc.kill();proc.wait()
 assert not failed,'Ordinary Android flow regression in modes '+str(failed)
if __name__=='__main__':main()
