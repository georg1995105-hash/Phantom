#!/usr/bin/env bash
set -euo pipefail
cd fixture
python3 -u ../tools/mobile-xhttp/acceptance/h3_pair.py
python3 -u ../tools/mobile-xhttp/acceptance/clean_pairs.py
r=0
python3 -u ../tools/mobile-xhttp/acceptance/lab_overlap.py || r=1
python3 -u ../tools/mobile-xhttp/acceptance/remaining.py reverse || r=1
python3 -u ../tools/mobile-xhttp/acceptance/remaining.py reality || r=1
exit "$r"
