"""adb and on-screen UI access to the emulator."""

import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

APP = "com.rousecontext"

# Android 14+ reads trusted CAs from the Conscrypt APEX, which cannot be
# written. Cover it with a copy that has our CA too, in init's mount namespace
# and in every zygote's, so apps started later see it.
TRUST_CA = r"""
set -e
APEX=/apex/com.android.conscrypt/cacerts
COPY=/data/local/tmp/cacerts
rm -rf $COPY && mkdir -p $COPY
cp $APEX/* $COPY/
mount -t tmpfs tmpfs /system/etc/security/cacerts
cp $COPY/* /data/local/tmp/$CA /system/etc/security/cacerts/
chown root:root /system/etc/security/cacerts/*
chmod 644 /system/etc/security/cacerts/*
chcon u:object_r:system_security_cacerts_file:s0 /system/etc/security/cacerts/* ||
  chcon u:object_r:system_file:s0 /system/etc/security/cacerts/*
for pid in 1 $(pidof zygote64 zygote); do
  nsenter --mount=/proc/$pid/ns/mnt -- /bin/mount --bind /system/etc/security/cacerts $APEX
done
nsenter --mount=/proc/1/ns/mnt -- ls $APEX | grep -q $CA
"""


class Node:
    def __init__(self, element):
        self.text = element.get("text", "")
        self.desc = element.get("content-desc", "")
        self.package = element.get("package", "")
        self.checked = element.get("checked") == "true"
        self.enabled = element.get("enabled") == "true"
        self.bounds = tuple(map(int, re.findall(r"-?\d+", element.get("bounds", "[0,0][0,0]"))))

    @property
    def center(self):
        left, top, right, bottom = self.bounds
        return (left + right) // 2, (top + bottom) // 2

    def matches(self, pattern):
        return any(re.fullmatch(pattern, value) for value in (self.text, self.desc) if value)


