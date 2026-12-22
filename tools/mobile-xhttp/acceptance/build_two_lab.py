#!/usr/bin/env python3
"""Two emulated architectures only, no changes to the complete release gate."""
import os,subprocess as sp,sys
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
p=Path('tools/mobile-xhttp/universal/build_engine.sh');q=Path('tools/mobile-xhttp/universal/package.sh')
base='a246fc8cc9e239b07d9bb4f66197de7098e60082'
def source(p):
 s=p.read_text()
 assert sp.check_output(['git','hash-object',str(p)],text=True).strip()=={'tools/mobile-xhttp/universal/build_engine.sh': 'd738f5eec452c14eb04abbfa0a9196c068cfdb60', 'tools/mobile-xhttp/universal/package.sh': 'd9b5bf392f8a2ba4c2422de9a30a7f03383bae9a'}[str(p)]
 return s
kind=sys.argv[1];assert kind in ('native','package')
def one(s,a,b):assert s.count(a)==1;return s.replace(a,b)
if kind=='native':
 cmd=one(source(p),'bind -target=android -androidapi 24','bind -target=android/386,android/amd64 -androidapi 24')
 cmd=one(cmd,'python3 tools/mobile-xhttp/universal/canonical_aar.py app/libs/libv2ray.aar','python3 tools/mobile-xhttp/acceptance/two_native_identity.py app/libs/libv2ray.aar aar')
else:
 cmd=one(source(q),'python3 scripts/audit_universal_apk.py app/build/outputs/apk/release/app-release-unsigned.apk','python3 tools/mobile-xhttp/acceptance/two_native_identity.py app/build/outputs/apk/release/app-release-unsigned.apk apk')
# The universal auditor still enforces four ABI for any distributed file; this
# wrapper produces only a local two-ABI AVD test fixture and never uploads it.
sp.run(['bash','-euo','pipefail','-c',cmd],check=True)
