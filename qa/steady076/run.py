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
def attach(arm,init):
 v.adb('shell','am','start','-W','-n',v.ACTIVITY) if not init else None
 v.ui('PersonalUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено')
 active=v.active()[1];assert active
 v.adb('shell','input','keyevent','KEYCODE_HOME')
 route=h.wait_route(h.WIFI);tun=h.tunnels();assert len(tun)==1 and h.short_probe(),'missing lab route'
 vals=[probe(arm+'_set'+str(n+1)) for n in range(3)]
 assert h.route() and h.route()[0]==h.WIFI and h.tunnels()==tun and v.active()[1]==active,'route/profile changed'
 return active,vals
def disconnect():
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('Отключить VPN',click=True);v.ui('Подключить VPN')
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
