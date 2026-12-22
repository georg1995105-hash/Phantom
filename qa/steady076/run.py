import json,os,re,sys,subprocess as sp,shlex,time,statistics
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import private_upgrade as v,ci_network_handover as h,app_ab_probe as a
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37' and v.PKG=='xyz.wraithnet.phantom'
root=Path(os.environ['GITHUB_WORKSPACE'])
base='pro.veor.qa.mobility'
phase=[]
def probe(mode):
 r=sp.run(['adb','shell','am','instrument','-w','-r','-e','mode',mode,base+'/.Probe'],capture_output=True,timeout=140,text=True)
 assert r.returncode==0 and 'INSTRUMENTATION_CODE: -1' in r.stdout,'UID QA failed: '+str([x[:150]for x in r.stdout.splitlines() if 'fail=' in x or 'INSTRUMENTATION_CODE:' in x])
 if mode=='off': assert 'negative=pass' in r.stdout;return
 p=re.search(r'INSTRUMENTATION_RESULT: phase=([^\r\n]+)',r.stdout);assert p,'no phase results'
 rows=[[float(a) for a in b.split(':')] for b in p[1].split(';') if b.strip()];assert len(rows)==12 and [(int(x[0]),int(x[1])) for x in rows]==[(u,i) for u in range(3) for i in range(4)]
 for x in rows:
  assert len(x)==10 and all(z>=0 for z in x) and abs(sum(x[2:9])-x[9])<0.15 and (x[1]==0 or x[2]==0)
  phase.append((mode,x))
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


def cpu():
 try:
  ps=v.adb('shell','ps','-A','-o','PID,NAME')
  pids=[int(a[0]) for l in ps.splitlines() if len(a:=l.split())==2 and a[0].isdigit() and (a[1]==v.PKG or a[1].startswith(v.PKG+':'))]
  if not pids:return {}
  counts={}
  for p in pids:
   raw=v.adb('shell','cat','/proc/'+str(p)+'/stat').strip()
   if ')' not in raw:return {}
   t=raw.split(')')[-1].split()
   counts[(p,int(t[19]))]=int(t[11])+int(t[12])
  return counts
 except Exception:return {}
def take(arm):
 dashboard(True)
 active=v.active()[1];assert active
 v.adb('shell','input','keyevent','KEYCODE_HOME')
 h.wait_route(h.WIFI);tun=h.tunnels();assert len(tun)==1 and h.short_probe()
 r=[];c=cpu();start=time.monotonic()
 for n in range(3):r.append(probe(arm+'_set'+str(n+1)))
 dur=time.monotonic()-start;end=cpu()
 if c and end.keys()==c.keys():
  print('PH_STREAM_CPU',arm,'delta_app_cpu_ticks',sum(end[k]-c[k] for k in c),'wall_s',round(dur,2),'includes TCP/UDP/measurement driver waits; not pure datapath',flush=True)
 else:print('PH_STREAM_CPU',arm,'unavailable',flush=True)
 assert h.route() and h.route()[0]==h.WIFI and h.tunnels()==tun and v.active()[1]==active,'route/profile changed'
 return r
assert re.fullmatch(r'emulator-[0-9]+',v.adb('get-serialno').strip()) and os.getenv('RUNNER_ENVIRONMENT')=='github-hosted'
for p in (v.PKG,base):
 assert v.adb('shell','pm','list','packages',p).strip()!='package:'+p,'expected blank disposable AVD'
a.initial(h.WIFI);assert not h.short_probe()
a.install('qa-uid.apk',False)
name='VLESS-XHTTP-REALITY';h.PEER_PATTERNS[name]=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),name)

periods=[('A1',75),('B1',76),('B2',76),('A2',75)]
res={75:[],76:[]}
for step,ver in periods:
 assert v.adb('shell','pm','list','packages',v.PKG).strip()!='package:'+v.PKG,'expected fresh arm'
 assert not h.tunnels()
 a.install(str(root/('old.apk' if ver==75 else 'new.apk')),False);assert a.identity()['versionCode']==str(ver+27)
 probe('off')
 v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 arm=step+'_v0'+str(ver);res[ver].extend(take(arm))
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(False);probe('off')
 # Blank AVD established before first install. This package was installed solely by this loop.
 assert v.PKG=='xyz.wraithnet.phantom' and re.fullmatch(r'emulator-[0-9]+',v.adb('get-serialno').strip()) and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and os.environ['RUNNER_ENVIRONMENT']=='github-hosted'
 assert 'Success' in v.adb('uninstall',v.PKG)
for name in ('goodput_Mbps','seg_p50_ms','seg_p95_ms','seg_max_ms','read_gap_max_ms','over_1s','udp_tx','udp_rx','udp_lost','udp_p50_ms','udp_p95_ms','udp_max_ms','udp_late_250ms'):
 old=[float(x[name]) for x in res[75]];new=[float(x[name]) for x in res[76]]
 if name not in ('udp_tx','udp_rx','udp_lost','udp_late_250ms','over_1s'):old=[v for v in old if v>=0];new=[v for v in new if v>=0]
 g=(sum if name in ('udp_tx','udp_rx','udp_lost','udp_late_250ms','over_1s') else statistics.median)
 x=g(old) if old else None;y=g(new) if new else None;print('PH_STREAM_COMPARE',name,'old',x,'new',y,'new_over_old',round(y/x,3) if x and y is not None else None,flush=True)
print('PH_STREAM_END ABBA completed. Four equivalent clean installations on one disposable Android 17 emulator, identical test profile/slotted WiFi/peer. No physical handset, CDN, video service or transport changes.')

import math
names=('connect','guard','send','ttfb','headers','body','other','total')
def q95(x):
 return sorted(x)[int(math.ceil(len(x)*.95))-1]
for vno in (75,76):
 vrows=[(n,x) for n,x in phase if '_v0'+str(vno)+'_' in n]
 assert len(vrows)==72
 for period in ('all',('A1' if vno==75 else 'B1'),('A2' if vno==75 else 'B2')):
  for kind in ('fresh','reuse'):
   ls=[(n,x) for n,x in vrows if (period=='all' or n.startswith(period+'_')) and (x[1]==0)==(kind=='fresh')]
   vals=[]
   for i,z in enumerate(names,2):
    vs=[x[i] for n,x in ls];vals.append('%s=%.2f/%.2f'%(z,statistics.median(vs),q95(vs)))
   print('PH_PHASE_GROUP',vno,period,kind,'n',len(ls),'median/p95 ms',' '.join(vals),flush=True)
 slow=sorted(vrows,key=lambda e:e[1][-1],reverse=True)[:3]
 for n,x in slow:print('PH_PHASE_WORST',vno,n,'fresh' if x[1]==0 else 'reuse','burst/pos',int(x[0]),int(x[1]),' '.join('%s=%.2f'%(z,x[i]) for i,z in enumerate(names,2)),flush=True)
print('PH_PHASE_END phase measured at ordinary Android app socket, not visibility into outer connection/TLS/server. Guard is QA getActiveNetwork, included in former total; no browsing or real player traffic.',flush=True)
