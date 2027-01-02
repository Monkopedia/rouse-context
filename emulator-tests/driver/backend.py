"""The services the phone talks to: throwaway CA, relay, ACME and DNS stand-ins."""

import json
import os
import socket
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

import fake_acme
from hosts import DOMAIN, LIVE_DOMAIN, RELAY_HOST

HERE = Path(__file__).resolve().parent
ADMIN_PORT = 14001

# No [github] repo and no token in the relay's environment: `/crash` cannot
# file issues. No Firebase account either, so storage is in memory.
RELAY_TOML = f"""
[server]
bind_addr = "127.0.0.1:443"
relay_hostname = "{RELAY_HOST}"
base_domain = "{DOMAIN}"

[tls]
cert_path = "{{dir}}/relay.pem"
key_path = "{{dir}}/relay.key"

[device_ca]
ca_key_path = "{{dir}}/device-ca.key"
ca_cert_path = "{{dir}}/device-ca.pem"

[provider_blocklist]
path = "{{dir}}/provider-blocklist.toml"

# A zone id plus token selects the relay's real ACME client; the fake CA never
# asks for a DNS challenge, so Cloudflare is never contacted.
[cloudflare]
zone_id = "emulator-e2e-no-such-zone"
api_token_env = "E2E_FAKE_CF_TOKEN"

[acme]
directory_url = "{fake_acme.BASE}/directory"
account_key_path = "{{dir}}/acme-account.pem"

[github]
crash_repo = ""
"""


def openssl(*args):
    subprocess.run(["openssl", *map(str, args)], check=True, capture_output=True)


class Backend:
    def __init__(self, relay_binary, work):
        self.relay_binary = relay_binary
        self.dir = Path(work)
        self.dir.mkdir(parents=True, exist_ok=True)
        self.processes = {}

    def start(self):
        self._make_certificates()
        (self.dir / "provider-blocklist.toml").touch()
        (self.dir / "relay.toml").write_text(RELAY_TOML.replace("{dir}", str(self.dir)))
        self._spawn("dns", sys.executable, HERE / "fake_dns.py", "127.0.0.1", "53")
        self._spawn("acme", sys.executable, HERE / "fake_acme.py", self.dir)
        self._wait_for_port(fake_acme.PORT)
        self._spawn("relay", self.relay_binary, self.dir / "relay.toml",
                    "--test-mode", ADMIN_PORT)
        self._wait_for_port(443)
        self._wait_for_port(ADMIN_PORT)

    def stop(self):
        for process in self.processes.values():
            process.terminate()

    def log(self, name):
        return (self.dir / f"{name}.log").read_text()

    def relay_stats(self):
        return self._admin("/test/stats")

    def crashes(self):
        """Every `POST /crash` so far, raw: {"total": n, "captured": [...]}."""
        return self._admin("/test/crashes")

    def wait_for_tunnel(self, subdomain, seconds):
        """Whether the phone's tunnel was up within `seconds`."""
        query = f"subdomain={subdomain}&timeout_ms={seconds * 1000}"
        return self._admin(f"/test/wait-session-registered?{query}", seconds + 10)["registered"]

    def _admin(self, path, timeout=10):
        with urllib.request.urlopen(f"http://127.0.0.1:{ADMIN_PORT}{path}", timeout=timeout) as r:
            return json.load(r)

    def upgrades(self):
        """How often a phone has opened a tunnel."""
        return self.log("relay").count("Device WebSocket upgrade accepted")

    def check_never_live(self):
        """Fails if the emulator looked up the live domain, or if the log proves nothing."""
        queries = [line.split()[1] for line in self.log("dns").splitlines()
                   if line.startswith("query ")]
        if RELAY_HOST not in queries:
            raise AssertionError(f"no lookup of {RELAY_HOST}: the emulator is not using our DNS")
        live = sorted({q for q in queries
                       if q == LIVE_DOMAIN or q.endswith("." + LIVE_DOMAIN)})
        if live:
            raise AssertionError(f"the emulator looked up live hosts: {live}")

    def _make_certificates(self):
        d = self.dir
        key = ["-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes"]
        openssl("req", "-x509", *key, "-keyout", d / "ca.key", "-out", d / "ca.pem",
                "-days", "30", "-subj", "/CN=Rouse emulator e2e throwaway CA",
                "-addext", "keyUsage=critical,keyCertSign,cRLSign")
        openssl("req", *key, "-keyout", d / "relay.key", "-out", d / "relay.csr",
                "-subj", f"/CN={RELAY_HOST}")
        (d / "relay.ext").write_text(
            f"subjectAltName=DNS:{RELAY_HOST}\nextendedKeyUsage=serverAuth\n")
        openssl("x509", "-req", "-in", d / "relay.csr", "-days", "30", "-CA", d / "ca.pem",
                "-CAkey", d / "ca.key", "-extfile", d / "relay.ext", "-out", d / "relay.pem")

    def _spawn(self, name, *command):
        # A minimal environment: nothing from the CI job reaches the relay.
        env = {"PATH": os.environ["PATH"], "RUST_LOG": "debug,hyper=info,h2=info",
               "NO_COLOR": "1", "E2E_FAKE_CF_TOKEN": "not-a-token", "PYTHONUNBUFFERED": "1"}
        with open(self.dir / f"{name}.log", "ab") as log:
            self.processes[name] = subprocess.Popen(
                list(map(str, command)), stdout=log, stderr=subprocess.STDOUT, env=env)

    def _wait_for_port(self, port):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            for name, process in self.processes.items():
                if process.poll() is not None:
                    raise RuntimeError(f"{name} exited: {self.log(name)[-3000:]}")
            try:
                socket.create_connection(("127.0.0.1", port), timeout=1).close()
                return
            except OSError:
                time.sleep(0.2)
        raise RuntimeError(f"nothing listens on port {port}")
