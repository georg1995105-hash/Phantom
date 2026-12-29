"""Loopback-only protocol peers for Android emulator instrumentation."""
import base64
import copy
import hashlib
import http.server
import json
import os
from pathlib import Path
import secrets
import select
import socket
import socketserver
import ssl
import struct
import threading
import subprocess
import sys
import tempfile
import time
import uuid


HANDOVER_FIXTURE = os.environ.get("PHANTOM_HANDOVER_FIXTURE") == "1"
DE_FAILOVER = os.environ.get("PHANTOM_DE_FAILOVER") == "1"
DE_TAGS = ("proxy", "se", "fi", "nl")
DE_PORTS = dict(zip(DE_TAGS, (34450, 34451, 34452, 34453)))
OWNER_TLS = bool(os.environ.get("PHANTOM_OWNER_TLS_CERT") and os.environ.get("PHANTOM_OWNER_TLS_KEY"))
CHECK_HOSTS = ("www.gstatic.com", "cp.cloudflare.com", "example.com")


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
        elif name == "VLESS-XHTTP-REALITY":
            inbound["tag"] = "provider-xhttp-reality"
        elif HANDOVER_FIXTURE and name == "VLESS-XHTTP-H3":
            inbound["tag"] = "provider-xhttp-h3"
        x_in.append(inbound)
        cases[name] = f"vless://{uid}@{host}:{port}?{query}"
    # Use independent implementations for the remaining protocols.
    for offset, protocol in enumerate(("vmess", "trojan", "shadowsocks", "hysteria2", "tuic", "anytls")):
        port = 34200 + offset
        inbound = {"type": protocol, "listen": "127.0.0.1", "listen_port": port}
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
        if HANDOVER_FIXTURE and protocol == "hysteria2":
            # Use the same generated URI, credential, port and certificate.
            # Only in the handover fixture, route all three peers through
            # Xray's identical restricted egress and HTTPS fault injection.
            x_in.append({"tag": "provider-hy2", "listen": "127.0.0.1", "port": port,
                         "protocol": "hysteria", "settings": {"version": 2, "users": [{"auth": auth}]},
                         "streamSettings": {"network": "hysteria", "security": "tls",
                                            "tlsSettings": {**tls, "alpn": ["h3"]},
                                            "hysteriaSettings": {"version": 2}}})
        else:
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
    # All peers bind only to runner loopback. Limit Xray egress to the test
    # origin and, on these inbounds, Phantom's certificate-checked HTTPS probes.
    probe_tags = ["provider-xhttp", "provider-xhttp-reality"]
    if DE_FAILOVER:
        template = next(inbound for inbound in x_in if inbound.get("tag") == "provider-xhttp-reality")
        base_uri = cases["VLESS-XHTTP-REALITY"]
        for region, entry_port in DE_PORTS.items():
            tag = f"de-fixture-{region}"
            x_in.append(dict(copy.deepcopy(template), tag=tag, port=entry_port + 10))
            probe_tags.append(tag)
            cases[f"DE-FAILOVER-{region}"] = base_uri.replace(
                f"@{host}:{template['port']}?", f"@{host}:{entry_port}?")
    if HANDOVER_FIXTURE:
        probe_tags.extend(["provider-xhttp-h3", "provider-hy2"])
    origin_only = {"protocol": "freedom", "settings": {"finalRules": [
        {"action": "allow", "ip": ["127.0.0.1/32"], "port": "34301", "network": "tcp"},
        {"action": "block"}]}}
    connectivity = {"tag": "connectivity", "protocol": "freedom"}
    if HANDOVER_FIXTURE:
        connectivity.update(protocol="http", settings={"servers": [{"address": "127.0.0.1", "port": 34301}]})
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
                       {"type": "field", "inboundTag": probe_tags, "network": "tcp",
                        "ip": ["198.18.0.1"], "port": "34301", "outboundTag": "transfer"},
                       {"type": "field", "inboundTag": probe_tags, "network": "tcp",
                        "port": "443", "domain": ["full:" + name for name in CHECK_HOSTS], "outboundTag": "connectivity"},
                   ]}}
    if OWNER_TLS:
        xray_server["outbounds"].append({"tag": "owner-tls-origin", "protocol": "freedom", "settings": {
            "redirect": "127.0.0.1:34306", "finalRules": [
                {"action": "allow", "ip": ["127.0.0.1/32"], "port": "34306", "network": "tcp"},
                {"action": "block"},
            ]}})
        xray_server["routing"]["rules"].insert(0, {"type": "field", "inboundTag": probe_tags,
            "network": "tcp", "port": "34306", "domain": ["full:owner-sub.phantom.test", "full:wrong-sub.phantom.test"],
            "outboundTag": "owner-tls-origin"})
    if DE_FAILOVER:
        for index, region in enumerate(DE_TAGS):
            origin_port = 34310 + index
            origin_tag = f"de-origin-{region}"
            xray_server["outbounds"].append({
                "tag": origin_tag, "protocol": "freedom", "settings": {
                    "redirect": f"127.0.0.1:{origin_port}",
                    "finalRules": [
                        {"action": "allow", "ip": ["127.0.0.1/32"],
                         "port": str(origin_port), "network": "tcp"},
                        {"action": "block"},
                    ],
                },
            })
            xray_server["routing"]["rules"].insert(0, {
                "type": "field", "inboundTag": [f"de-fixture-{region}"],
                "network": "tcp", "port": "34306", "domain": ["full:owner-sub.phantom.test", "full:wrong-sub.phantom.test"],
                "outboundTag": origin_tag,
            })
        xray_server["routing"]["rules"].insert(0, {
            "type": "field", "inboundTag": [f"de-fixture-{region}" for region in DE_TAGS],
            "network": "tcp", "port": "34301", "domain": ["full:owner-health.phantom.test"],
            "outboundTag": "transfer",
        })
    for file, config in (("x.json", xray_server),
                         ("s.json", {"inbounds": s_in, "outbounds": [{"type": "direct"}],
                                     "route": {"rules": [
                                         {"ip_cidr": ["198.18.0.1/32"], "port": [34301, 34303],
                                          "action": "route-options", "override_address": "127.0.0.1"},
                                         {"port": [34304], "action": "reject"}]}})):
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


