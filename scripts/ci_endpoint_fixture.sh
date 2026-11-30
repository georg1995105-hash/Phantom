#!/usr/bin/env bash
# Run only on a disposable GitHub Actions runner; never on VPN infrastructure.
set -euo pipefail
state="${RUNNER_TEMP:?GitHub Actions runner required}/phantom-endpoint-fixture"
case "${1:-}" in
  start)
    mkdir -p "$state"
    sudo ip addr add 192.0.2.200/32 dev lo
    sudo ip addr add 192.0.2.201/32 dev lo
    if [[ "${PHANTOM_ENDPOINT_FIXTURE_IPV6:-0}" == 1 ]]; then
      sudo ip -6 addr add 2001:db8:1::200/128 dev lo
    fi
    # exec keeps the recorded PID equal to the actual DNS process, so cleanup
    # cannot accidentally leave a privileged loopback listener behind.
    sudo bash -c 'printf "%s\n" "$$" > "$1"; exec python3 "$2"' -- \
      "$state/dns.pid" "$GITHUB_WORKSPACE/scripts/ci_endpoint_dns.py" > "$state/dns.log" 2>&1 &
    for attempt in {1..30}; do
      if [[ -s "$state/dns.pid" ]] && sudo kill -0 "$(cat "$state/dns.pid")" 2>/dev/null; then
        if python3 - <<'PY'
import socket, struct
query = b'\x51\x41\x01\x00\x00\x01' + b'\0' * 6 + b'\x07tuic-v4\x07phantom\x04test\0\0\x01\0\x01'
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    sock.settimeout(.4)
    sock.sendto(query, ('127.0.0.1', 53))
    answer = sock.recv(1024)
    assert answer[:2] == query[:2] and struct.unpack('!H', answer[6:8])[0] == 2
PY
        then exit 0; fi
      fi
      sleep .2
    done
    cat "$state/dns.log"
    exit 1
    ;;
  stop)
    if [[ -s "$state/dns.pid" ]]; then sudo kill "$(cat "$state/dns.pid")" 2>/dev/null || true; fi
    sudo ip addr del 192.0.2.200/32 dev lo 2>/dev/null || true
    sudo ip addr del 192.0.2.201/32 dev lo 2>/dev/null || true
    sudo ip -6 addr del 2001:db8:1::200/128 dev lo 2>/dev/null || true
    ;;
  *) echo "usage: ci_endpoint_fixture.sh start|stop" >&2; exit 2;;
esac
