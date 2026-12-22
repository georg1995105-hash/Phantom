import json,os,re,sys,subprocess as sp,shlex,time,statistics
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import private_upgrade as v,ci_network_handover as h,app_ab_probe as a
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37' and v.PKG=='xyz.wraithnet.phantom'
root=Path(os.environ['GITHUB_WORKSPACE'])
base='pro.veor.qa.mobility'
def probe(mode):
 r=sp.run(['adb','shell','am','instrument','-w','-r','-e','mode',mode,base+'/.Probe'],capture_output=True,timeout=140,text=True)
 assert r.returncode==0 and 'INSTRUMENTATION_CODE: -1' in r.stdout,'UID QA failed: '+str([x[:150]for x in r.stdout.splitlines() if 'fail=' in x or 'INSTRUMENTATION_CODE:' in x])
 if mode=='off': assert 'negative=pass' in r.stdout;return
 m=re.search(r'INSTRUMENTATION_RESULT: metric=([^\r\n]+)',r.stdout);assert m,'no measures';print('PH_STREAM',mode,m[1],flush=True);return dict(x.split('=') for x in m[1].split())
# Navigate by the *current* .75/.76 dashboard state, not the mere presence
# of the imported name (which can also be present in a list or dialog).
# See baseline Home dashboard semantics and the already successful official .75 path.
from xml.etree import ElementTree as ET
def uirows():
 path='/sdcard/qa-steady-ui.xml'  # disposable GitHub-hosted AVD only
 try:
  v.adb('shell','uiautomator','dump',path);data=v.adb('exec-out','cat',path)
  return [x.attrib for x in ET.fromstring(data[:data.rindex('</hierarchy>')+12]).iter('node')]
 except (ValueError,ET.ParseError,sp.SubprocessError):return []
def lbl(n):
 return [s.strip() for k in ('text','content-desc') for s in n.get(k,'').splitlines() if s.strip()]
def node(ns,*words):
 return next((n for n in ns if n.get('package')==v.PKG and any(s in words for s in lbl(n))),None)