class DeTransportRelay(socketserver.BaseRequestHandler):
    lock = threading.Lock()
    enabled = set(DE_TAGS)

    def handle(self):
        region = self.server.region
        with self.lock:
            if region not in self.enabled:
                return
        try:
            with socket.create_connection(("127.0.0.1", self.server.server_address[1] + 10), timeout=2) as upstream:
                while True:
                    with self.lock:
                        if region not in self.enabled:
                            return
                    readable, _, _ = select.select([self.request, upstream], [], [], 0.1)
                    for source in readable:
                        chunk = source.recv(65536)
                        if not chunk:
                            return
                        destination = upstream if source is self.request else self.request
                        destination.sendall(chunk)
        except OSError:
            return


class Probe(http.server.BaseHTTPRequestHandler):
    owner_tls_count = 0
    de_subscription_counts = dict.fromkeys(DE_TAGS, 0)
    owner_tls_lock = threading.Lock()
    bridge_tcp = 0
    bridge_lock = threading.Lock()

    # One handover at a time on this disposable loopback peer. Each direction
    # accepts only one request per run, so a replay cannot replace a broken TCP flow.
    handover_lock = threading.Lock()
    handover = {}

    # Only the disposable handover peers use this CONNECT gate. Leave TLS and
    # certificate verification entirely end-to-end. No runner firewall changes.
    checks_blocked = threading.Event()
    passed_check = threading.Event()

    def do_CONNECT(self):
        host, _, port = self.path.partition(":")
        if not HANDOVER_FIXTURE or host not in CHECK_HOSTS or port != "443":
            self.send_error(403)
            return
        if Probe.checks_blocked.is_set():
            self.send_error(503)
            return
        with socket.create_connection((host, 443), timeout=5) as upstream:
            Probe.passed_check.set()
            self.send_response(200, "Connection Established")
            self.end_headers()
            while not Probe.checks_blocked.is_set():
                ready, _, _ = select.select([self.connection, upstream], [], [], 5)
                if not ready:
                    return
                for source in ready:
                    data = source.recv(65536)
                    if not data:
                        return
                    (upstream if source is self.connection else self.connection).sendall(data)

    def handover_request(self):
        token = self.headers.get("X-Handover")
        with Probe.handover_lock:
            if self.path == "/HandoverStart" and token:
                Probe.handover = dict(token=token, started=set(), prefix=threading.Event(),
                                      released=threading.Event())
            run = Probe.handover
            if not token or run.get("token") != token:
                self.send_error(400)
                return
            if self.path == "/HandoverReady":
                self.send_response(204 if run["prefix"].is_set() else 202)
                self.end_headers()
                return
            if self.path in run["started"]:
                self.send_error(409)
                return
            run["started"].add(self.path)

        if self.path in ("/HandoverBlock", "/HandoverRestore"):
            if not HANDOVER_FIXTURE or not Probe.passed_check.is_set():
                self.send_error(409)
                return
            if self.path == "/HandoverBlock":
                Probe.checks_blocked.set()
            else:
                Probe.checks_blocked.clear()
            self.send_response(204)
            self.end_headers()
            return
        if self.path == "/HandoverRelease":
            run["released"].set()
        if self.path in ("/HandoverStart", "/HandoverRelease"):
            self.send_response(204)
            self.end_headers()
            return
        if self.path == "/HandoverDownload":
            self.send_response(200)
            self.send_header("Content-Length", "1048576")
            self.end_headers()
            for chunk in range(64):
                # The last 256 KiB cannot enter any buffer before the driver
                # observes the destination network, even on a slow association.
                if chunk == 48 and not run["released"].wait(55):
                    return
                self.wfile.write(bytes([chunk]) * 16384)
                run["released"].wait(.15)
            return
        if self.path == "/HandoverUpload" and self.headers.get("Content-Length") == "1048576":
            self.connection.settimeout(55)
            prefix = self.rfile.read(65536)
            if len(prefix) == 65536:
                run["prefix"].set()
                content = prefix + self.rfile.read(1048576 - len(prefix))
                if len(content) == 1048576 and run["released"].is_set():
                    self.send_response(200)
                    self.send_header("Content-Length", "32")
                    self.end_headers()
                    self.wfile.write(hashlib.sha256(content).digest())
                    return
        self.send_error(400)

    def do_GET(self):
        if DE_FAILOVER and self.path == "/DeSubscriptionCounts":
            with Probe.owner_tls_lock:
                body = json.dumps(Probe.de_subscription_counts).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/OwnerTlsCount":
            with Probe.owner_tls_lock:
                body = json.dumps([Probe.owner_tls_count]).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path in ("/HandoverReady", "/HandoverDownload"):
            return self.handover_request()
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
        if DE_FAILOVER and self.path.startswith("/DeTransports/"):
            selection = self.path.removeprefix("/DeTransports/")
            enabled = set(selection.split(",")) if selection else set()
            if not enabled.issubset(DE_TAGS):
                self.send_error(400)
                return
            with DeTransportRelay.lock:
                DeTransportRelay.enabled = enabled
            self.send_response(204)
            self.end_headers()
            return
        if self.path in ("/HandoverStart", "/HandoverRelease", "/HandoverUpload",
                         "/HandoverBlock", "/HandoverRestore"):
            return self.handover_request()
        if self.path != "/VpnTransfer" or self.headers.get("Content-Length") != "1048576":
            self.send_error(400)
            return
        received = self.rfile.read(1048576)
        if len(received) != 1048576:
            self.send_error(400)
            return
        body = hashlib.sha256(received).digest() * 32768
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class OwnerTlsProbe(Probe):
    def do_GET(self):
        if DE_FAILOVER and self.path == "/OwnerCheck":
            self.send_response(204)
            self.end_headers()
            return
        if getattr(self.connection, "test_server_name", "") != "owner-sub.phantom.test":
            return self.send_error(421)
        if self.path != "/OwnerRegression/json":
            self.send_error(404)
            return
        with Probe.owner_tls_lock:
            Probe.owner_tls_count += 1
            region = getattr(self.server, "region", None)
            if region is not None:
                Probe.de_subscription_counts[region] += 1
        body = b'[{"remarks":"Owner regression fixture","outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.1","port":443,"users":[{"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}]}]},"streamSettings":{"network":"tcp","security":"none"}}]}]'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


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
            if OWNER_TLS:
                tls_server = http.server.ThreadingHTTPServer(("127.0.0.1", 34306), OwnerTlsProbe)
                tls_context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                tls_context.load_cert_chain(os.environ["PHANTOM_OWNER_TLS_CERT"], os.environ["PHANTOM_OWNER_TLS_KEY"])
                def require_sni(sock, name, ctx):
                    if name not in ("owner-sub.phantom.test", "wrong-sub.phantom.test"):
                        return ssl.ALERT_DESCRIPTION_UNRECOGNIZED_NAME
                    sock.test_server_name = name
                tls_context.set_servername_callback(require_sni)
                tls_server.socket = tls_context.wrap_socket(tls_server.socket, server_side=True)
                threading.Thread(target=tls_server.serve_forever, daemon=True).start()
            if DE_FAILOVER:
                for index, (region, entry_port) in enumerate(DE_PORTS.items()):
                    relay = socketserver.ThreadingTCPServer(("127.0.0.1", entry_port), DeTransportRelay)
                    relay.daemon_threads = True
                    relay.region = region
                    threading.Thread(target=relay.serve_forever, daemon=True).start()
                    origin = http.server.ThreadingHTTPServer(("127.0.0.1", 34310 + index), OwnerTlsProbe)
                    origin.region = region
                    origin.socket = tls_context.wrap_socket(origin.socket, server_side=True)
                    threading.Thread(target=origin.serve_forever, daemon=True).start()
            http.server.ThreadingHTTPServer(("127.0.0.1", 34301), Probe).serve_forever()
        finally:
            for child in children:
                child.terminate()
