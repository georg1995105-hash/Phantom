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

import threading,signal,shutil,collections
F=Path(os.environ['RUNNER_TEMP'])/'peers'/'qa_trace_port'
# tcpdump sees only EN10MB / IPv4 / loopback FIN or RST; snaplen=14+20+20, never any payload.
# No pcap, packet storage, interface wildcard, DNS lookup, or packet dump.
CAP='ip and src host 127.0.0.1 and dst host 127.0.0.1 and tcp and (port 34107 or port 34301) and (tcp[tcpflags] & (tcp-fin|tcp-rst) != 0)'
pat=re.compile(r'^([0-9]+\.[0-9]+)\s+IP\s+127\.0\.0\.1\.(\d+)\s+>\s+127\.0\.0\.1\.(\d+):\s+Flags\s+\[([^\]]+)\]')
events=[];capReady=threading.Event();stopped=threading.Event();workers=[];generation=[];maxGap=[0.0];worst=0;evt=None;cap=None;job=None;readySys=threading.Event()
def capread():
 # Kernel-filtered FIN/RST only. At most the Ethernet(14)+minimum IPv4(20)+minimum TCP(20) headers reach this in-memory parser. No payload and no capture file.
 import struct
 def exact(n):
  d=b''
  while len(d)<n:
   q=cap.stdout.read(n-len(d))
   if not q:raise EOFError()
   d+=q
  return d
 try:
  h0=exact(24);magic=h0[:4]
  if magic==b'\xd4\xc3\xb2\xa1':e='<';tscale=1e3
  elif magic==b'\xa1\xb2\xc3\xd4':e='>';tscale=1e3
  elif magic==b'\x4d\x3c\xb2\xa1':e='<';tscale=1e6
  elif magic==b'\xa1\xb2\x3c\x4d':e='>';tscale=1e6
  else:return
  snap,link=struct.unpack(e+'II',h0[16:24])
  if snap!=54 or (link&65535)!=1:return
  capReady.set()
  while True:
   t,sub,caplen,wire=struct.unpack(e+'IIII',exact(16))
   if caplen>54:return
   z=exact(caplen)
   if len(z)<48 or z[12:14]!=b'\x08\x00' or z[14]>>4!=4 or z[23]!=6 or z[26:34]!=b'\x7f\x00\x00\x01'*2:continue
   at=14+(z[14]&15)*4
   if len(z)<at+14:continue
   src,dst=struct.unpack('!HH',z[at:at+4]);fl=z[at+13]
   if not (fl&5) or not ({src,dst}&{34107,34301}):continue
   events.append((t*1000+sub/tscale,src,dst,'RST' if fl&4 else 'FIN'))
 except (EOFError,ValueError,struct.error):return
def devclock():
 vals=[]
 for _ in range(6):
  lo=time.time_ns()/1e6;s=shell('date','+%s%3N');hi=time.time_ns()/1e6
  assert re.fullmatch(r'\d{13}',s),'no guest millisecond wall clock'
  vals.append((hi-lo,(hi+lo)/2-float(s)))
 return min(vals)
def worker_ids():
 ps=shell('ps','-A','-o','PID,NAME')
 rows=[l.split() for l in ps.splitlines()]
 ids=[]
 for r in rows:
  if len(r)!=2 or not r[0].isdigit() or r[1] not in (v.PKG+':xray',v.PKG+':xray_handover'):continue
  pid=int(r[0]);out=sp.run(['adb','shell','su','0','cat','/proc/'+str(pid)+'/stat'],capture_output=True,timeout=4,text=True)
  if out.returncode==0 and ')' in out.stdout:
   tail=out.stdout.split(')')[-1].strip().split();ids.append((r[1].split(':')[-1],pid,int(tail[19])))
 return tuple(sorted(ids))
def sample():
 last=None
 while not stopped.is_set():
  lo=time.time_ns()/1e6
  try:t=worker_ids()
  except (ValueError,sp.SubprocessError):t=None
  hi=time.time_ns()/1e6
  if t is None:workers.append((lo,hi,None));break
  workers.append((lo,hi,t))
  if last is not None:maxGap[0]=max(maxGap[0],hi-last)
  last=lo;stopped.wait(.15)
