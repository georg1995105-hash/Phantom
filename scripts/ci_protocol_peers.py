"""Loopback-only protocol peers for Android emulator instrumentation."""
import base64
import hashlib
import http.server
import json
import os
from pathlib import Path
import secrets
import socket
import socketserver
import struct
import threading
import subprocess
import sys
import tempfile
import time
import uuid


def beta083_family_matrix_enabled():
    # QA-only local peers; no production provider data and no new service.
    if (os.environ.get("PHANTOM_QA_FAMILY_MATRIX") != "1"
            or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted"
            or os.environ.get("GITHUB_REPOSITORY") != "georg1995105-hash/Phantom"
            or os.environ.get("GITHUB_REF") != "refs/heads/main"
            or os.environ.get("GITHUB_WORKFLOW_REF") !=
                "georg1995105-hash/Phantom/.github/workflows/qa-signed-083-family-matrix.yml@refs/heads/main"
            or os.environ.get("GITHUB_EVENT_NAME") != "workflow_dispatch"
            or os.environ.get("GITHUB_ACTOR") != "georg1995105-hash"
            or os.environ.get("GITHUB_TRIGGERING_ACTOR") != "georg1995105-hash"
            or os.environ.get("STANDALONE_BETA") != "true"):
        return False
    event=json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    if event.get("inputs"):
        return False
    root=Path(os.environ.get("GITHUB_WORKSPACE","/nonexistent"))
    source=root/"signed/source-commit.txt"
    apk=root/"signed/Phantom.apk"
    if not source.is_file() or source.read_text().strip()!="a204dc61236eb69ad4865e37d7ba93568623d55f" or not apk.is_file():
        return False
    with apk.open("rb") as stream:
        return hashlib.file_digest(stream,"sha256").hexdigest()=="604ad531205eacffb6153d14a585a2c93c87048b40a69fcdc491ab720c1b4727"


def beta083_public_fixture_enabled():
    if os.environ.get("GITHUB_WORKFLOW_REF") == "georg1995105-hash/Phantom/.github/workflows/qa-signed-083-family-matrix.yml@refs/heads/main":
        return False
    # Only the trusted private signed proof on a disposable Actions runner.
    # No public production endpoint or test CA is introduced.
    source = Path(os.environ.get("GITHUB_WORKSPACE", "/nonexistent")) / "signed/source-commit.txt"
    if not source.is_file() or source.read_text().strip() != "a204dc61236eb69ad4865e37d7ba93568623d55f":
        return False
    if os.environ.get("STANDALONE_BETA") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        return False
    if os.environ.get("GITHUB_REPOSITORY") != "georg1995105-hash/Phantom" or os.environ.get("GITHUB_REF") != "refs/heads/main":
        return False
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    if os.environ.get("GITHUB_WORKFLOW_REF") == "georg1995105-hash/Phantom/.github/workflows/qa-signed-083-replay.yml@refs/heads/main":
        if (os.environ.get("GITHUB_EVENT_NAME") != "workflow_dispatch"
                or os.environ.get("GITHUB_ACTOR") != "georg1995105-hash"
                or os.environ.get("GITHUB_TRIGGERING_ACTOR") != "georg1995105-hash"
                or event.get("inputs")):
            return False
        root = source.parent.parent
        for relative, expected in {
            "signed/Phantom.apk": "604ad531205eacffb6153d14a585a2c93c87048b40a69fcdc491ab720c1b4727",
            "previous-beta.apk": "89a2a3446f29a128a5585472e7d65df674ed3e88dbaaa0b0b82e6b6f889e6892",
        }.items():
            candidate = root / relative
            if not candidate.is_file():
                return False
            with candidate.open("rb") as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
                    return False
        return True
    inputs = event["inputs"]
    return (inputs.get("source_sha") == source.read_text().strip()
        and str(inputs.get("standalone_beta")).lower() == "true"
        and str(inputs.get("private_candidate")).lower() == "true"
        and str(inputs.get("publish_release")).lower() == "false"
        and str(inputs.get("promote_private")).lower() == "false"
        and inputs.get("beta_base_run") == "52592559354"
        and inputs.get("release_channel") == "stable"
        and all(inputs.get(k, "") == "" for k in ("private_base_run", "candidate_run_id", "candidate_apk_sha256")))


