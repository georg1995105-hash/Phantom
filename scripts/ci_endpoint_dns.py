"""Disposable emulator DNS: synthetic TUIC A/AAAA plus normal upstream forwarding."""
import argparse
import ipaddress
from pathlib import Path
import socket
import socketserver
import struct


def question(packet):
    offset = 12
    labels = []
    while offset < len(packet):
        length = packet[offset]
        offset += 1
        if length == 0:
            break
        if length > 63 or offset + length > len(packet):
            raise ValueError("Malformed DNS question")
        labels.append(packet[offset:offset + length].decode("ascii"))
        offset += length
    kind, dns_class = struct.unpack("!HH", packet[offset:offset + 4])
    if dns_class != 1:
        raise ValueError("Unsupported DNS class")
    return ".".join(labels).lower(), kind, offset + 4


class Resolver(socketserver.BaseRequestHandler):
    upstream = "8.8.8.8"

    def handle(self):
        packet, socket_out = self.request
        try:
            host, kind, end = question(packet)
            if host in ("tuic-v4.phantom.test", "tuic-v6.phantom.test"):
                if kind == 1:
                    addresses = ["192.0.2.201"]
                    if host == "tuic-v4.phantom.test":
                        addresses.append("192.0.2.200")
                elif kind == 28 and host == "tuic-v6.phantom.test":
                    addresses = ["2001:db8:1::200"]
                else:
                    addresses = []
                response = packet[:2] + b"\x81\x80" + struct.pack("!4H", 1, len(addresses), 0, 0) + packet[12:end]
                for address in addresses:
                    packed = ipaddress.ip_address(address).packed
                    response += b"\xc0\x0c" + struct.pack("!HHIH", kind, 1, 1, len(packed)) + packed
                print(host, kind, addresses, flush=True)
            else:
                # Preserve unrelated app/HTTPS/QR traffic. The upstream is the
                # runner's actual resolver, never this local DNS listener.
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as forward:
                    forward.settimeout(4)
                    forward.sendto(packet, (self.upstream, 53))
                    response = forward.recv(65535)
            socket_out.sendto(response, self.client_address)
        except (OSError, ValueError, UnicodeError, struct.error):
            if len(packet) >= 12:
                socket_out.sendto(packet[:2] + b"\x81\x82" + packet[4:6] + b"\0" * 6 + packet[12:], self.client_address)


class Server(socketserver.ThreadingUDPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=53)
    args = parser.parse_args()
    resolvers = [line.split()[1] for line in Path("/etc/resolv.conf").read_text().splitlines()
                 if line.startswith("nameserver ") and len(line.split()) >= 2]
    Resolver.upstream = next((value for value in resolvers if ":" not in value and value != "127.0.0.1"), "8.8.8.8")
    print("Endpoint DNS listening on runner loopback", flush=True)
    with Server(("127.0.0.1", args.port), Resolver) as server:
        server.serve_forever()
