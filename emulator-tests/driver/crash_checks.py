"""What reaches the relay's /crash endpoint, and what must not (#1011).

The FOSS app reports crashes in two ways. ACRA sends uncaught Kotlin and Java
exceptions; this run never causes one, so that is NOT covered. Native crashes,
which ACRA cannot see, are sent on the next launch. They are what is checked
here: sent only after the user opted in, and each once.

The crash is a SIGSEGV sent from outside: Android handles it like any other
native crash, with a tombstone and a "native crash" exit record.
"""

import base64
import json
import re
import time

from device import APP

ACTIVITY = ".app.MainActivity"
# android.app.ApplicationExitInfo
CRASH, CRASH_NATIVE, ANR = 4, 5, 6
# How long a report that should not exist gets to show up. A wanted one took
# under two seconds while this was written; `crash-sent-once` prints how long.
SILENCE = 20
FIELDS = {"STACK_TRACE", "APP_VERSION_NAME", "APP_VERSION_CODE", "ANDROID_VERSION",
          "PHONE_MODEL", "BRAND", "PACKAGE_NAME"}
# What HTTP itself needs, plus the app's fixed, non-identifying User-Agent.
HEADERS = {"host", "user-agent", "content-type", "content-length", "connection",
           "accept-encoding"}
FRAME = re.compile(r"\tat (unknown|[\w.+|-]+(\+0x[0-9a-f]+|![^()]+\(\+0x[0-9a-f]+\)))")


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def app_deaths(device):
    """Crashes, native crashes and ANRs of the app, from Android's own records."""
    return {pid: reason for pid, reason in device.exits(APP).items()
            if reason in (CRASH, CRASH_NATIVE, ANR)}