def tap(n):
 p=[int(x) for x in re.findall(r'-?\d+',n.get('bounds',''))];assert len(p)==4 and p[0]<p[2] and p[1]<p[3];v.adb('shell','input','tap',str((p[0]+p[2])//2),str((p[1]+p[3])//2))
def dashboard(connecting):
 end=time.monotonic()+65;turned=False;home=False;pending=False;hint=set();last=()
 while time.monotonic()<end:
  ns=uirows();app=[n for n in ns if n.get('package')==v.PKG]
  allwords=[s for n in ns for s in lbl(n)];words=[s for n in app for s in lbl(n)]
  pkg=tuple(sorted({str(n.get('package')) for n in ns}))
  safe=tuple(sorted(x[:68] for x in words if x.startswith(('Подключ','Отключ','Вкладка ','Выбрать сервер','Файлы','Домой','Включ','Главная','Отмени','Позже','Не сейчас','Версия ','Доступ','Обнов','Разреш','Настрой','Импорт','Сохран','Добав','Продол','PersonalUpgrade')) and not any(c in x for c in ('/','@','?','='))))[:20]
  if (pkg,safe)!=last:print('PH_STREAM_UI',pkg,safe,flush=True);last=pkg,safe
  # Only close recognized notification request with Back on the isolated AVD,
  # never accept privileges, disable security or interact with an installer.
  if any(k in pkg for k in ('com.android.permissioncontroller','com.google.android.permissioncontroller')) and any('notification' in x.casefold() or 'уведомлен' in x.casefold() for x in allwords):
   assert 'notif' not in hint,'unexpected recurring permission request';hint.add('notif');v.adb('shell','input','keyevent','KEYCODE_BACK');continue
  if node(ns,'Позже','Не сейчас','Later','Not now') is not None and any(('0.3.76' in x or 'обновлен' in x.casefold()) for x in words):
   assert 'update' not in hint;hint.add('update');tap(node(ns,'Позже','Не сейчас','Later','Not now'));continue
  if 'com.android.vpndialogs' in pkg:
   controls=[n for n in ns if n.get('package')=='com.android.vpndialogs' and n.get('resource-id')=='android:id/button1' and n.get('enabled')=='true']
   if len(controls)==1:
    assert 'vpnConsent' not in hint,'Unexpected repeat VPN consent'
    hint.add('vpnConsent');tap(controls[0]);continue
  power=node(ns,'Подключить VPN');on=node(ns,'Отключить VPN');busy=node(ns,'Отменить подключение')
  if connecting and on is not None:
   if v.snapshot()[0].get('vpn_status')=='connected':return
  elif connecting and power is not None and not turned:tap(power);turned=True
  elif not connecting and power is not None and not h.tunnels():return
  elif not connecting and on is not None and not turned:tap(on);turned=True
  elif busy is None and not home and node(ns,'Вкладка Главная') is not None:tap(node(ns,'Вкладка Главная'));home=True
  elif not pending and node(ns,'PersonalUpgrade') is not None and node(ns,'Импортировать','Сохранить','Добавить') is not None:tap(node(ns,'Импортировать','Сохранить','Добавить'));pending=True
  time.sleep(.65)
 raise RuntimeError('No verified dashboard state at end: '+str(last))



assert re.fullmatch(r'emulator-[0-9]+',v.adb('get-serialno').strip()) and os.getenv('RUNNER_ENVIRONMENT')=='github-hosted'
def sh(*args):return sp.check_output(['adb','shell',*args],text=True,timeout=12).strip()
def off():
 x=sp.run(['adb','shell','am','instrument','-w','-r','-e','mode','off',base+'/.Probe'],capture_output=True,timeout=40,text=True)
 assert x.returncode==0 and 'negative=pass' in x.stdout and 'INSTRUMENTATION_CODE: -1' in x.stdout,'ENV: failed off-path control'
def transferred(label):
 x=sp.run(['adb','shell','am','instrument','-w','-r','-e','mode','life',base+'/.Probe'],capture_output=True,timeout=100,text=True)
 m=re.search(r'INSTRUMENTATION_RESULT: metric=([^\r\n]+)',x.stdout)
 assert x.returncode==0 and 'INSTRUMENTATION_CODE: -1' in x.stdout and m,'TUN ordinary UID control failed: '+str([k[:115] for k in x.stdout.splitlines() if 'fail=' in k])
 met=dict(k.split('=') for k in m[1].split()); assert int(met['bytes'])==12*1048576 and int(met['udp_rx'])>=6
 print('PH_LIFE_TRANSFER',label,'bytes',met['bytes'],'udp_rx',met['udp_rx'],'udp_tx',met['udp_tx'],flush=True)
def vpn_pid():
 x=sp.run(['adb','shell','pidof',v.PKG+':vpn'],capture_output=True,text=True,timeout=8)
 if x.returncode==1 and not x.stdout.strip():return None
 assert x.returncode==0 and re.fullmatch(r'[1-9][0-9]*',x.stdout.strip()),'ENV: expected one unique VPN service PID'
 return x.stdout.strip()
def idle():
 sh('dumpsys','battery','unplug');sh('input','keyevent','KEYCODE_SLEEP');time.sleep(2)
 sh('dumpsys','deviceidle','force-idle','deep')
 t=time.monotonic()+12
 while sh('dumpsys','deviceidle','get','deep')!='IDLE':
  assert time.monotonic()<t,'ENV: deep idle not reached';time.sleep(.4)
 assert re.search(r'mWakefulness=(Asleep|Dozing)',sh('dumpsys','power'),re.I),'ENV: screen-on deep idle is not the requested scenario'
def wake():
 sh('dumpsys','deviceidle','unforce');sh('dumpsys','battery','reset');sh('input','keyevent','KEYCODE_WAKEUP')
def background():
 rows=[x for x in sh('dumpsys','activity','activities').splitlines() if re.search(r'topResumedActivity=|mResumedActivity:|ResumedActivity:',x) and 'ActivityRecord{' in x]
 assert rows and not any(v.PKG+'/' in k for k in rows),'ENV: cannot establish Phantom UI remained in background'
for pkg in (v.PKG,base):
 assert sh('pm','list','packages',pkg)!='package:'+pkg,'fresh QA-only emulator required'
a.initial(h.WIFI);assert not h.short_probe()
a.install(str(root/'ipc-debug.apk'),False);a.install('qa-uid.apk',False);assert a.identity()['versionCode']=='103'
off()
# Ordinary Android VPN consent, only for this fresh AVD using the signed APK.
# Inherited fixtures import the single disposable loopback-backed test profile.
name='VLESS-XHTTP-REALITY';h.PEER_PATTERNS[name]=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),name)
v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
dashboard(True);first=v.active();transferred('before');orig=vpn_pid();assert orig and first[1]
sh('input','keyevent','KEYCODE_HOME');time.sleep(1);background()
assert sh('run-as',v.PKG,'id','-u').isdigit(),'Test-only debuggable process required'
sh('run-as',v.PKG,'touch','files/qa_once_076_resume')
def seen():
 c=sp.run(['adb','shell','run-as',v.PKG,'ls','files/qa_seen_076_resume'],stdout=sp.DEVNULL,stderr=sp.DEVNULL,timeout=8)
 return c.returncode==0
