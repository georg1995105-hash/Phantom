"""Regression tests for the Android handover verdict. No Android device or peers."""
import hashlib
import io
import json
from pathlib import Path
import tempfile
import threading
import unittest
from concurrent.futures import Future
from unittest.mock import Mock, patch

import ci_network_handover as test
import ci_protocol_peers as peers


HTTP = b"HTTP/1.0 200 OK\r\n\r\n"
BODY = b"".join(bytes([n]) * 16384 for n in range(64))


class FixtureTest(unittest.TestCase):
    def configs(self, enabled):
        # Exercise the actual JSON and URI generation without starting a peer.
        with tempfile.TemporaryDirectory() as tmp, patch.object(peers, "HANDOVER_FIXTURE", enabled), \
                patch.object(peers.subprocess, "run"), patch.object(peers.subprocess, "check_output",
                side_effect=[b"certificate", "a: mock1\nb: mock2"]):
            root = Path(tmp)
            cases, _, _ = peers.prepare(root, "xray", "sing-box")
            return cases, json.loads((root / "x.json").read_text()), json.loads((root / "s.json").read_text())

    def test_handover_peer_routes_and_link_guards(self):
        cases, xray, sing = self.configs(True)
        tags = {i["port"]: i["tag"] for i in xray["inbounds"] if "tag" in i}
        self.assertEqual(tags, {34103: "provider-xhttp", 34108: "provider-xhttp-h3", 34203: "provider-hy2"})
        for rule in xray["routing"]["rules"]:
            self.assertEqual(set(rule["inboundTag"]), set(tags.values()))
        self.assertEqual(xray["outbounds"][1]["protocol"], "http")
        self.assertFalse(any(i["listen_port"] == 34203 for i in sing["inbounds"]))
        hy = next(i for i in xray["inbounds"] if i["port"] == 34203)
        self.assertEqual(hy["settings"]["version"], 2)
        self.assertEqual(hy["streamSettings"]["network"], "hysteria")
        self.assertIn(hy["settings"]["users"][0]["auth"], cases["hysteria2"])
        for name in ("VLESS-XHTTP", "VLESS-XHTTP-H3", "hysteria2"):
            with self.subTest(name=name):
                self.assertEqual(test.fixture_uri(cases, name), cases[name])
                with self.assertRaises(AssertionError):
                    test.fixture_uri({name: cases[name].replace("10.0.2.2", "example.invalid")}, name)
        with self.assertRaises(AssertionError):
            test.fixture_uri(cases, "tuic")

    def test_other_scenarios_still_use_independent_hysteria_peer(self):
        _, xray, sing = self.configs(False)
        self.assertTrue(any(i["listen_port"] == 34203 and i["type"] == "hysteria2" for i in sing["inbounds"]))
        self.assertFalse(any(i["port"] == 34203 for i in xray["inbounds"]))
        self.assertEqual(xray["outbounds"][1]["protocol"], "freedom")
        for rule in xray["routing"]["rules"]:
            self.assertEqual(rule["inboundTag"], ["provider-xhttp"])

    def test_impairment_hits_the_selected_transport_and_is_removed(self):
        wifi = (test.WIFI, 20)
        for transport, match in (("VLESS-XHTTP", ["tcp"]),
                                 ("VLESS-XHTTP-H3", ["udp", "-d", "10.0.2.2", "--dport", "34108"]),
                                 ("hysteria2", ["udp", "-d", "10.0.2.2", "--dport", "34203"])):
            with self.subTest(transport=transport), patch.object(test.vpn, "adb", return_value="1") as adb, \
                    patch.multiple(test, toggle=Mock(), wait_route=Mock(return_value=wifi),
                                   short_probe=Mock(side_effect=[True, False]),
                                   route=lambda: wifi, tunnels=lambda: [1], prove=Mock()):
                test.stale_wifi([1], "profile", transport)
                for operation in ("-I", "-D"):
                    adb.assert_any_call("shell", "su", "0", "iptables", operation, "OUTPUT",
                                        "-o", "wlan0", "-p", *match, "-j", "DROP")