class CrashChecks:
    def __init__(self, device, backend, note):
        self.device, self.backend, self.note = device, backend, note

    def launch(self):
        self.device.launch(APP, ACTIVITY)

    def restart(self):
        self.device.sh(f"am force-stop {APP}")
        self.launch()

    def _pid(self):
        pid = self.device.pid(APP)
        check(pid, "the app is not running")
        return pid

    def _wait_for_exit(self, pid, reason, timeout=60):
        deadline = time.monotonic() + timeout
        while self.device.exits(APP).get(int(pid)) != reason:
            check(time.monotonic() < deadline,
                  f"no exit record with reason {reason} for {pid}: {self.device.exits(APP)}")
            time.sleep(1)

    def crash(self):
        """Crashes the app and waits until Android has filed the crash completely.

        Returns the process id.
        """
        pid = self._pid()
        before = self._tombstones()
        self.device.sh(f"kill -SEGV {pid}")
        self._wait_for_exit(pid, CRASH_NATIVE)
        deadline = time.monotonic() + 30
        while self._tombstones() == before:
            check(time.monotonic() < deadline, "no tombstone was written")
            time.sleep(0.5)
        return int(pid)

    def _tombstones(self):
        return self.device.sh("ls -l /data/tombstones")

    def _expect_total(self, expected, why):
        time.sleep(SILENCE)
        total = self.backend.crashes()["total"]
        check(total == expected, f"{why}: {total} reports in all, expected {expected}")

    def _wait_for_total(self, expected, timeout):
        started = time.monotonic()
        while self.backend.crashes()["total"] < expected:
            if time.monotonic() - started > timeout:
                return None
            time.sleep(0.5)
        return time.monotonic() - started

    def before_opt_in(self):
        """A crash while opted out is not sent: not on relaunch, not after opting in."""
        self.restart()
        time.sleep(5)
        pid = self.crash()
        # The check behind `app-never-crashed` must notice this one.
        deaths = app_deaths(self.device)
        check(deaths.get(pid) == CRASH_NATIVE, f"native crash of {pid}, recorded as {deaths}")
        self.note(f"deaths of the app after a native crash: {deaths}")
        self.launch()
        self._expect_total(0, "relaunch after a crash while opted out")
        self.device.tap("Settings")
        self.device.scroll_to("Send crash reports")
        self.device.screenshot("crash-reports-off")
        self.device.tap("Send crash reports")
        self.device.wait_for(r"On\. Sent automatically.*", timeout=15)
        self.device.screenshot("crash-reports-on")
        self._expect_total(0, "right after opting in")
        self.restart()
        self._expect_total(0, "relaunch after opting in")

    def once_per_crash(self):
        """One crash, one report with exactly the expected content; never again."""
        self.crash()
        self.launch()
        took = self._wait_for_total(1, timeout=60)
        check(took is not None, "the crash was never reported")
        self.note(f"the report arrived {took:.1f} s after the relaunch")
        self._expect_total(1, "after the first relaunch")
        self._check_content(self.backend.crashes()["captured"][0])
        self.restart()
        self._expect_total(1, "after the second relaunch")

    def _check_content(self, report):
        body = base64.b64decode(report["body_base64"]).decode()
        self.note(f"report: {body}")
        self.note(f"headers: {report['headers']}")
        fields = json.loads(body)
        check(set(fields) == FIELDS, f"fields {sorted(fields)}, expected {sorted(FIELDS)}")
        package = self.device.sh(f"dumpsys package {APP}")

        def prop(name):
            return self.device.sh(f"getprop {name}").strip()

        expected = {
            "APP_VERSION_NAME": re.search(r"versionName=(\S+)", package).group(1),
            "APP_VERSION_CODE": int(re.search(r"versionCode=(\d+)", package).group(1)),
            "ANDROID_VERSION": prop("ro.build.version.release"),
            "PHONE_MODEL": prop("ro.product.model"),
            "BRAND": prop("ro.product.brand"),
            "PACKAGE_NAME": APP,
        }
        trace = fields.pop("STACK_TRACE").split("\n")
        check(fields == expected, f"got {fields}, expected {expected}")
        check(trace[0] == "native.SIGSEGV", f"trace starts with {trace[0]!r}")
        check(len(trace) > 1, "the trace has no frames")
        odd = [line for line in trace[1:] if not FRAME.fullmatch(line)]
        check(not odd, f"trace lines that are not plain frames: {odd}")
        headers = dict(report["headers"])
        check(set(headers) <= HEADERS, f"unexpected headers: {set(headers) - HEADERS}")
        check(headers["user-agent"] == "RouseContext", f"User-Agent {headers['user-agent']}")

    def anr_is_not_sent(self):
        """Freezes are recorded by Android but not reported."""
        total = self.backend.crashes()["total"]
        self.restart()
        time.sleep(5)
        pid = self._pid()
        # A stopped process cannot answer the tap, which is what an ANR is.
        self.device.sh(f"kill -STOP {pid}")
        self.device.sh("input tap 540 1200")
        time.sleep(15)
        if dialog := self.device.find("Close app"):
            self.device.tap_node(dialog)
        self._wait_for_exit(pid, ANR, timeout=90)
        self.launch()
        self._expect_total(total, "relaunch after an ANR")

    def quick_relaunch(self):
        """Relaunched the moment the process is gone, is the crash still reported?

        Android files the crash while the app is already starting again.
        """
        total = self.backend.crashes()["total"]
        self.restart()
        time.sleep(5)
        pid = self._pid()
        self.device.sh(f"kill -SEGV {pid}; while kill -0 {pid} 2>/dev/null; do :; done; "
                       f"am start -n {APP}/{ACTIVITY}")
        took = self._wait_for_total(total + 1, timeout=SILENCE)
        timeline = self.device.adb(
            "logcat", "-d", "-v", "time", "-s", "tombstoned:I", "ExitInfoReporter:I",
            "ActivityManager:I")
        lines = [line for line in timeline.splitlines()
                 if re.search(rf"tombstone|ExitInfoReporter|{APP}[/ :]", line)][-15:]
        self.note("quick relaunch: " + (
            "not reported on that launch" if took is None else f"reported after {took:.1f} s"))
        self.note("quick relaunch timeline:\n" + "\n".join(lines))
        self.note(f"exit record: reason {self.device.exits(APP).get(int(pid))}")
        if took is None:
            self.restart()
            took = self._wait_for_total(total + 1, timeout=SILENCE)
            self.note("the launch after that " + (
                "did not report it either" if took is None else "reported it"))
        check(took is not None, "a crash followed by a quick relaunch is never reported")
        self._expect_total(total + 1, "after the quick relaunch")