assert not seen()
# Only the disposable existing userdebug emulator. No appops, shell grant, force-stop, permission change or signing key.
assert re.fullmatch('[1-9][0-9]*',orig) and sh('su','0','cat','/proc/'+orig+'/cmdline').strip(chr(0))==v.PKG+':vpn'
sh('su','0','kill','-KILL',orig)
end=time.monotonic()+80;lost=False;last=('',False,'','');since_missing=None
while time.monotonic()<end:
 pid=vpn_pid();lost=lost or pid!=orig
 st,tun=v.snapshot();last=(st.get('vpn_status'),tun,st.get('vpn_requested'),st.get('vpn_running'))
 if seen() and last==('disconnected',False,'false','false') and st.get('vpn_last_profile_ref')==first[1]:
  if since_missing is None:since_missing=time.monotonic()
  if time.monotonic()-since_missing>=5:break
 else:since_missing=None
 time.sleep(.5)
assert lost and seen(),'ENV: one-time provider fault was not reached during cold reconstruction'
assert since_missing is not None and time.monotonic()-since_missing>=5,'NOT_REPRODUCED: request was not durably erased '+str(last)
background();print('PH_IPC_BASELINE confirmed=.76-source synthetic_faults=1 profile_intact=true previously_requested=true persisted_request_now=false without_STOP_or_revoke=true no_UI_restart=true',flush=True)
# Demonstrate this is NOT a permanent storage outage: real UI can read the original profile and connect again.
v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(True);second=v.active()
assert second[1]==first[1];transferred('reconnected_manually');dashboard(False)
end=time.monotonic()+20
while True:
 st,tun=v.snapshot()
 if not tun and st.get('vpn_requested')=='false' and st.get('vpn_running')=='false':break
 assert time.monotonic()<end,'Explicit stop did not persist';time.sleep(.4)
print('PH_IPC_BASELINE_PASS provider_healthy_after_fault=true same_profile_manual_reconnect=true explicit_stop=true controlled_debug_binary_not_release_APK',flush=True)

# The previous baseline on THIS installation lost vpn_requested above. It was explicitly stopped after manual recovery.
def identity():
 ids=sh('pm','list','packages','-U',v.PKG);idline=next((x for x in ids.splitlines() if x.startswith('package:'+v.PKG+' uid:')),None)
 ts=re.search(r'(?m)^\s*firstInstallTime=(.+)$',sh('dumpsys','package',v.PKG))
 assert idline and ts,'missing UID/firstInstallTime'
 return idline,ts[1].strip()
ident=identity()
v.adb('install','-r',str(root/'ipc-candidate.apk'))
assert ident==identity() and v.snapshot()[0].get('vpn_last_profile_ref')==first[1]
def connect_from_ui():
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(True)
 state=v.active();assert state[1]==first[1];sh('input','keyevent','KEYCODE_HOME');time.sleep(1);background();return state
def exists(name):
 return sp.run(['adb','shell','run-as',v.PKG,'ls','files/qa_'+name],stdout=sp.DEVNULL,stderr=sp.DEVNULL,timeout=8).returncode==0
def one(mode,expect_online):
 old=vpn_pid();assert old and sh('su','0','cat','/proc/'+old+'/cmdline').strip(chr(0))==v.PKG+':vpn'
 assert not exists('seen_076_'+mode)
 sh('run-as',v.PKG,'touch','files/qa_arm_076_'+mode)
 sh('su','0','kill','-KILL',old)
 end=time.monotonic()+80;consistent_since=None;lost=False;last=('',False,'','');matched=False
 while time.monotonic()<end:
  n=vpn_pid();lost=lost or n!=old;st,tun=v.snapshot()
  last=(st.get('vpn_status'),tun,st.get('vpn_requested'),st.get('vpn_running'))
  if expect_online:
   match=bool(n and n!=old and last==('connected',True,'true','true'))
  else:
   match=exists('handled_076_'+mode) and last==('disconnected',False,'false','false')
  if lost and exists('seen_076_'+mode) and st.get('vpn_last_profile_ref')==first[1] and match:
   if consistent_since is None:consistent_since=time.monotonic()
   if time.monotonic()-consistent_since>=(1 if expect_online else 6):matched=True;break
  else:consistent_since=None
  time.sleep(.45)
 assert matched,'Target outcome not observed mode='+mode+' observed='+str(last)
 background()
 if expect_online:
  _,ref=v.active();assert ref==first[1];transferred('candidate_autorecovered');background()
 else:off()
 print('PH_IPC_CANDIDATE_EVENT',mode,'real_provider_fault=1 same_profile=true no_UI_restart=true expected_online='+str(expect_online).lower(),flush=True)
connect_from_ui();one('auto',True)
one('stop',False)
connect_from_ui();one('revoke',False)
print('PH_IPC_CANDIDATE_PASS same_install=true same_UID=true no_clear_data=true synthetic_revoke_callback_no_OS_permission_changes=true',flush=True)
