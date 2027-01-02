"""Feasibility experiments for #1012: (a) sign-up, (b) Health Connect.

Each one runs to its own verdict, so a failure in one still answers the other.
"""

import argparse
import datetime
import json
import re
import socket
import ssl
import sys
import time
import traceback

from backend import Backend
from device import APP, Device
from hosts import DOMAIN

DISTRIBUTOR = "com.rousecontext.e2e.distributor"
WRITERS = ("com.rousecontext.e2e.writera", "com.rousecontext.e2e.writerb")


def note(message):
    print(f"[probe] {message}", flush=True)


def onboard(device, backend, apks):
    device.adb("install", apks["distributor"])
    device.adb("install", apks["app"])
    device.sh(f"am start -W -n {DISTRIBUTOR}/com.rousecontext.e2e.DistributorActivity")
    device.sh(f"am start -W -n {APP}/.app.MainActivity")
    device.screenshot("welcome")
    device.tap("Get Started")
    device.wait_for("Background delivery")
    device.screenshot("delivery-picker")
    device.tap("E2E push stub")
    device.wait_for("Notification Preferences")
    device.screenshot("notification-preferences")
    device.tap("Continue")
    device.tap("Allow", timeout=20)
    device.wait_for("Send crash reports\\?", timeout=90)
    device.screenshot("crash-report-consent")
    device.tap("Not now")
    device.wait_for("Add Integration|Add your first.*", timeout=30)
    device.screenshot("home")
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline and "issued" not in backend.log("acme"):
        time.sleep(1)
    time.sleep(3)
    note(f"relay stats: {json.dumps(backend.relay_stats())}")
    note(f"acme: {backend.log('acme').strip()}")
    note("app files: " + device.sh(f"ls -l /data/data/{APP}/files", check=False))
    if "issued" not in backend.log("acme"):
        raise AssertionError("no certificate was issued")
    device.screenshot("home-after-cert")


def visible(device):
    return [n.text or n.desc for n in device.nodes() if n.text or n.desc]


def tunnel(device, backend):
    """Past the sign-up: does the whole path to the phone work at all?"""
    note(f"home shows {visible(device)}")
    device.tap("Add Integration|Add your first.*")
    time.sleep(3)
    device.screenshot("add-integration")
    note(f"add integration shows {visible(device)}")
    device.tap("Health Connect|Health.*")
    time.sleep(3)
    device.screenshot("health-setup")
    note(f"health setup shows {visible(device)}")
    device.tap("Grant All Health Access")
    time.sleep(8)
    device.screenshot("health-permissions")
    note(f"permission screen shows {visible(device)}")
    grant_all(device)
    device.screenshot("health-granted")
    note(f"after grant shows {visible(device)}")
    device.tap("Continue")
    url = device.wait_for(rf"https://.*\.{re.escape(DOMAIN)}/mcp", timeout=90).text
    device.screenshot("integration-ready")
    host = url.removeprefix("https://").removesuffix("/mcp")
    push = """am broadcast -n %s/com.rousecontext.e2e.DistributorReceiver \
        -a com.rousecontext.e2e.PUSH --es message '{"type":"wake"}'""" % DISTRIBUTOR
    note(device.sh(push))
    context = ssl.create_default_context(cafile=str(backend.dir / "ca.pem"))
    deadline = time.monotonic() + 60
    while True:
        try:
            with socket.create_connection(("127.0.0.1", 443), timeout=20) as raw, \
                    context.wrap_socket(raw, server_hostname=host) as tls:
                path = "/.well-known/oauth-authorization-server"
                tls.sendall(f"GET {path} HTTP/1.1\r\nHost: {host}\r\n"
                            "Connection: close\r\n\r\n".encode())
                reply = b"".join(iter(lambda: tls.recv(4096), b""))
                note(f"through the tunnel ({tls.version()}): {reply[:600]!r}")
                break
        except OSError as error:
            note(f"tunnel not up yet: {error!r}")
            if time.monotonic() > deadline:
                raise
            time.sleep(3)


