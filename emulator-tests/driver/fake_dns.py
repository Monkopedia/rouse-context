"""The emulator's only DNS server.

Answers names under the test domain with the host's address and everything else
with NXDOMAIN, so nothing on the emulator can look up the live relay. Every
query is logged, which is what the run checks for live-domain lookups.
"""

import socketserver
import struct
import sys

from hosts import DOMAIN, HOST_FROM_EMULATOR

TYPE_A = 1
NXDOMAIN = 3


def parse_question(packet):
    labels, pos = [], 12
    while packet[pos]:
        length = packet[pos]
        labels.append(packet[pos + 1:pos + 1 + length].decode("ascii", "replace"))
        pos += length + 1
    qtype = struct.unpack("!H", packet[pos + 1:pos + 3])[0]
    return ".".join(labels).lower(), qtype, packet[12:pos + 5]


def answer(packet):
    """Returns (name, qtype, response bytes) for one query."""
    name, qtype, question = parse_question(packet)
    ours = name == DOMAIN or name.endswith("." + DOMAIN)
    records = b""
    if ours and qtype == TYPE_A:
        address = bytes(int(part) for part in HOST_FROM_EMULATOR.split("."))
        records = struct.pack("!HHHIH", 0xC00C, TYPE_A, 1, 60, 4) + address
    flags = 0x8180 | (0 if ours else NXDOMAIN)
    header = packet[:2] + struct.pack("!HHHHH", flags, 1, 1 if records else 0, 0, 0)
    return name, qtype, header + question + records


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        packet, sock = self.request
        try:
            name, qtype, response = answer(packet)
        except (IndexError, struct.error):
            print("malformed query", flush=True)
            return
        print(f"query {name} type={qtype}", flush=True)
        sock.sendto(response, self.client_address)


if __name__ == "__main__":
    with socketserver.ThreadingUDPServer((sys.argv[1], int(sys.argv[2])), Handler) as server:
        server.serve_forever()
