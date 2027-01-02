"""A stand-in for the public certificate authority (ACME).

The relay's real ACME client talks to it: account, order, finalize, download.
Every authorization is already valid, as GTS reuses them, so the relay never
runs the DNS-01 challenge: DNS validation is NOT covered by this run. Request
signatures are not checked either. Certificates are real ones, signed by the
run's throwaway CA for the key in the CSR.
"""

import base64
import json
import subprocess
import sys
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PORT = 14000
BASE = f"http://127.0.0.1:{PORT}"


def unb64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def sign(ca_dir, csr_der, names):
    with tempfile.TemporaryDirectory() as tmp:
        csr, ext = Path(tmp, "csr.der"), Path(tmp, "ext.cnf")
        csr.write_bytes(csr_der)
        ext.write_text(
            "subjectAltName=" + ",".join(f"DNS:{name}" for name in names)
            + "\nextendedKeyUsage=serverAuth\nkeyUsage=digitalSignature\n"
            "basicConstraints=critical,CA:false\n"
        )
        cert = subprocess.run(
            ["openssl", "x509", "-req", "-inform", "DER", "-in", csr, "-days", "30",
             "-CA", ca_dir / "ca.pem", "-CAkey", ca_dir / "ca.key", "-extfile", ext],
            check=True, capture_output=True, text=True,
        ).stdout
    return cert + (ca_dir / "ca.pem").read_text()


class Handler(BaseHTTPRequestHandler):
    ca_dir = Path()
    orders = {}

    def reply(self, status, body=b"", location=None, content_type="application/json"):
        if not isinstance(body, bytes):
            body = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Replay-Nonce", "nonce")
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        if location:
            self.send_header("Location", BASE + location)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_HEAD(self):
        self.reply(200)

    def do_GET(self):
        self.reply(200, {
            "newNonce": f"{BASE}/nonce",
            "newAccount": f"{BASE}/account",
            "newOrder": f"{BASE}/order",
        })

    def order_json(self, number):
        order = self.orders[number]
        body = {
            "status": "valid" if order["cert"] else "ready",
            "identifiers": [{"type": "dns", "value": n} for n in order["names"]],
            "authorizations": [f"{BASE}/authz/{number}"],
            "finalize": f"{BASE}/finalize/{number}",
        }
        if order["cert"]:
            body["certificate"] = f"{BASE}/cert/{number}"
        return body

    def do_POST(self):
        jws = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        payload = json.loads(unb64(jws["payload"]) or b"{}")
        kind, _, number = self.path.strip("/").partition("/")
        if kind == "account":
            self.reply(201, {"status": "valid"}, "/account/1")
        elif kind == "order" and not number:
            number = str(len(self.orders) + 1)
            names = [i["value"] for i in payload["identifiers"]]
            self.orders[number] = {"names": names, "cert": None}
            self.reply(201, self.order_json(number), f"/order/{number}")
        elif kind == "order":
            self.reply(200, self.order_json(number))
        elif kind == "authz":
            self.reply(200, {"status": "valid", "challenges": []})
        elif kind == "finalize":
            order = self.orders[number]
            order["cert"] = sign(self.ca_dir, unb64(payload["csr"]), order["names"])
            print(f"issued {order['names']}", flush=True)
            self.reply(200, self.order_json(number), f"/order/{number}")
        elif kind == "cert":
            self.reply(200, self.orders[number]["cert"].encode(),
                       content_type="application/pem-certificate-chain")
        else:
            self.reply(404, {"type": "about:blank"})


if __name__ == "__main__":
    Handler.ca_dir = Path(sys.argv[1])
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
