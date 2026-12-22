#!/usr/bin/env bash
set -u
r=0
bash tools/mobile-xhttp/run_pairs.sh || r=1
for profile in VLESS-XHTTP-H3 hysteria2; do
 (cd fixture && python3 -u scripts/universal_transport.py "$profile") || r=1
done
exit "$r"
