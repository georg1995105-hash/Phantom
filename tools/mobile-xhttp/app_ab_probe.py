#!/usr/bin/env python3
"""Same disposable Android install before/after, no provider account or authentic traffic."""
import json,re,secrets,shlex,subprocess as sp,time,threading,concurrent.futures,sys
from pathlib import Path
import private_upgrade as v
import ci_network_handover as h
import qa_android_uid_handover as u
pkg=u.pkg
def install(f,upgrade=True):
 sp.run(['adb','install']+(['-r'] if upgrade else [])+[f],check=True,timeout=185)
def initial(target):
 h.toggle('data',True);h.toggle('wifi',target==h.WIFI)
 h.wait_route(target)
def identity():
 a=v.adb('shell','dumpsys','package',v.PKG);out={}
 for k in ('userId','appId','firstInstallTime','dataDir','versionCode'):
  m=re.search(r'(?:^|\s)'+k+r'=([^\n]+)',a);out[k]=(m[1].strip() if k=='firstInstallTime' else m[1].strip().split(' ')[0]) if m else None
 assert out['firstInstallTime'] and (out['userId'] or out['appId']) and out['dataDir'];return out
def ready():
 end=time.monotonic()+14
 while not h.short_probe():
  assert time.monotonic()<end,'No fresh TCP through VPN before fixture';time.sleep(.20)
def check(stage,source,target,hold=False):
 tun=h.tunnels();anchor,profile=v.active();assert len(tun)==1 and profile
 before=h.wait_route(source,tun); ready(); token=secrets.token_hex(16);h.control('Start',token);pre=u.workers()
 app=sp.Popen(['adb','shell','am','instrument','-w','-r','-e','token',token,'-e','bind','no',pkg+'/.Probe'],stdout=sp.PIPE,stderr=sp.STDOUT,text=True)
 stop=threading.Event()
 try:
  end=time.monotonic()+43
  while not (h.control('Ready',token) and u.appfile('down',token) and u.appfile('udp',token)):
   assert app.poll() is None,'Ordinary Android fixture exited before all established'
   assert time.monotonic()<end,'Precondition: original upload/download and UDP did not all become active'
   time.sleep(.12)
  entry=h.physical_entry_payloads()
  with concurrent.futures.ThreadPoolExecutor(1) as pool:
   guard=pool.submit(h.check_direct_path,stop)
   try:
    start=time.monotonic()
    if not hold:
     h.toggle('wifi',target==h.WIFI);after=h.wait_for_change(before,target,tun);assert after!=before
    else:after=before
    physical_ms=round((time.monotonic()-start)*1000)
    h.control('Release',token);v.adb('shell','run-as',pkg,'touch','files/go'+token)
    tail,_=app.communicate(timeout=90)
   finally:stop.set()
   samples=guard.result(timeout=8)
  out={m[1]:m[2] for l in tail.splitlines() if (m:=re.fullmatch(r'INSTRUMENTATION_RESULT: (identity|streams|udp|fresh|events|end|pass|error)=(.*)',l))}
  print('PH_AB',stage,source,target,'physical_ms',physical_ms,'direct_samples',samples,'same_tun',h.tunnels()==tun,'same_workers',pre==u.workers(),flush=True)
  for k in ('identity','streams','udp','fresh','error'):print('PH_AB_'+k.upper(),stage,out.get(k,'-')[:320],flush=True)
  assert 'error' not in out and out.get('identity','').startswith('ordinary_uid:') and 'vpn,' in out['end']
  assert h.physical_entry_payloads()==entry and h.tunnels()==tun and h.route()==after and v.active()==(anchor,profile),'direct leak or tunnel/session recreation'
  assert pre==u.workers(),'unexpected worker reset';return out
 finally:
  stop.set()
  if app.poll() is None:app.kill();app.wait()
def main():
 assert v.PKG=='xyz.wraithnet.phantom' and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
 source,target=(h.CELL,h.WIFI) if sys.argv[1]=='cell-wifi' else (h.WIFI,h.CELL);assert sys.argv[1] in ('cell-wifi','wifi-cell')
 # Two INDEPENDENT pairs on this disposable AVD. Never unregister, clear or
 # uninstall the app BETWEEN baseline and candidate within either pair.
 for name in (v.PKG,pkg):
  if v.adb('shell','pm','list','packages',name).strip()=='package:'+name:
   sp.run(['adb','uninstall',name],check=True,timeout=45)
 initial(source);assert not h.short_probe();install('signed/old-lab.apk',False);install('qa-uid.apk',False)
 oldid=identity();assert oldid['versionCode']=='104';v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
 uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),'VLESS-XHTTP')
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 v.ui('PersonalUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено');_,profile=v.active();v.adb('shell','input','keyevent','KEYCODE_HOME')
 baseline=check('stable104',source,target)
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('Отключить VPN',click=True);v.ui('Подключить VPN')
 initial(source);install('signed/new-lab.apk');newid=identity();assert newid['versionCode']=='104'
 assert all(oldid[k]==newid[k] for k in ('userId','appId','firstInstallTime','dataDir')),'installation identity/UID changed'
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('PersonalUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено');assert v.active()[1]==profile,'saved profile changed';v.adb('shell','input','keyevent','KEYCODE_HOME')
 improved=check('fix104',source,target);continuity=check('fresh_transfer_after_fix104',target,target,True)
 m=re.search(r'post=(\d+) .*first_after_gate_ms=(-?\d+)',improved['udp']);assert m and int(m[1])>=5 and 0<=int(m[2])<=2000,'Original UDP socket did not get timely fresh post-handover echoes'
 assert improved['fresh'].startswith('http=ok udp=ok:') and continuity.get('pass')=='true','New app transfers or controls failed after handover'
 for direction in ('download','upload'):
  if direction+'=ok:1048576' in baseline['streams']:assert direction+'=ok:1048576' in improved['streams'],'candidate regressed a surviving '+direction
 print('PH_AB_VERIFIED same install and profile, strict UDP and fresh bidirectional transfer. Physical handset and WhatsApp not used.',flush=True)
if __name__=='__main__':main()
