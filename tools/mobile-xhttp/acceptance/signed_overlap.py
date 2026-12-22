#!/usr/bin/env python3
"""Real retained-old-underlay regression. Only the ephemeral AVD and local fixture.
Use downloaded previously signed packages; this test never builds, signs or publishes an APK.
"""
import json,os,re,shlex,subprocess as sp,threading,time
from pathlib import Path
import private_upgrade as v
import ci_network_handover as h
import app_ab_probe as a
import qa_android_uid_handover as u
def shell(*args,check=True):
 p=sp.run(['adb','shell',*args],capture_output=True,text=True,timeout=8)
 if check and p.returncode:raise AssertionError('ADB command failed: '+args[0])
 return p
def idline(n):
 rows=[x for x in v.adb('shell','dumpsys','connectivity').splitlines() if x.lstrip().startswith('NetworkAgentInfo{') and 'network{'+str(n)+'}' in x]
 return rows[0] if len(rows)==1 else ''
def one(label):
 tun=h.tunnels();assert len(tun)==1;old=h.wait_route(h.CELL,tun);interface=re.search(r'InterfaceName:\s*([^\s}\]]+)',idline(old[1]))
 assert interface and re.fullmatch(r'(?:radio|rmnet[a-zA-Z_]*|wwan|eth)[0-9]+',interface[1]),'No validated emulator cellular interface'
 interface=interface[1]; rule=['OUTPUT','-o',interface,'-p','tcp','-d','10.0.2.2','--dport','34103','-j','DROP']
 def ipt(op,check=True):return shell('su','0','iptables',op,*rule,check=check)
 assert ipt('-C',False).returncode==1,'Existing rule; do not alter'
 state={'armed':False,'old_observed':0,'old_missing':False,'changed':False,'dropped':0}
 stop=threading.Event();th=None
 def hits():
  ret=shell('su','0','iptables','-nvxL','OUTPUT').stdout.splitlines()
  rows=[r.split() for r in ret if 'DROP' in r and 'dpt:34103' in r and '10.0.2.2' in r and interface in r.split()]
  return int(rows[0][0]) if len(rows)==1 else -1
 orig_toggle,orig_wait=h.toggle,h.wait_for_change
 def break_old_and_switch(medium,value):
  assert (medium,value)==('wifi',True) and h.route()==old
  ipt('-I');state['armed']=True
  assert not h.short_probe() and h.route()==old and bool(idline(old[1])),'Old route did not demonstrably lose synthetic peer before switching'
  state['dropped']=hits();assert state['dropped']>0,'No observed dropped peer packet on old interface'
  orig_toggle(medium,value)
 def retained(before,target,tun_arg):
  nonlocal th
  assert before==old and target==h.WIFI and tun_arg==tun
  new=h.wait_route(h.WIFI,tun);assert new[1]!=old[1] and idline(old[1]),'OVERLAP_PRECONDITION: old Network disappeared'
  state['changed']=True
  def watch():
   t=time.monotonic()
   while not stop.is_set() or time.monotonic()-t<8.5:
    if not idline(old[1]) or h.route()!=new:state['old_missing']=True
    state['old_observed']+=1
    time.sleep(.28)
  th=threading.Thread(target=watch,daemon=True);th.start()
  return new
 h.toggle,h.wait_for_change=break_old_and_switch,retained
 try:
  result=a.check(label,h.CELL,h.WIFI);return result
 finally:
  h.toggle,h.wait_for_change=orig_toggle,orig_wait;stop.set()
  if th:th.join(18)
  if state['armed']:ipt('-D')
  print('PH_OVERLAP',label,'old_net',old[1],'dropped_old_packets',state['dropped'],'new_default',state['changed'],'old_presence_samples',state['old_observed'],'old_lost',state['old_missing'],flush=True)
  if state['changed']:assert th and not th.is_alive() and state['old_observed']>=8 and not state['old_missing'],'OVERLAP_PRECONDITION: did not retain both networks for 8.5s'
def main():
 if not __debug__:raise RuntimeError('Unoptimized verification required')
 assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted' and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37'
 assert v.PKG=='xyz.wraithnet.phantom' and 'package:'+v.PKG not in v.adb('shell','pm','list','packages',v.PKG).splitlines(),'Require fresh disposable AVD, never delete existing data'
 old=Path(os.environ['PHANTOM_ACCEPT_BASE_APK']);new=Path(os.environ['PHANTOM_ACCEPT_APK'])
 sha=os.environ['PHANTOM_ACCEPT_SHA256'];assert re.fullmatch('[a-f0-9]{64}',sha)
 for apk,want in [(old,'140a2e80876c9ab462c76cad95ef528ab5c54ac44e5618a1fcf2d9d7670d277d'),(new,sha)]:
  assert sp.check_output(['sha256sum',str(apk)],text=True).split()[0]==want
  cert=sp.check_output([os.environ['ANDROID_HOME']+'/build-tools/35.0.0/apksigner','verify','--print-certs',str(apk)],text=True)
  assert 'Signer #1 certificate SHA-256 digest: 86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca' in cert
 return retained_pair(old,new)
def retained_pair(old,new):
 previous=shell('settings','get','global','mobile_data_always_on').stdout.strip()
 assert previous in ('0','1','null','')
 try:
  shell('settings','put','global','mobile_data_always_on','1');a.initial(h.CELL);a.install(str(old),False);a.install('qa-uid.apk',False)
  oid=a.identity();assert oid['versionCode']=='102';shell('appops','set',v.PKG,'ACTIVATE_VPN','allow')
  uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),'VLESS-XHTTP')
  v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#RetainedUnderlay']))
  v.ui('RetainedUnderlay');v.ui('Подключить VPN',click=True);v.ui('Подключено');profile=v.active()[1];shell('input','keyevent','KEYCODE_HOME')
  baseline=one('old_overlap')
  v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('Отключить VPN',click=True);v.ui('Подключить VPN')
  a.initial(h.CELL);a.install(str(new));nid=a.identity();assert nid['versionCode']=='103'
  assert all(oid[k]==nid[k] for k in ('appId','userId','firstInstallTime','dataDir'))
  v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('RetainedUnderlay');v.ui('Подключить VPN',click=True);v.ui('Подключено');assert v.active()[1]==profile;shell('input','keyevent','KEYCODE_HOME')
  result=one('new_overlap');print('PH_OVERLAP_RESULT',baseline['udp'],result['udp'],flush=True)
  bins=re.search(r'bins8=\[([0-9, ]+)\]',result['udp']);assert bins and min(map(int,bins[1].split(',')[2:]))>=8 and result['fresh'].startswith('http=ok udp=ok:'),'Known overlap retained but original ordinary socket did not keep receiving'
 finally:
  if previous in ('','null'):shell('settings','delete','global','mobile_data_always_on')
  else:shell('settings','put','global','mobile_data_always_on',previous)
if __name__=='__main__':main()