def provider_balance(uid, host, port, stream):
    def outbound(tag, address, endpoint_port):
        return {"tag": tag, "protocol": "vless",
                "settings": {"vnext": [{"address": address, "port": endpoint_port,
                                       "users": [{"id": uid, "encryption": "none"}]}]},
                "streamSettings": stream}

    return [{
        "remarks": "Автовыбор",
        "inbounds": [
            {"tag": "monitor", "protocol": "dokodemo-door"},
            {"tag": "client", "protocol": "socks",
             "sniffing": {"enabled": True, "routeOnly": True, "destOverride": ["http", "tls", "quic"]}},
        ],
        "outbounds": [
            {"tag": "block", "protocol": "blackhole"},
            outbound("pool-offline", "127.0.0.1", 34999),
            {**outbound("fallback", "entry.phantom.test", port),
             "streamSettings": {**stream, "sockopt": {"domainStrategy": "ForceIPv4"}}},
            {"tag": "lan-dns", "protocol": "freedom", "settings": {"finalRules": [
                {"action": "allow", "network": "udp", "ip": [host + "/32"], "port": 34303},
                {"action": "block"}]}},
        ],
        "dns": {"tag": "provider-dns", "queryStrategy": "UseIPv4",
                "hosts": {"through-tun.phantom.test": "198.18.0.1"},
                "servers": [{"address": host, "port": 34303}]},
        "burstObservatory": {"subjectSelector": ["pool-"], "pingConfig": {
            "destination": "http://127.0.0.1:34301/Observe",
            "interval": "10s", "timeout": "1s", "sampling": 1,
        }},
        "routing": {
            "balancers": [{"tag": "auto", "selector": ["pool-"], "fallbackTag": "fallback",
                           "strategy": {"type": "leastLoad"}}],
            "rules": [
                {"type": "field", "inboundTag": ["monitor"], "outboundTag": "block"},
                {"type": "field", "inboundTag": ["provider-dns"], "outboundTag": "lan-dns"},
                {"type": "field", "inboundTag": ["client"], "balancerTag": "auto"},
            ],
        },
    }]