def readsys():
 for line in evt.stdout:
  # Source is already tag-filtered; never retain or print records for other processes.
  m=re.search(r'^(\d+\.\d+).*?\b(am_proc_start|am_proc_died)\s*:\s*\[\s*\d+,\s*(\d+),\s*(?:\d+,\s*)?(xyz\.wraithnet\.phantom:xray(?:_handover)?)(?:,|\])',line)
  if m:generation.append((float(m[1])*1000,m[2],int(m[3])));readySys.set()
def outs():
 x=sp.check_output(['ss','-Htn','state','established','( sport = :34107 )'],text=True,timeout=3)
 z=set()
 for line in x.splitlines():
  flds=line.split()
  if len(flds)<4:continue
  m=re.search(r'(?:127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):(\d+)$',flds[-1]); 
  if m:z.add(int(m[1]))
 return z
def sampleouts(data,sec):
 until=time.monotonic()+sec
 while time.monotonic()<until:
  data.append(outs());time.sleep(.12)
def cpctrl():
 n=len(events)
 # Marker-free HTTP readiness only on the already running loopback fixture.
 sp.check_call(['curl','-fsS','--noproxy','*','--max-time','2','-o','/dev/null','http://127.0.0.1:34301/ready'])
 end=time.monotonic()+3
 while time.monotonic()<end:
  if any(34301 in (x[1],x[2]) for x in events[n:]):return
  time.sleep(.08)
 raise AssertionError('INCONCLUSIVE: no decodable FIN/RST with payload-free 54-byte EN10MB snapshot; not running handover')
