#!/usr/bin/env python3
"""Official main/TV entry point, same-identity install and deterministic synthetic traffic."""
import json,re,shlex,subprocess as sp,sys,time
from pathlib import Path
import private_upgrade as v
import ci_network_handover as h
import app_ab_probe as a
def import_profile(kind,label):
 uri=h.fixture_uri(json.loads(Path('app/src/androidTest/assets/peers.json').read_text()),kind)
 v.adb('shell',shlex.join(['am','start','-W','-n',v.ACTIVITY,'-a','android.intent.action.VIEW','-d',uri+'#'+label]))
 v.ui(label);v.ui('Подключить VPN',click=True);v.ui('Подключено');v.adb('shell','input','keyevent','KEYCODE_HOME')
def disconnect():
 v.adb('shell','am','start','-W','-n',v.ACTIVITY);v.ui('Отключить VPN',click=True);v.ui('Подключить VPN')
def fresh(kind):
 old=v.adb('shell','getprop','ro.build.version.sdk').strip();assert old=='37'
 a.initial(h.WIFI);disconnect();import_profile(kind,'TransportSmoke'+('Hy' if kind=='hysteria2' else 'H3'))
 for dest in (h.CELL,h.WIFI):
  src=h.WIFI if dest==h.CELL else h.CELL
  result=a.check(kind,src,dest)
  assert result['fresh'].startswith('http=ok udp=ok:'),kind+' failed new controls'
  # Preserve previously observed surviving H3 reverse flows; Hysteria none promised.
  if kind=='VLESS-XHTTP-H3' and dest==h.WIFI:assert result.get('pass')=='true','H3 reverse live flows did not survive'
  after=a.check('fresh_'+kind,dest,dest,True);assert after.get('pass')=='true',kind+' failed new complete transfer'
def tv():
 assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='28'
 assert 'android.software.leanback' in v.adb('shell','pm','list','features')
 a.install('signed/old-lab.apk',False)
 old=a.identity();cat='android.intent.category.LEANBACK_LAUNCHER'
 def launch():
  r=v.adb('shell','am','start','-W','-a','android.intent.action.MAIN','-c',cat,'-p',v.PKG);assert 'Status: ok' in r and 'Error' not in r,r[:130]
 launch();v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
 import_profile('VLESS-XHTTP','TVUpgrade');before=v.active()[1];assert h.short_probe();disconnect()
 a.install('signed/new-lab.apk');new=a.identity();assert new['versionCode']=='103'
 assert all(old[k]==new[k] for k in ('appId','userId','dataDir','firstInstallTime'))
 launch();v.ui('TVUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено');assert v.active()[1]==before
 assert h.short_probe();v.verify_tun_transfer()
 print('PH_TV_VERIFIED Android 9 emulator, Leanback launcher, stable-to-candidate same install/profile, real VPN request and transfer. Not owner hardware.',flush=True)
if __name__=='__main__':
 assert sys.argv[1] in ('tv','hysteria2','VLESS-XHTTP-H3')
 if sys.argv[1]=='tv':tv()
 else:fresh(sys.argv[1])
