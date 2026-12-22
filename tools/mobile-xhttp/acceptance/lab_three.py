#!/usr/bin/env python3
"""Use the existing test-only signer and the same short-lived identity; no production signing."""
import os,subprocess
from pathlib import Path
assert os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
s=Path('tools/mobile-xhttp/lab_resign.sh').read_text()
a='"$bt/apksigner" sign --ks "$key" --ks-pass env:QA_PASS --out "$out/new-lab.apk" app/build/outputs/apk/release/app-release-unsigned.apk'
assert s.count(a)==1
extra='"$bt/apksigner" sign --ks "$key" --ks-pass env:QA_PASS --out "$out/diagnostic-stock-services.apk" "$RUNNER_TEMP/diagnostic-stock-services.apk"'
s=s.replace(a,a+'\n'+extra)
s+="""\nc=$("$bt/apksigner" verify --print-certs "$out/diagnostic-stock-services.apk" | awk '/Signer #1 certificate SHA-256 digest:/{print $NF}')
test "$a" = "$c"
sha256sum "$out/diagnostic-stock-services.apk"
"""
subprocess.run(['bash','-euo','pipefail','-c',s],check=True)