class Device:
    def __init__(self, artifacts):
        self.artifacts = Path(artifacts)
        self.artifacts.mkdir(parents=True, exist_ok=True)
        self.shots = 0

    def adb(self, *args, check=True, timeout=120, text=True):
        result = subprocess.run(["adb", *map(str, args)], capture_output=True, timeout=timeout)
        if check and result.returncode:
            raise RuntimeError(f"adb {args}: {result.stdout!r} {result.stderr!r}")
        return result.stdout.decode(errors="replace") if text else result.stdout

    def sh(self, command, **kwargs):
        return self.adb("shell", command, **kwargs)

    def prepare(self, ca_pem):
        """Root, our CA in the system store, no animations, network taken as validated."""
        # Not checked: init restarts adbd to do this, which can cut off adb's
        # own reply ("closed") although the request worked. What counts is
        # the shell we get.
        reply = subprocess.run(["adb", "root"], capture_output=True, text=True, timeout=120)
        print(f"adb root: {(reply.stdout + reply.stderr).strip()}", flush=True)
        deadline = time.monotonic() + 30
        while self.sh("id -u", check=False).strip() != "0":
            if time.monotonic() > deadline:
                raise AssertionError("adb root gave no root shell")
            time.sleep(0.5)
        print("the adb shell is root", flush=True)
        name = subprocess.run(
            ["openssl", "x509", "-subject_hash_old", "-noout", "-in", ca_pem],
            check=True, capture_output=True, text=True).stdout.strip() + ".0"
        self.adb("push", ca_pem, f"/data/local/tmp/{name}")
        self.sh(f"CA={name}\n{TRUST_CA}")
        for scale in ("window_animation_scale", "transition_animation_scale",
                      "animator_duration_scale"):
            self.sh(f"settings put global {scale} 0")
        # Our DNS answers nothing but the test domain, so Android's own
        # internet check would mark the network as offline.
        self.sh("settings put global captive_portal_mode 0")
        self.sh("settings put global private_dns_mode off")
        self.sh("svc power stayon true; input keyevent 82")
        self.sh("cmd connectivity airplane-mode enable; sleep 2; "
                "cmd connectivity airplane-mode disable")
        # A slow launcher must not cover the screen with its "isn't
        # responding" box. Our app's crashes and ANRs still reach logcat.
        self.sh("settings put global hide_error_dialogs 1")
        self.wait_until_settled()

    def wait_until_settled(self, quiet=25, timeout=240):
        """After boot, package updates still kill running apps, even one on screen.

        Waits until the system has stopped doing that for `quiet` seconds.
        """
        self.sh("am wait-for-broadcast-idle", timeout=timeout, check=False)
        deadline = time.monotonic() + timeout
        seen, since = -1, time.monotonic()
        while time.monotonic() - since < quiet:
            kills = len(re.findall(r"ActivityManager: Killing .*: change ",
                                   self.adb("logcat", "-d", "-s", "ActivityManager:I")))
            if kills != seen:
                seen, since = kills, time.monotonic()
            if time.monotonic() > deadline:
                raise AssertionError("the emulator never settled after boot")
            time.sleep(2)

    def dump(self):
        """The current screen as XML text, or None while it will not hold still."""
        out = self.sh("rm -f /data/local/tmp/ui.xml; "
                      "uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; "
                      "cat /data/local/tmp/ui.xml", check=False)
        return out if out.startswith("<?xml") else None

    def nodes(self):
        xml = self.dump()
        return [Node(e) for e in ET.fromstring(xml).iter("node")] if xml else []

    def find(self, pattern):
        return next((n for n in self.nodes() if n.matches(pattern)), None)

    def wait_for(self, pattern, timeout=60):
        """The first node whose text or description fully matches the regex."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            node = self.find(pattern)
            if node:
                return node
            time.sleep(0.5)
        seen = [n.text or n.desc for n in self.nodes() if n.text or n.desc]
        raise AssertionError(f"/{pattern}/ not on screen after {timeout}s; on screen: {seen}")

    def tap_node(self, node):
        x, y = node.center
        self.sh(f"input tap {x} {y}")

    def tap(self, pattern, timeout=60):
        node = self.wait_for(pattern, timeout)
        self.tap_node(node)
        return node

    def scroll_to(self, pattern, swipes=12):
        """Scrolls down, as a finger would, until the node is well on screen.

        A row whose top edge only just shows counts as not there yet, unless
        the page is at its end.
        """
        node = self.find(pattern)
        for _ in range(swipes):
            if node and node.center[1] < 1600:
                return node
            before = node
            self.sh("input swipe 540 1600 540 900 500")
            time.sleep(0.5)
            node = self.find(pattern)
            if before and node and node.bounds == before.bounds:
                return node
        raise AssertionError(f"scrolling did not bring /{pattern}/ on screen")

    def launch(self, package, activity):
        self.sh(f"am start -W -n {package}/{activity}")

    def pid(self, package):
        """Of the package's main process, or None."""
        return self.sh(f"pidof {package}", check=False).strip() or None

    def exits(self, package):
        """What Android recorded about past processes: {pid: reason number}."""
        text = self.sh(f"dumpsys activity exit-info {package}")
        return {int(pid): int(reason) for pid, process, reason in re.findall(
            r"pid=(\d+) .*?process=(\S+) reason=(\d+)", text, re.DOTALL)
            if process.split(":")[0] == package}

    def screenshot(self, name):
        self.shots += 1
        path = self.artifacts / f"{self.shots:02d}-{name}.png"
        path.write_bytes(self.adb("exec-out", "screencap", "-p", text=False, check=False))

    def capture_failure(self, name):
        self.screenshot(f"FAILED-{name}")
        (self.artifacts / f"FAILED-{name}-ui.xml").write_text(self.dump() or "no dump")

    def helper(self, app, op, timeout=30, **extras):
        """Runs one operation in a helper app and returns what it answered."""
        request = f"{op}-{time.monotonic_ns()}"
        args = "".join(f" --es {k} '{v}'" for k, v in extras.items())
        self.sh(f"am start -n {app}/com.rousecontext.e2e.WriterActivity"
                f" --es id {request} --es op {op}{args}")
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            log = self.adb("logcat", "-d", "-s", "E2EHelper:*")
            match = re.search(rf"{request} (ok|error) (.*)", log)
            if match:
                if match.group(1) == "error":
                    raise AssertionError(f"{app} {op}: {match.group(2)}")
                return match.group(2).strip()
            time.sleep(0.5)
        raise AssertionError(f"{app} {op}: no answer after {timeout}s")
