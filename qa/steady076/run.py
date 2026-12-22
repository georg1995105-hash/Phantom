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


periods=[('A1','U3'),('B1','P4'),('C1','U4'),('C2','U4'),('B2','P4'),('A2','U3')]
res={k:[] for k in ('U3','U4','P4')}
for step,case in periods:
 assert v.adb('shell','pm','list','packages',v.PKG).strip()!='package:'+v.PKG,'expected fresh arm'
 assert not h.tunnels()
 a.install(str(Path(os.environ['RUNNER_TEMP'])/'factor-qa'/(case+'.apk')),False);assert a.identity()['versionCode']=='103'
 probe('off')
 v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 arm=step+'_'+case;res[case].extend(take(arm))
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(False);probe('off')
 # Blank AVD established before first install. This package was installed solely by this loop.
 assert v.PKG=='xyz.wraithnet.phantom' and re.fullmatch(r'emulator-[0-9]+',v.adb('get-serialno').strip()) and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and os.environ['RUNNER_ENVIRONMENT']=='github-hosted'
 assert 'Success' in v.adb('uninstall',v.PKG)
import math
qs=lambda x,p:sorted(x)[math.ceil(len(x)*p)-1]
for case in res:
 rows=[(n,x) for n,x in phase if '_'+case+'_set' in n];assert len(rows)==72
 for period in ('all','1','2'):
  for kind in ('fresh','reuse'):
   pts=[x for n,x in rows if (period=='all' or n.split('_')[0][-1]==period) and (x[1]==0)==(kind=='fresh')]
   assert len(pts) and all(0<=x[7]<=x[9] for x in pts)
   print('PH_FACTOR_PHASE',case,period,kind,'n',len(pts),'p50/p95_body_ms',round(statistics.median(x[7] for x in pts),2),round(qs([x[7] for x in pts],.95),2),'p50_ttfb_ms',round(statistics.median(x[5] for x in pts),2),'p50_total_ms',round(statistics.median(x[9] for x in pts),2),flush=True)
 a=res[case];print('PH_FACTOR_SUM',case,'median_goodput_Mbps',round(statistics.median(float(x['goodput_Mbps']) for x in a),3),'segments_over1s',sum(int(x['over_1s']) for x in a),'udp_loss',sum(int(x['udp_lost']) for x in a),flush=True)
print('PH_FACTOR_END U3 vs U4 holds overlay OFF, U4 vs P4 holds Go 1.27.4. No inference about unmeasured interaction, per-user network, official product safety, or ARM.',flush=True)