prev=shell('settings','get','global','mobile_data_always_on');assert prev in ('0','1','null','')
try:
 assert shutil.which('tcpdump') and shutil.which('ss') and not F.exists(),'required pre-existing metadata tools unavailable'
 cap=sp.Popen(['sudo','-n','tcpdump','-i','lo','-y','EN10MB','-n','-U','--immediate-mode','-s','54','-w','-',CAP],stdout=sp.PIPE,stderr=sp.DEVNULL,bufsize=0)
 th=threading.Thread(target=capread,daemon=True);th.start()
 assert capReady.wait(5),'cannot expose payload-free loopback clocks'
 cpctrl();print('PH_CLOSE_CAP_OK metadata_only ipv4_loopback FIN_RST snap54 no_pcap',flush=True)
 a.initial(h.CELL);assert not h.tunnels() and not h.short_probe()
 a.install(str(root/'new.apk'),False);a.install('qa-uid.apk',False);assert a.identity()['versionCode']=='103'
 off=sp.run(ins('off'),capture_output=True,timeout=30,text=True).stdout;assert 'negative=pass' in off and 'INSTRUMENTATION_CODE: -1' in off
 shell('settings','put','global','mobile_data_always_on','1');shell('appops','set',v.PKG,'ACTIVATE_VPN','allow')
 # Externally observable process start/death, not the app log or a product modification.
 evt=sp.Popen(['adb','logcat','-b','events','-v','epoch','am_proc_start:I','am_proc_died:I','*:S'],stdout=sp.PIPE,stderr=sp.DEVNULL,text=True,bufsize=1)
 st=threading.Thread(target=readsys,daemon=True);st.start()
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 dashboard(True);profile=v.active()[1];assert profile;shell('input','keyevent','KEYCODE_HOME')
 tun=h.tunnels();assert len(tun)==1 and h.short_probe();old=h.wait_route(h.CELL,tun)
 init=worker_ids();assert len(init)==1 and readySys.wait(5) and any(x[1]=='am_proc_start' and x[2]==init[0][1] for x in generation),'INCONCLUSIVE: exact initial worker birth not observable without product instrumentation'
 wth=threading.Thread(target=sample,daemon=True);wth.start()
 c1=devclock();assert c1[0]<100,'clock uncertainty before'
 job=sp.Popen(ins('trace76'),stdout=sp.PIPE,stderr=sp.STDOUT,text=True);deadline=time.monotonic()+25
 while not flag('trace76','seed'):
  assert job.poll() is None and time.monotonic()<deadline,'no baseline frames';time.sleep(.15)
 assert F.is_file() and F.read_text().strip().isdigit();inner=int(F.read_text().strip());assert 1024<=inner<=65535
 osamp=[];sampleouts(osamp,1.55)
 if not osamp or any(not x for x in osamp):
  raise AssertionError('INCONCLUSIVE: no observable established outer tuples from pinned synthetic XHTTP listener; cannot establish mapping')
 # Do not silently assign a FIN on a different multiplexed socket to the old flow.
 oldouter=set.union(*osamp);unique=len(oldouter)==1 and all(x==oldouter for x in osamp)
 print('PH_CLOSE_BASE observed_outer_tuple_count',len(oldouter),'unique',unique,'generation_verified True',flush=True)
 assert unique,'INCONCLUSIVE: multiple outer XHTTP TCP connections; FIN cannot be assigned to measured stream without an explicit relation; stopping before handover'
 trigger=time.time_ns()/1e6;h.toggle('wifi',True);new=h.wait_route(h.WIFI,tun)
 settled=time.time_ns()/1e6;assert new[1]!=old[1] and alive(old[1])
 while (time.time_ns()/1e6)-settled<28500:
  assert h.route()==new and h.tunnels()==tun and alive(old[1]);time.sleep(.4)
 shell('svc','data','disable');end=time.monotonic()+15
 while alive(old[1]):
  assert time.monotonic()<end and h.route()==new and h.tunnels()==tun;time.sleep(.25)
 loss=time.time_ns()/1e6
 out=job.communicate(timeout=45)[0];assert 'INSTRUMENTATION_CODE: -1' in out,'UID measurement failed'
 m=re.search(r'INSTRUMENTATION_RESULT: metric=([^\r\n]+)',out);assert m,'missing application result'
 z=dict(p.split('=',1) for p in m[1].split());assert int(z['frames'])>=7
 assert h.route()==new and h.tunnels()==tun and v.active()[1]==profile
 c2=devclock();unc=(c1[0]+c2[0])/2+abs(c2[1]-c1[1])+3;assert unc<=100,'clock alignment insufficient'
 stopped.set();wth.join(4);assert not wth.is_alive() and worker_ids() and all(x[2] is not None for x in workers)
 fresh=h.short_probe(); assert fresh,'fresh known fixture request failed'
 offset=(c1[1]+c2[1])/2
 eof=int(z['end'])+offset if int(z['end'])>0 else None;last=int(z['last'])+offset;first=int(z['first'])+offset
 def rel(t):return round(t-trigger,1)
 print('PH_CLOSE_TIMELINE trigger_ms 0 settled_ms',rel(settled),'loss_ms',rel(loss),'last_frame_ms',rel(last),'app_end_ms',rel(eof) if eof is not None else 'absent','app_end_type',z['why'],'clock_error_bound_ms',round(unc,1),'fresh_ok',fresh,flush=True)
 births=[(t+offset,op,pid) for t,op,pid in generation if t+offset>=first-unc and t+offset<loss+5000]
 oldgen=init[0][1];changed=any(x[2]!=init for x in workers) or bool(births)
 print('PH_CLOSE_WORKER changed',changed,'birth_or_death',[(rel(t),op,'initial' if pid==oldgen else 'other') for t,op,pid in births],'max_obs_gap_ms',round(maxGap[0],1),flush=True)
 mapped=[];unknown=[]
 for ts,src,dst,fl in events:
  if ts<first-unc or ts>loss+3500:continue
  if (src==34301 and dst==inner) or (dst==34301 and src==inner):
   mapped.append((ts,'inner_origin' if src==34301 else 'inner_relay',fl))
  elif src==34107 or dst==34107:
   other=dst if src==34107 else src;direction='outer_peer' if src==34107 else 'outer_emulator_side'
   if unique and other in oldouter:mapped.append((ts,direction,fl))
   else:unknown.append((ts,direction,fl,other in oldouter))
 # Endpoint directions are host-loopback directions; QEMU NAT is not the phone's kernel.
 for ts,direction,fl in sorted(mapped)[:24]:print('PH_CLOSE_FLAG ms',rel(ts),'side',direction,'flags',fl,flush=True)
 print('PH_CLOSE_UNATTRIBUTED known_baseline',sum(1 for x in unknown if x[3]),'other',sum(1 for x in unknown if not x[3]),flush=True)
 print('PH_CLOSE_END app_close_reproduced',z['why']=='EOF','unique_outer_before',unique,'matched_flags',len(mapped),'no_product_changes',flush=True)
finally:
 stopped.set()
 if job is not None and job.poll() is None:job.terminate()
 if evt is not None and evt.poll() is None:evt.terminate()
 if cap is not None and cap.poll() is None:
  cap.send_signal(signal.SIGTERM)
 if prev in ('','null'):shell('settings','delete','global','mobile_data_always_on')
 else:shell('settings','put','global','mobile_data_always_on',prev)