class StreamVerdictTest(unittest.TestCase):
    def simulate(self, download=BODY, upload_ok=True):
        # The independent post-switch 204, fresh transfer, profile, TUN and
        # session timer all pass. Only the two original streams can fail.
        before, after = (test.WIFI, 20), (test.CELL, 24)
        released = threading.Event()
        incoming, outgoing = Mock(), Mock()
        incoming.wait.return_value = outgoing.returncode = 0
        outgoing.stdin = io.BytesIO()
        response = io.BytesIO(HTTP + download)

        def read(size=-1):
            if size < 0:
                self.assertTrue(released.wait(3))
            return response.read(size)

        def reply(timeout):
            self.assertTrue(released.is_set())
            data = outgoing.stdin.getvalue().split(b"\r\n\r\n", 1)[1]
            self.assertEqual(len(data), 1048576)
            if not upload_ok:
                raise BrokenPipeError("upload was interrupted")
            return HTTP + hashlib.sha256(data).digest(), None

        def control(action, token):
            if action == "Release":
                self.assertTrue(changed.called)
                released.set()
            return True

        incoming.stdout.read.side_effect = read
        outgoing.communicate.side_effect = reply
        changed = Mock(return_value=after)
        fresh = Mock(return_value=after)
        with patch.object(test.subprocess, "Popen", side_effect=[incoming, outgoing]) as sockets, \
                patch.object(test.vpn, "snapshot", return_value=({"vpn_connected_since_elapsed": "50"}, True)), \
                patch.multiple(test, wait_route=Mock(return_value=before), short_probe=lambda: True,
                               control=control, physical_entry_payloads=lambda: 0, check_direct_path=lambda _: 3,
                               route=Mock(side_effect=[before, after, after]), tunnels=lambda: [1],
                               toggle=Mock(), wait_for_change=changed, prove=fresh):
            failures = test.switch(test.WIFI, test.CELL, [1], "profile")
        self.assertEqual(sockets.call_count, 2)
        fresh.assert_called_once()
        test.require_continuity(failures)

    def test_both_original_transfers_intact(self):
        self.simulate()

    def test_new_request_cannot_replace_broken_download(self):
        with self.assertRaisesRegex(AssertionError, "download:.*Truncated"):
            self.simulate(download=BODY[:65536])

    def test_new_request_cannot_replace_broken_upload(self):
        with self.assertRaisesRegex(AssertionError, "upload:.*BrokenPipe"):
            self.simulate(upload_ok=False)

    def test_equal_length_corruption_and_broken_upload_both_reported(self):
        with self.assertRaisesRegex(AssertionError, "download:.*Content mismatch.*upload:.*BrokenPipe"):
            self.simulate(download=BODY[:-1] + b"x", upload_ok=False)

    def test_false_return_is_not_a_pass(self):
        result = Future()
        result.set_result(False)
        with self.assertRaisesRegex(AssertionError, "upload:"):
            test.require_continuity(test.stream_failures({"upload": result}))

    def test_upload_session_restart_fails_and_restores_probes(self):
        token_actions = []
        gate = Mock()
        gate.getresponse.return_value.status = 503
        state = {"vpn_connected_since_elapsed": "51", "vpn_last_profile_ref": "profile"}
        wifi = (test.WIFI, 20)
        with patch.object(test.http.client, "HTTPConnection", return_value=gate), \
                patch.object(test.vpn, "snapshot", return_value=(state, True)), \
                patch.multiple(test, wait_route=Mock(return_value=wifi), route=lambda: wifi,
                               tunnels=lambda: [1], open_socket=Mock(), upload=Mock(),
                               control=lambda action, token: token_actions.append(action) or True):
            with self.assertRaisesRegex(AssertionError, "VPN restarted during upload"):
                test.upload_only([1], "profile", 50)
        self.assertEqual(token_actions, ["Start", "Block", "Ready", "Restore"])

    def test_peer_rejects_replayed_transfer(self):
        peer = Mock(headers={"X-Handover": "test"}, path="/HandoverStart")
        peer.rfile = io.BytesIO(BODY)
        with patch.object(peers.Probe, "handover", {}):
            peers.Probe.handover_request(peer)
            peer.path = "/HandoverRelease"
            peers.Probe.handover_request(peer)
            peer.headers["Content-Length"] = "1048576"
            peer.path = "/HandoverUpload"
            peers.Probe.handover_request(peer)
            peer.wfile.write.assert_called_once_with(hashlib.sha256(BODY).digest())
            peers.Probe.handover_request(peer)
            peer.send_error.assert_called_once_with(409)

    def test_probe_gate_is_restricted_and_no_upstream_used_while_blocked(self):
        blocked = threading.Event()
        blocked.set()
        with patch.object(peers, "HANDOVER_FIXTURE", True), \
                patch.object(peers.Probe, "checks_blocked", blocked), \
                patch.object(peers.socket, "create_connection") as connect:
            for path, code in (("example.com:443", 503), ("example.com:80", 403),
                               ("not-a-probe.invalid:443", 403)):
                peer = Mock(path=path)
                peers.Probe.do_CONNECT(peer)
                peer.send_error.assert_called_once_with(code)
            connect.assert_not_called()

    def test_cannot_release_before_cellular_is_lost(self):
        old = "NetworkAgentInfo{ network{23} CELLULAR }"
        wifi = (test.WIFI, 24)
        with patch.object(test.vpn, "adb", side_effect=[old, ""]) as query, \
                patch.multiple(test, wait_route=Mock(return_value=wifi), route=lambda: wifi,
                               tunnels=lambda: [1], toggle=Mock()):
            self.assertEqual(test.wait_for_change((test.CELL, 23), test.WIFI, [1]), wifi)
            test.toggle.assert_called_once_with("data", False)
            self.assertEqual(query.call_count, 2)


if __name__ == "__main__":
    unittest.main()
