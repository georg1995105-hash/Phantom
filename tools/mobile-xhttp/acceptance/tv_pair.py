#!/usr/bin/env python3
"""Operate on a fresh isolated API28 Android TV image, through real system Leanback API."""
import os,sys,subprocess
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
sys.path.insert(0,str(Path('scripts').resolve()))
import app_ab_probe as a,private_upgrade as v
from universal_transport import import_profile,disconnect
from tv_system import launch_tv_with_system_intent as launch,verify_tv_transfer as transfer
assert v.adb('shell','getprop','ro.kernel.qemu').strip()=='1' and v.adb('shell','getprop','ro.build.version.sdk').strip()=='28'
assert 'android.software.leanback' in v.adb('shell','pm','list','features')
assert 'package:'+v.PKG not in v.adb('shell','pm','list','packages',v.PKG).splitlines()
a.install('tv-system-launch.apk',False);a.install('signed/old-lab.apk',False)
oid=a.identity();assert oid['versionCode']=='102'
v.verify_tun_transfer=lambda host="198.18.0.1":transfer(v) if host=="198.18.0.1" else (_ for _ in ()).throw(AssertionError("unexpected QA origin"))
launch(v);v.adb('shell','appops','set',v.PKG,'ACTIVATE_VPN','allow')
import_profile('VLESS-XHTTP','TVUpgrade');oldprof=v.active()[1];assert oldprof;disconnect()
a.install('signed/new-lab.apk');nid=a.identity();assert nid['versionCode']=='103'
assert all(oid[k]==nid[k] for k in ('appId','userId','firstInstallTime','dataDir'))
launch(v);v.ui('TVUpgrade');v.ui('Подключить VPN',click=True);v.ui('Подключено')
assert v.active()[1]==oldprof
print('PH_TV_VERIFIED Android TV9 real Leanback system API, same package/UID/profile and verified UDP-independent 1MiB TUN each way before and after. No physical X96.',flush=True)
