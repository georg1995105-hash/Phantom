#!/usr/bin/env python3
"""Opt *one loopback synthetic authenticated inbound* into the existing local
TUN transfer and voice-echo targets. No public traffic or production changes."""
import os,subprocess
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
p=Path('fixture/scripts/ci_protocol_peers.py')
assert subprocess.check_output(['git','-C','fixture','rev-parse','HEAD'],text=True).strip()=='05dc60d5cde74f7945cfd9a4b6c10fc7f0e10cff'
old=subprocess.check_output(['git','-C','fixture','show','HEAD:scripts/ci_protocol_peers.py'],text=True)
assert old==p.read_text()
assert '"target": "127.0.0.1:34302", "serverNames": ["localhost"]' in old and '"listen": "127.0.0.1"' in old
def one(s,a,b):assert s.count(a)==1;return s.replace(a,b)
s=one(old,'        elif HANDOVER_FIXTURE and name == "VLESS-XHTTP-H3":','        elif HANDOVER_FIXTURE and name == "VLESS-XHTTP-REALITY":\n            inbound["tag"] = "provider-xhttp-reality"\n        elif HANDOVER_FIXTURE and name == "VLESS-XHTTP-H3":')
s=one(s,'probe_tags.extend(["provider-xhttp-h3", "provider-hy2"])','probe_tags.extend(["provider-xhttp-h3", "provider-hy2", "provider-xhttp-reality"])')
s=one(s,'"inboundTag":["provider-xhttp","provider-hy2","provider-xhttp-h3"],"network":"udp","ip":["198.18.0.1"],"port":"34306"','"inboundTag":["provider-xhttp","provider-hy2","provider-xhttp-h3","provider-xhttp-reality"],"network":"udp","ip":["198.18.0.1"],"port":"34306"')
compile(s,str(p),'exec');p.write_text(s)
print('PH_LOCAL_REALITY_FIXTURE enabled only existing loopback authenticated peer on allowlisted synthetic endpoints')