def grant_all(device):
    """Health Connect's own permission screen, after its one-time introduction."""
    if device.wait_for("Get started|Allow all", timeout=90).text == "Get started":
        device.tap("Get started")
    device.tap("Allow all")
    time.sleep(1)
    device.tap("Allow")
    time.sleep(3)


def health(device, apks):
    for prop in ("ro.build.version.release", "ro.build.version.sdk", "ro.build.fingerprint"):
        note(f"{prop}={device.sh(f'getprop {prop}').strip()}")
    note("packages: " + device.sh("pm list packages | grep -iE 'health' ; "
                                  "ls /apex | grep -i health", check=False).replace("\n", " "))
    device.adb("install", apks["writera"])
    device.adb("install", apks["writerb"])
    for writer in WRITERS:
        device.sh(f"am start -W -n {writer}/com.rousecontext.e2e.WriterActivity"
                  " --es id p --es op permissions")
        time.sleep(8)
        name = writer.rsplit(".", 1)[1]
        device.screenshot(f"{name}-permissions")
        note(f"{name} permission screen shows {visible(device)}")
        grant_all(device)
        note(f"{name}: granted {device.helper(writer, 'granted')} of 4")
    yesterday = datetime.datetime.now(datetime.UTC).replace(
        hour=10, minute=0, second=0, microsecond=0) - datetime.timedelta(days=1)
    ten = int(yesterday.timestamp())
    half = 1800
    # A 10:00-11:00 1000, B 10:30-11:30 800: raw sum 1800; one source for the
    # shared half hour gives 1400 (A first) or 1300 (B first).
    device.helper(WRITERS[0], "steps", start=ten, end=ten + 2 * half, count=1000)
    device.helper(WRITERS[1], "steps", start=ten + half, end=ten + 3 * half, count=800)
    for writer in WRITERS:
        total = device.helper(writer, "aggregate-steps", start=ten, end=ten + 4 * half)
        note(f"Health Connect's own step total, asked by {writer}: {total} (raw sum 1800)")
    # 1 awake, 4 light, 5 deep: 8 h in bed, 1 h awake.
    night = ten - 10 * 3600
    stages = ",".join(f"{t}:{night + s * 3600}:{night + e * 3600}"
                      for t, s, e in ((4, 0, 3), (1, 3, 4), (5, 4, 8)))
    device.helper(WRITERS[0], "sleep", start=night, end=night + 8 * 3600, stages=stages)
    total = device.helper(WRITERS[0], "aggregate-sleep", start=night, end=night + 8 * 3600)
    note(f"Health Connect's own sleep total: {total} ms (8 h session, 1 h awake)")


def main():
    parser = argparse.ArgumentParser()
    for name in ("relay", "app", "writera", "writerb", "distributor", "out"):
        parser.add_argument(f"--{name}", required=True)
    args = parser.parse_args()
    apks = vars(args)
    device = Device(args.out)
    backend = Backend(args.relay, f"{args.out}/backend")
    backend.start()
    verdicts = {}
    device.prepare(backend.dir / "ca.pem")

    def experiment(name, action):
        try:
            action()
            verdicts[name] = "WORKS"
        except Exception as error:  # noqa: BLE001 - every experiment must report
            traceback.print_exc()
            device.capture_failure(name)
            verdicts[name] = f"FAILED: {error}"

    experiment("health-connect-writers", lambda: health(device, apks))
    experiment("sign-up", lambda: onboard(device, backend, apks))
    experiment("tunnel", lambda: tunnel(device, backend))
    experiment("never-live", backend.check_never_live)
    (device.artifacts / "logcat.txt").write_text(device.adb("logcat", "-d"))
    backend.stop()
    for name, verdict in verdicts.items():
        note(f"{name}: {verdict}")
    sys.exit(any(v != "WORKS" for v in verdicts.values()))


if __name__ == "__main__":
    main()
