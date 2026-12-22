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

def attach(arm,init):
 v.adb('shell','am','start','-W','-n',v.ACTIVITY) if not init else None
 dashboard(True)
 active=v.active()[1];assert active
 v.adb('shell','input','keyevent','KEYCODE_HOME')
 route=h.wait_route(h.WIFI);tun=h.tunnels();assert len(tun)==1 and h.short_probe(),'missing lab route'
 vals=[probe(arm+'_set'+str(n+1)) for n in range(3)]
 assert h.route() and h.route()[0]==h.WIFI and h.tunnels()==tun and v.active()[1]==active,'route/profile changed'
 return active,vals
def disconnect():
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(False)
for p in (v.PKG,base):
 assert v.adb('shell','pm','list','packages',p).strip()!='package:'+p,'expected blank disposable AVD'
a.initial(h.WIFI);assert not h.short_probe()
a.install(str(root/'old.apk'),False);a.install('qa-uid.apk',False);probe('off')
oldid=a.identity();assert oldid['versionCode']=='102'
v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
name='VLESS-XHTTP-REALITY';h.PEER_PATTERNS[name]=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),name)
v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
oldprofile,old=attach('v075',True);disconnect();probe('off')
a.install(str(root/'new.apk'));nid=a.identity();assert nid['versionCode']=='103' and all(nid[k]==oldid[k] for k in ('appId','userId','firstInstallTime','dataDir'))
nprofile,new=attach('v076',False);assert nprofile==oldprofile
for field in ('goodput_Mbps','seg_p50_ms','seg_p95_ms','seg_max_ms','read_gap_max_ms','over_1s'):
 a1=statistics.median(float(v[field]) for v in old);a2=statistics.median(float(v[field]) for v in new)
 print('PH_STREAM_COMPARE',field,'old',a1,'new',a2,'new_over_old',round(a2/a1,3) if a1 else None)
print('PH_STREAM_END completed three independent measurement sets per version on same active WiFi, same saved profile, local authenticated peer, repeated requests on each connection. NO handset, CDN, actual HLS player, real SIM or bitrate adaptation.')
