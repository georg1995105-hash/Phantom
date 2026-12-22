#!/usr/bin/env bash
# Independent old->new pairs, same install within each pair. Neither arm
# counts as verified just because the other direction passes.
set -u
r=0
for direction in cell-wifi wifi-cell; do
  if ! (cd fixture && python3 -u scripts/app_ab_probe.py "$direction"); then
    echo "PH_PAIR_FAILED $direction"; r=1
  else
    echo "PH_PAIR_PASSED $direction"
  fi
done
exit "$r"