def prepare(directory, xray, singbox):
    family_matrix = beta083_family_matrix_enabled()
    cert, key = (str(directory / n) for n in ("cert.pem", "key.pem"))
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-keyout", key, "-out", cert], check=True,
                   stderr=subprocess.DEVNULL)
    digest = hashlib.sha256(subprocess.check_output(
        ["openssl", "x509", "-in", cert, "-outform", "DER"])).hexdigest()
    tls = {"certificates": [{"certificateFile": cert, "keyFile": key}]}
    uid, password = str(uuid.uuid4()), secrets.token_hex(16)
    host = "10.0.2.2"
    x_in, s_in, cases = [], [], {}
    balance = None
    keys = subprocess.check_output([xray, "x25519"], text=True).splitlines()
    private, public = [line.split(":", 1)[1].strip() for line in keys[:2]]
    sid = secrets.token_hex(4)

    for index, (name, network, security) in enumerate([
        ("VLESS-TCP", "raw", "none"), ("VLESS-WS", "ws", "none"),
        ("VLESS-gRPC", "grpc", "none"), ("VLESS-XHTTP", "xhttp", "none"),
        ("VLESS-HTTPUpgrade", "httpupgrade", "none"), ("VLESS-mKCP", "mkcp", "none"),
        ("VLESS-Vision-REALITY", "raw", "reality"), ("VLESS-XHTTP-REALITY", "xhttp", "reality"),
        ("VLESS-XHTTP-H3", "xhttp", "tls"),
        ("VLESS-TCP-HTTP", "raw", "none"),
    ]):
        port = 34100 + index
        stream = {"network": network, "security": security}
        query = f"type={network}&security={security}"
        user = {"id": uid}
        if name == "VLESS-TCP-HTTP":
            stream["rawSettings"] = {"header": {"type": "http", "request": {"path": ["/phantom"]}}}
            query += "&headerType=http&path=%2Fphantom"
        if network in ("ws", "xhttp", "httpupgrade"):
            stream[network + "Settings"] = {"path": "/phantom"}
            query += "&path=%2Fphantom"
        if network == "grpc":
            stream["grpcSettings"] = {"serviceName": "phantom"}
            query += "&serviceName=phantom"
        if security == "reality":
            stream["realitySettings"] = {"target": "127.0.0.1:34302", "serverNames": ["localhost"],
                                         "privateKey": private, "shortIds": [sid]}
            query += f"&sni=localhost&pbk={public}&sid={sid}&fp=chrome"
            if network == "raw":
                user["flow"] = "xtls-rprx-vision"
                query += "&flow=xtls-rprx-vision"
        if security == "tls":
            stream["tlsSettings"] = {**tls, "alpn": ["h3"]}
            query += f"&sni=localhost&alpn=h3&pcs={digest}"
        inbound = {"port": port, "listen": "127.0.0.1", "protocol": "vless",
                   "settings": {"clients": [user], "decryption": "none"}, "streamSettings": stream}
        if name == "VLESS-XHTTP":
            inbound["tag"] = "provider-xhttp"
            balance = provider_balance(uid, host, port, stream)
        x_in.append(inbound)
        cases[name] = f"vless://{uid}@{host}:{port}?{query}"
    # Use independent implementations for the remaining protocols.
    for offset, protocol in enumerate(("vmess", "trojan", "shadowsocks", "hysteria2", "tuic", "anytls")):
        port = 34200 + offset
        inbound = {"type": protocol, "listen": "127.0.0.1", "listen_port": port}
        if family_matrix:
            inbound["tag"] = "qa-" + protocol
        if protocol == "vmess":
            inbound["users"] = [{"uuid": uid}]
            profile = {"v": "2", "ps": "VMess", "add": host, "port": str(port), "id": uid, "net": "tcp"}
            link = "vmess://" + base64.b64encode(json.dumps(profile).encode()).decode()
        elif protocol == "shadowsocks":
            inbound.update(method="aes-128-gcm", password=password)
            auth = base64.urlsafe_b64encode(f"aes-128-gcm:{password}".encode()).decode().rstrip("=")
            link = f"ss://{auth}@{host}:{port}"
        else:
            inbound["tls"] = {"enabled": True, "certificate_path": cert, "key_path": key}
            inbound["users"] = [{"password": password}]
            auth = password
            if protocol == "tuic":
                inbound["users"][0]["uuid"] = uid
                auth = uid + ":" + password
            if protocol in ("tuic", "hysteria2"):
                inbound["tls"]["alpn"] = ["h3"]
            query = "security=tls&sni=localhost"
            if protocol == "tuic":
                query += "&alpn=h3"
            if protocol in ("tuic", "anytls"):
                query += "&insecure=1"
            else:
                query += "&pcs=" + digest
            link = f"{protocol}://{auth}@{host}:{port}?{query}"
        s_in.append(inbound)
        cases[protocol] = link
        if protocol == "tuic" and os.environ.get("PHANTOM_ENDPOINT_FIXTURE") == "1":
            # These documentation-prefix addresses are assigned ONLY to this
            # disposable runner's loopback by ci_endpoint_fixture.sh.
            extra = json.loads(json.dumps(inbound))
            extra.update(listen="192.0.2.200", tag="endpoint-fallback")
            s_in.append(extra)
            cases["tuic-fallback-v4"] = link.replace(host, "tuic-v4.phantom.test")
            if os.environ.get("PHANTOM_ENDPOINT_FIXTURE_IPV6") == "1":
                extra6 = json.loads(json.dumps(inbound))
                extra6.update(listen="2001:db8:1::200", tag="endpoint-fallback-v6")
                s_in.append(extra6)
                cases["tuic-fallback-v6"] = link.replace(host, "tuic-v6.phantom.test")
    # All peers bind only to runner loopback. Limit egress to the test origin
    # and, on the XHTTP peer, Phantom's certificate-checked HTTPS probes.
    origin_only = {"protocol": "freedom", "settings": {"finalRules": [
        {"action": "allow", "ip": ["127.0.0.1/32"], "port": "34301", "network": "tcp"},
        {"action": "block"}]}}
    connectivity = {"tag": "connectivity", "protocol": "freedom"}
    transfer = {"tag": "transfer", "protocol": "freedom", "settings": {
        "redirect": "127.0.0.1:34301",
        # Xray applies its private-address guard after rewriting the destination.
        # Allow just this loopback origin, as for the other test peers.
        "finalRules": [
            {"action": "allow", "ip": ["127.0.0.1/32"], "port": "34301", "network": "tcp"},
            {"action": "block"},
        ],
    }}
    xray_server = {"inbounds": x_in, "outbounds": [origin_only, connectivity, transfer],
                   "routing": {"rules": [
                       {"type": "field", "inboundTag": ["provider-xhttp"], "network": "tcp",
                        "ip": ["198.18.0.1"], "port": "34301", "outboundTag": "transfer"},
                       {"type": "field", "inboundTag": ["provider-xhttp"], "network": "tcp",
                        "port": "443", "domain": ["full:www.gstatic.com", "full:cp.cloudflare.com",
                                                 "full:example.com"], "outboundTag": "connectivity"},
                   ]}}
    if beta083_public_fixture_enabled():
        Probe.subscription_access = directory / "subscription-peer-access.log"
        xray_server["log"] = {"access": str(Probe.subscription_access), "loglevel": "warning"}
        xray_server["routing"]["rules"].append({
            "type": "field", "inboundTag": ["provider-xhttp"], "network": "tcp",
            "port": "443", "domain": ["full:raw.githubusercontent.com"], "outboundTag": "connectivity"})
    singbox_server = {"inbounds": s_in, "outbounds": [{"type": "direct"}],
                     "route": {"rules": [
                         {"ip_cidr": ["198.18.0.1/32"], "port": [34301, 34303],
                          "action": "route-options", "override_address": "127.0.0.1"},
                         {"port": [34304], "action": "reject"}]}}
    if family_matrix:
        # Keep the existing independent server routing. Only add synthetic
        # tags and local log counters, never output profile contents.
        Probe.matrix_access = directory / "family-peer-access.log"
        singbox_server["log"] = {"level":"info","output":str(Probe.matrix_access),"timestamp":True}
    for file, config in (("x.json", xray_server), ("s.json", singbox_server)):
        (directory / file).write_text(json.dumps(config))
    return cases, balance, [
        [xray, "run", "-c", str(directory / "x.json")],
        [singbox, "run", "-c", str(directory / "s.json")],
        ["openssl", "s_server", "-accept", "127.0.0.1:34302", "-cert", cert, "-key", key,
         "-alpn", "h2,http/1.1", "-www", "-quiet"],
    ]


