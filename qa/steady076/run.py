import json,os,re,sys,subprocess as sp,shlex,time,statistics
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import private_upgrade as v,ci_network_handover as h,app_ab_probe as a
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37' and v.PKG=='xyz.wraithnet.phantom'
root=Path(os.environ['GITHUB_WORKSPACE'])
base='pro.veor.qa.mobility'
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



assert re.fullmatch(r'emulator-[0-9]+',v.adb('get-serialno').strip()) and os.getenv('RUNNER_ENVIRONMENT')=='github-hosted'
for nm in (v.PKG,base):
 assert v.adb('shell','pm','list','packages',nm).strip()!='package:'+nm,'fresh QA-only AVD required'
def shell(*args):return sp.check_output(['adb','shell',*args],text=True,timeout=10).strip()
def flag(n):return sp.run(['adb','shell','run-as',base,'ls','files/late_'+n],stdout=sp.DEVNULL,stderr=sp.DEVNULL,timeout=5).returncode==0
def mark(n):shell('run-as',base,'touch','files/late_'+n)
def alive(n):
 ls=[x for x in v.adb('shell','dumpsys','connectivity').splitlines() if x.lstrip().startswith('NetworkAgentInfo{') and 'network{'+str(n)+'}' in x]
 return len(ls)==1
def ins(mode):return ['adb','shell','am','instrument','-w','-r','-e','mode',mode,base+'/.Probe']
prev=shell('settings','get','global','mobile_data_always_on');assert prev in ('0','1','null','')
job=None
try:
 shell('settings','put','global','mobile_data_always_on','1')
 a.initial(h.CELL);assert not h.short_probe()
 a.install(str(root/'new.apk'),False);a.install('qa-uid.apk',False);assert a.identity()['versionCode']=='103'
 off=sp.run(ins('off'),capture_output=True,timeout=30,text=True);assert 'negative=pass' in off.stdout and 'INSTRUMENTATION_CODE: -1' in off.stdout,'negative control failed'
 shell('appops','set',v.PKG,'ACTIVATE_VPN','allow')
 name='VLESS-XHTTP-REALITY';h.PEER_PATTERNS[name]=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
 uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),name)
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 dashboard(True);profile=v.active()[1];assert profile;shell('input','keyevent','KEYCODE_HOME')
 tun=h.tunnels();assert len(tun)==1 and h.short_probe(),'no synthetic XHTTP route';old=h.wait_route(h.CELL,tun)
 job=sp.Popen(ins('retained'),stdout=sp.PIPE,stderr=sp.STDOUT,text=True)
 end=time.monotonic()+26
 while not flag('seed'):
  if job.poll() is not None:raise AssertionError('instrumentation ended before existing UDP/TCP became healthy: '+str([x[:120] for x in job.stdout.read().splitlines() if 'fail=' in x]))
  assert time.monotonic()<end,'did not get six echoed datagrams and existing TCP';time.sleep(.4)
 assert h.route()==old and alive(old[1])
 h.toggle('wifi',True);new=h.wait_route(h.WIFI,tun)
 assert new[1]!=old[1] and alive(old[1]),'ENVIRONMENT: old network disappeared at switch'
 mark('overlap');t0=time.monotonic();nobs=0;last=t0;max_gap=0
 def observe(retained):
  global nobs,last,max_gap
  assert h.route()==new and h.tunnels()==tun,'ENVIRONMENT: default network/TUN changed again'
  there=alive(old[1])
  if retained:assert there,'ENVIRONMENT: old network not retained'
  t=time.monotonic();max_gap=max(max_gap,t-last);last=t;nobs+=1;return there
 while time.monotonic()-t0<27:
  observe(True);time.sleep(.45)
 mark('pre');end=time.monotonic()+8
 while not flag('predone'):
  observe(True);assert time.monotonic()<end,'late pre-loss sample not observed';time.sleep(.3)
 observe(True);held=time.monotonic()-t0
 assert held>=27 and nobs>=10 and max_gap<=6,'ENVIRONMENT: late hold proof incomplete'
 print('PH_LATE_OLD_RETAINED seconds',round(held,2),'samples',nobs,'worst_sample_gap_s',round(max_gap,2),flush=True)
 shell('svc','data','disable');end=time.monotonic()+25
 while observe(False):
  assert time.monotonic()<end,'ENVIRONMENT: AVD did not remove the old Network';time.sleep(.3)
 mark('lost');post=time.monotonic();print('PH_LATE_LOSS_VERIFIED unchanged_default true unchanged_TUN true',flush=True)
 while job.poll() is None:
  assert not observe(False),'ENVIRONMENT: old Network returned';assert time.monotonic()-post<40,'instrumentation timeout';time.sleep(.55)
 out=job.communicate(timeout=5)[0]
 assert 'INSTRUMENTATION_CODE: -1' in out,'UID measurement failed '+str([x[:180] for x in out.splitlines() if 'fail=' in x])
 m=re.search(r'INSTRUMENTATION_RESULT: metric=([^\r\n]+)',out);assert m,'no UDP evidence';print('PH_LATE_RESULT',m[1],flush=True)
 vmap=dict(x.split('=',1) for x in m[1].split());mtr=lambda k:tuple(map(int,vmap[k].split('/')))
 assert h.tunnels()==tun and h.route()==new and v.active()[1]==profile,'VPN/profile changed'
 assert mtr('pre')[0]>=6 and mtr('overlap')[1]>=40 and mtr('preloss')[1]>=8 and mtr('post5to15')[1]>=40 and vmap['same_socket']=='true','insufficient samples'
 assert mtr('fresh')[0]>=3 and vmap['http']=='true','INCONCLUSIVE: fresh controls do not establish a working path'
 if mtr('preloss')[0]>=6 and mtr('post5to15')[0]==0:
  raise AssertionError('PRODUCT_REPRO: previously responsive ordinary UDP stayed dead after late old-Network loss although fresh UDP and HTTP worked')
 if mtr('post5to15')[0]==0:raise AssertionError('UNRESOLVED: original UDP was already impaired during retained overlap and did not recover')
 if mtr('post5to15')[0]<.8*mtr('post5to15')[1]:raise AssertionError('UNRESOLVED: old UDP partially responsive, inspect bins')
 print('PH_LATE_PASS original socket recovered or stayed healthy; late-loss failure not reproduced in this environment',flush=True)
finally:
 if job is not None and job.poll() is None:job.terminate()
 if prev in ('','null'):shell('settings','delete','global','mobile_data_always_on')
 else:shell('settings','put','global','mobile_data_always_on',prev)
