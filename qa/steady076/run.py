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
def flag(mode,n):return sp.run(['adb','shell','run-as',base,'ls','files/ctcp_'+mode+'_'+n],stdout=sp.DEVNULL,stderr=sp.DEVNULL,timeout=5).returncode==0
def mark(mode,n):shell('run-as',base,'touch','files/ctcp_'+mode+'_'+n)
def alive(n):
 ls=[x for x in v.adb('shell','dumpsys','connectivity').splitlines() if x.lstrip().startswith('NetworkAgentInfo{') and 'network{'+str(n)+'}' in x]
 return len(ls)==1
def ins(mode):return ['adb','shell','am','instrument','-w','-r','-e','mode',mode,base+'/.Probe']

name='VLESS-XHTTP-REALITY';h.PEER_PATTERNS[name]=r'vless://[0-9a-fA-F-]{36}@10\.0\.2\.2:34107\?type=xhttp&security=reality&path=%2Fphantom&sni=localhost&pbk=[a-zA-Z0-9_-]{43}=?&sid=[a-f0-9]{8}&fp=chrome'
uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),name)
prev=shell('settings','get','global','mobile_data_always_on');assert prev in ('0','1','null','')
def off():
 out=sp.run(ins('off'),capture_output=True,timeout=30,text=True).stdout
 assert 'negative=pass' in out and 'INSTRUMENTATION_CODE: -1' in out and not h.tunnels(),'synthetic endpoint reachable with VPN off'
def arm(ver,kind):
 mode='v%d_%s'%(ver,kind); a.initial(h.CELL);off()
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(True);profile=v.active()[1];assert profile==expected_profile;shell('input','keyevent','KEYCODE_HOME')
 tun=h.tunnels();assert len(tun)==1 and h.short_probe();old=h.wait_route(h.CELL,tun)
 job=sp.Popen(ins(mode),stdout=sp.PIPE,stderr=sp.STDOUT,text=True);started=time.monotonic()
 try:
  while not flag(mode,'seed'):
   if job.poll() is not None:raise AssertionError('instrumentation ended before seven continuous TCP frames: '+str([x[:120] for x in job.stdout.read().splitlines() if 'fail=' in x]))
   assert time.monotonic()-started<22,'no seed';time.sleep(.25)
  assert alive(old[1]) and h.route()==old;time.sleep(2);mark(mode,'trigger')
  if kind=='switch':
   h.toggle('wifi',True);new=h.wait_route(h.WIFI,tun);assert new[1]!=old[1]
  else:new=old
  assert h.route()==new and h.tunnels()==tun and alive(old[1]);mark(mode,'new')
  last=time.monotonic();start=last;count=0;worst=0
  def observe(expect):
   nonlocal count,last,worst
   assert h.route()==new and h.tunnels()==tun,'fixture default/TUN changed'
   now=time.monotonic();worst=max(worst,now-last);last=now;count+=1
   actual=alive(old[1])
   if expect is not None:assert actual==expect,'fixture old registration mismatch'
   return actual
  while time.monotonic()-start<28:observe(True);time.sleep(.45)
  held=time.monotonic()-start;assert count>20 and worst<4
  if kind=='switch':
   shell('svc','data','disable');deadline=time.monotonic()+13
   while observe(None):assert time.monotonic()<deadline,'old network not lost';time.sleep(.25)
  mark(mode,'loss')
  while job.poll() is None:
   observe(kind=='steady');assert time.monotonic()-started<90,'UID timeout';time.sleep(.65)
  out=job.communicate(timeout=5)[0]
  assert 'INSTRUMENTATION_CODE: -1' in out,str([x[:160] for x in out.splitlines() if 'fail=' in x])
  m=re.search(r'INSTRUMENTATION_RESULT: metric=([^\r\n]+)',out);assert m,'no TCP evidence';r=dict(x.split('=',1) for x in m[1].split())
  print('PH_CTCP_ARM',mode,'retained_s',round(held,2),'samples',count,'max_sample_gap_s',round(worst,2),m[1],flush=True)
  assert h.tunnels()==tun and h.route()==new and v.active()[1]==profile,'VPN/profile changed'
  bins=list(map(int,r['frames'].split(',')));assert bins[0]>=7 and int(r['loss_ms'])-int(r['settled_ms'])>=27000 and int(r['loss_ms'])<51000,'insufficient pre/overlap'
  assert r['fresh_ok']=='true' and r['active_err'] not in ('AssertionError',),'no fresh path'
  return r
 finally:
  if job.poll() is None:job.terminate()
  v.adb('shell','am','start','-W','-n',v.ACTIVITY);dashboard(False)
res={}
try:
 shell('settings','put','global','mobile_data_always_on','1');a.initial(h.CELL);assert not h.tunnels() and not h.short_probe()
 a.install('qa-uid.apk',False)
 a.install(str(root/'old.apk'),False);oldid=a.identity();assert oldid['versionCode']=='102';off()
 shell('appops','set',v.PKG,'ACTIVATE_VPN','allow')
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 dashboard(True);expected_profile=v.active()[1];assert expected_profile;dashboard(False)
 for ver in (75,76):
  if ver==76:
   assert not h.tunnels();a.install(str(root/'new.apk'));newid=a.identity();assert newid['versionCode']=='103' and all(newid[k]==oldid[k] for k in ('appId','userId','firstInstallTime','dataDir'));assert not h.tunnels()
  for kind in (('steady','switch') if ver==75 else ('switch','steady')):
   res[(ver,kind)]=arm(ver,kind)
 ages=[int(r['idle_age_ms']) for r in res.values()]
 assert max(ages)-min(ages)<500,'idle ages not matched'
 print('PH_CTCP_IDLE_AGE_SPREAD_MS',max(ages)-min(ages),flush=True)
 for ver in (75,76):
  for kind in ('steady','switch'):
   r=res[(ver,kind)];bins=list(map(int,r['frames'].split(',')));print('PH_CTCP_COMPARE',ver,kind,'continuous_end',bins[3]>=10 and int(r['tail_ms'])<=2000,'max_observed_pause_ms',r['max_observed_pause_ms'],'tail_ms',r['tail_ms'],'idle_ok',r['idle_ok'],'fresh_ok',r['fresh_ok'],flush=True)
 assert all(int(res[(v,'steady')]['tail_ms'])<2200 and int(res[(v,'steady')]['frames'].split(',')[3])>=10 for v in (75,76)),'INCONCLUSIVE: no-handover continuous-flow controls did not survive'
 print('PH_CTCP_END All four measured arms; outcomes above, not a physical phone, CDN or release gate.',flush=True)
finally:
 if prev in ('','null'):shell('settings','delete','global','mobile_data_always_on')
 else:shell('settings','put','global','mobile_data_always_on',prev)