class DnsPeer(socketserver.BaseRequestHandler):
    def handle(self):
        query, sock = self.request
        question = b"\x05entry\x07phantom\x04test\x00"
        if len(query) < 12 or not query[12:].startswith(question):
            return
        end = 12 + len(question) + 4
        is_a = query[end - 4:end] == b"\x00\x01\x00\x01"
        reply = query[:2] + b"\x81\x80" + struct.pack("!4H", 1, int(is_a), 0, 0) + query[12:end]
        if is_a:
            reply += bytes.fromhex("c00c000100010000001e0004") + socket.inet_aton("10.0.2.2")
        sock.sendto(reply, self.client_address)


class TcpEntry(socketserver.BaseRequestHandler):
    empty = 0
    payloads = 0
    lock = threading.Lock()

    def handle(self):
        self.request.settimeout(5)
        try:
            data = self.request.recv(1)
        except OSError:
            return
        with self.lock:
            if data:
                TcpEntry.payloads += 1
            else:
                TcpEntry.empty += 1


class BridgeUdpPeer(socketserver.BaseRequestHandler):
    packets = 0
    lock = threading.Lock()

    def handle(self):
        data, sock = self.request
        with self.lock:
            BridgeUdpPeer.packets += 1
        sock.sendto(data, self.client_address)


class EndpointBlackhole(socketserver.BaseRequestHandler):
    packets = 0
    lock = threading.Lock()

    def handle(self):
        with self.lock:
            EndpointBlackhole.packets += 1
        # Consume real QUIC packets without sending ICMP or a response.


