"""One socket, both physical handovers, disposable signed stable Android installation only."""
import os,subprocess as sp,time,threading,shlex,json,re,statistics
from pathlib import Path
import private_upgrade as v
import ci_network_handover as h
def run(*a,**kw):return sp.run(a,check=True,timeout=45,**kw)
def confirm(a,label):
 if not a:raise AssertionError(label)
def echo_control():
 r=run('adb','shell','-T','/data/local/tmp/ph-voice-qa','26',capture_output=True,text=True)
 confirm('ACK ' not in r.stdout,'Direct test origin reachable without VPN')

class LiveTCP:
 def __init__(self):
  self.stack=h.ExitStack();self.token=h.secrets.token_hex(16);self.started=threading.Event();self.released=threading.Event();self.streams={}
 def __enter__(self):
  try:
   h.control('Start',self.token);inc,out=h.open_socket(self.stack),h.open_socket(self.stack)
   pool=self.stack.enter_context(h.concurrent.futures.ThreadPoolExecutor(3));self.done=threading.Event();self.guard=pool.submit(h.check_direct_path,self.done);self.stack.callback(self.done.set)
   self.stack.callback(inc.kill);self.stack.callback(out.kill);self.stack.callback(self.released.set)
   self.streams={'download':pool.submit(h.download,inc,self.token,self.started),'upload':pool.submit(h.upload,out,self.token,self.released)}
   confirm(self.started.wait(10),'No existing real TCP download before flip')
   end=time.monotonic()+9
   while not h.control('Ready',self.token):
    confirm(time.monotonic()<end,'No existing real TCP upload before flip');time.sleep(.1)
   confirm(all(not z.done() for z in self.streams.values()),'Long TCP ended before OS handover')
   return self
  except BaseException:
   self.stack.close();raise
 def release(self):
  h.control('Release',self.token);self.released.set()
 def result(self):
  result=h.stream_failures(self.streams);self.done.set();confirm(self.guard.result(timeout=12)>=3,"Insufficient direct-path samples");return result
 def __exit__(self,*args):
  self.released.set();self.stack.close()

def main():
 confirm(v.PKG=='xyz.wraithnet.phantom' and v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='37','Must run on disposable API37 only')
 sp.run(['adb','install','-r','signed/Phantom.apk'],check=True,timeout=180);run('adb','push','ph-voice-qa','/data/local/tmp/ph-voice-qa');run('adb','shell','chmod','700','/data/local/tmp/ph-voice-qa')
 h.toggle('data',True);h.toggle('wifi',False);h.wait_route(h.CELL);echo_control()
 h.toggle('wifi',True);h.wait_route(h.WIFI);echo_control()
 v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
 transport=os.environ['PHANTOM_QA_TRANSPORT'];confirm(transport in ('VLESS-XHTTP','hysteria2','VLESS-XHTTP-H3'),'Unsupported synthetic fixture');print('FIXTURE_TRANSPORT',transport,flush=True)
 uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),transport)
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#PersonalUpgrade']))
 v.ui('PersonalUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено')
 anchor,profile=v.active();tun=h.tunnels();confirm(len(tun)==1 and h.short_probe(),'TUN TCP baseline failed')
 v.adb('shell','input','keyevent','KEYCODE_HOME')
 proc=sp.Popen(['adb','shell','-T','/data/local/tmp/ph-voice-qa','8000'],stdout=sp.PIPE,stderr=sp.DEVNULL,text=True,bufsize=1)
 log=[];lock=threading.Lock()
 def read():
  for line in proc.stdout:
   m=re.fullmatch(r'ACK (\d+) (\d+) (\d+)\s*',line)
   if m:
    with lock:log.append((time.monotonic(),*map(int,m.groups())))
 threading.Thread(target=read,daemon=True).start()
 def fresh(at):
  with lock:return [r for r in log if r[0]>=at and r[2]-r[1]<=12]
 def wait_ack(at,limit):
  end=time.monotonic()+limit
  while time.monotonic()<end:
   r=fresh(at)
   if len(r)>=5:return r[0]
   time.sleep(.04)
  return None
 try:
  confirm(wait_ack(time.monotonic(),12),'No independent UDP echo through TUN before first handover')
  print('UDP_BASELINE_TUN confirmed; physical direct negative on both routes, synthetic 25 packets/s',flush=True)
  failures=[]
  baseline=h.physical_entry_payloads()
  for src,dst in [(h.WIFI,h.CELL),(h.CELL,h.WIFI)]:
   with LiveTCP() as streams:
    before=h.wait_route(src,tun);pre_ok=bool(wait_ack(time.monotonic(),4))
    if not pre_ok:failures.append((src,dst,'no pre-switch UDP'))
    start=time.monotonic();h.toggle('wifi',dst==h.WIFI);after=h.wait_for_change(before,dst,tun)
    ready=time.monotonic();streams.release();a=wait_ack(ready,12);confirm(before!=after and h.tunnels()==tun,'OS route or TUN unchanged unexpectedly')
    tcp=h.short_probe();h.physical_entry_probe(); time.sleep(.5)
    with lock:
     prev=[r for r in log if r[0]<=start and r[2]-r[1]<=12][-1:];rows=prev+[r for r in log if start<r[0] and r[2]-r[1]<=12]
    seq=sorted({r[1] for r in rows});maxgap=max([y[3]-x[3] for x,y in zip(rows,rows[1:])]+[0])
    lost=max(0,(seq[-1]-seq[0]+1)-len(seq)) if seq else None
    print('PH_MEDIA',src,dst,'physical_ms',round((ready-start)*1000),'post_ready_udp_ms',round((a[0]-ready)*1000) if a else None,'max_echo_gap_ms',maxgap,'lost_between_echoes',lost,'new_tcp',tcp,'same_tun',h.tunnels()==tun,flush=True)
    if not a or a[0]-ready>2 or not tcp:failures.append((src,dst,'udp>2s or fresh TCP unavailable'))
    broken=streams.result();print('PH_STREAMS',src,dst,'original TCP upload/download verified' if not broken else broken,flush=True)
    failures.extend((src,dst,reason) for reason in broken)
  confirm(h.physical_entry_payloads()==baseline,'Direct guard listener received payload with VPN enabled')
  confirm(v.active()==(anchor,profile),'Session timer/profile changed')
  confirm(not failures,'Media regression: '+str(failures))
 finally:
  proc.kill();proc.wait(timeout=6);v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('Отключить VPN',click=True)
if __name__=='__main__':main()