class Probe(http.server.BaseHTTPRequestHandler):
    bridge_tcp = 0
    bridge_lock = threading.Lock()
    subscription_access = None
    matrix_access = None
    transfer_lock = threading.Lock()
    transfer_events = {}

    def record_transfer(self, proof_id, **values):
        if not proof_id:
            return
        with Probe.transfer_lock:
            Probe.transfer_events.setdefault(proof_id, {}).update(values)

    def do_GET(self):
        if self.path == "/FamilyMatrixCounts" and Probe.matrix_access is not None:
            rows = Probe.matrix_access.read_text(errors="replace").splitlines() if Probe.matrix_access.is_file() else []
            tags=("qa-vmess","qa-trojan","qa-shadowsocks","qa-hysteria2","qa-tuic","qa-anytls","endpoint-fallback","endpoint-fallback-v6")
            counts={tag:{"refresh":0,"transfer":0} for tag in tags}
            for line in rows:
                # Match per inbound tag and exact destination. Logs themselves
                # never leave the disposable runner.
                if "connection to " not in line:
                    continue
                for tag in tags:
                    if "["+tag+"]" not in line:
                        continue
                    if "connection to raw.githubusercontent.com:443" in line:
                        counts[tag]["refresh"]+=1
                    if any("connection to "+dest in line for dest in ("198.18.0.1:34301","127.0.0.1:34301")):
                        counts[tag]["transfer"]+=1
            body=json.dumps(counts).encode()
            self.send_response(200)
            self.send_header("Content-Length",str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/VpnTransferProof/") and (Probe.subscription_access is not None or Probe.matrix_access is not None):
            proof_id = self.path.rsplit("/", 1)[-1]
            if len(proof_id) != 16 or any(c not in "0123456789abcdef" for c in proof_id):
                self.send_error(400)
                return
            rows = Probe.subscription_access.read_text(errors="replace").splitlines() if Probe.subscription_access is not None and Probe.subscription_access.is_file() else []
            accepted = sum(1 for line in rows if "accepted" in line and
                ("tcp:198.18.0.1:34301" in line or "tcp:127.0.0.1:34301" in line))
            with Probe.transfer_lock:
                request = dict(Probe.transfer_events.get(proof_id, {}))
            body = json.dumps({"peerAccepted": accepted, "request": request}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/SubscriptionRouteCounts" and Probe.subscription_access is not None:
            rows = Probe.subscription_access.read_text(errors="replace").splitlines() if Probe.subscription_access.is_file() else []
            count = sum(1 for line in rows if "accepted" in line and "tcp:raw.githubusercontent.com:443" in line)
            body = json.dumps({"count": count}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/EndpointHoleCounts":
            with EndpointBlackhole.lock:
                body = json.dumps({"packets": EndpointBlackhole.packets}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/BridgeAuthCounts":
            with Probe.bridge_lock, BridgeUdpPeer.lock:
                body = json.dumps([Probe.bridge_tcp, BridgeUdpPeer.packets]).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/BridgeAuthPayload":
            with Probe.bridge_lock:
                Probe.bridge_tcp += 1
        if self.path == "/TcpEntryCounts":
            with TcpEntry.lock:
                body = json.dumps([TcpEntry.empty, TcpEntry.payloads]).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        time.sleep(.05)
        self.send_response(204)
        self.end_headers()

    def do_POST(self):
        proof_id = self.headers.get("X-Phantom-Proof-Id", "")
        if len(proof_id) != 16 or any(c not in "0123456789abcdef" for c in proof_id):
            proof_id = ""
        self.record_transfer(proof_id, headers=True)
        if self.path != "/VpnTransfer" or self.headers.get("Content-Length") != "1048576":
            self.record_transfer(proof_id, invalidRequest=True)
            self.send_error(400)
            return
        try:
            received = self.rfile.read(1048576)
            self.record_transfer(proof_id, uploadBytes=len(received))
            if len(received) != 1048576:
                self.send_error(400)
                return
            body = hashlib.sha256(received).digest() * 32768
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.record_transfer(proof_id, responseHeaders=True)
            self.wfile.write(body)
            self.record_transfer(proof_id, responseBytes=len(body))
        except (OSError, EOFError) as error:
            self.record_transfer(proof_id, error=type(error).__name__)
            raise


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temporary:
        cases, balance, commands = prepare(Path(temporary), *sys.argv[1:3])
        children = []
        try:
            for command in commands:
                children.append(subprocess.Popen(command))
            time.sleep(1)
            if any(child.poll() is not None for child in children):
                raise RuntimeError("A protocol peer failed to start")
            path = Path(sys.argv[3])
            path.parent.mkdir(parents=True, exist_ok=True)
            path.with_name("provider-balance.json").write_text(json.dumps(balance))
            observed = json.loads(json.dumps(balance))
            config = observed[0]
            config.pop("burstObservatory")
            config["observatory"] = {"subjectSelector": ["live-"], "enableConcurrency": True,
                                     "probeURL": "http://127.0.0.1:34301/Observe", "probeInterval": "10s"}
            config["outbounds"][2]["tag"] = "live-secondary"
            config["routing"]["balancers"] = [{"tag": "auto", "selector": ["live-"],
                                               "strategy": {"type": "leastPing"}}]
            path.with_name("observed-balance.json").write_text(json.dumps(observed))
            path.write_text(json.dumps(cases))
            if os.environ.get("PHANTOM_ENDPOINT_FIXTURE") == "1":
                server = socketserver.UDPServer(("192.0.2.201", 34204), EndpointBlackhole)
                threading.Thread(target=server.serve_forever, daemon=True).start()
            for server in (socketserver.UDPServer(("127.0.0.1", 34303), DnsPeer),
                           socketserver.UDPServer(("127.0.0.1", 34305), BridgeUdpPeer),
                           socketserver.ThreadingTCPServer(("127.0.0.1", 34304), TcpEntry)):
                threading.Thread(target=server.serve_forever, daemon=True).start()
            http.server.ThreadingHTTPServer(("127.0.0.1", 34301), Probe).serve_forever()
        finally:
            for child in children:
                child.terminate()
