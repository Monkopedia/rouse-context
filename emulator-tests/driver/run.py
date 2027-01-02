"""The emulator end-to-end run (#1012). See docs/agent-quickstart.md."""

import argparse
import datetime
import http.client
import os
import re
import sys
import time
import traceback

from backend import Backend
from crash_checks import CrashChecks, app_deaths
from device import APP, Device
from hosts import DOMAIN
from mcp_client import McpClient
from push_server import PushServer

DISTRIBUTOR = "com.rousecontext.e2e.distributor"
WRITER_A = "com.rousecontext.e2e.writera"
WRITER_B = "com.rousecontext.e2e.writerb"

HOUR = 3600
# Yesterday, UTC (the emulator's zone too), so it is over whenever this runs.
TODAY = datetime.datetime.now(datetime.UTC).replace(hour=0, minute=0, second=0, microsecond=0)
YESTERDAY = TODAY - datetime.timedelta(days=1)
MIDNIGHT = int(YESTERDAY.timestamp())

# Two apps counted the same walk. Each spreads its steps evenly:
#   writer A  10:00-11:00  1000 steps
#   writer B  10:30-11:30   800 steps
# 10:30-11:00 is in both, and counts once, from the app that Health Connect
# ranks first: A, whose access was granted first. So all of A (1000) plus B's
# second half (800 / 2 = 400). Adding the records up would give 1800.
TEN = MIDNIGHT + 10 * HOUR
STEPS_A, STEPS_B = 1000, 800
EXPECTED_STEPS = 1400

# In bed 00:00-08:00: light 3 h, awake 1 h, deep 4 h. Asleep 3 + 4 = 7 h.
AWAKE, LIGHT, DEEP = 1, 4, 5  # SleepSessionRecord.StageType
SLEEP_STAGES = ((LIGHT, 0, 3), (AWAKE, 3, 4), (DEEP, 4, 8))
EXPECTED_SLEEP_HOURS = 7


def note(message):
    print(f"[e2e] {message}", flush=True)


def check_equal(actual, expected, what):
    if actual != expected:
        raise AssertionError(f"{what}: got {actual!r}, expected {expected!r}")
    note(f"{what}: {actual!r}, as expected")


class Run:
    def __init__(self, args):
        self.apks = vars(args)
        self.device = Device(args.out)
        self.backend = Backend(args.relay, f"{args.out}/backend")
        self.crashes = CrashChecks(self.device, self.backend, note)
        self.push_server = PushServer(self.deliver_wake)
        self.url = self.client = None
        self.results = {}

    # ---- steps ----

    def write_health_data(self):
        device = self.device
        for app, name in ((WRITER_A, "writera"), (WRITER_B, "writerb")):
            device.adb("install", self.apks[name])
            device.sh(f"am start -W -n {app}/com.rousecontext.e2e.WriterActivity"
                      " --es id p --es op permissions")
            self.grant_health_access(name)
            time.sleep(2)
            check_equal(device.helper(app, "granted"), "4", f"{name}'s granted permissions")
        half = HOUR // 2
        device.helper(WRITER_A, "steps", start=TEN, end=TEN + 2 * half, count=STEPS_A)
        device.helper(WRITER_B, "steps", start=TEN + half, end=TEN + 3 * half, count=STEPS_B)
        device.helper(
            WRITER_A, "sleep", start=MIDNIGHT, end=MIDNIGHT + 8 * HOUR,
            stages=",".join(f"{stage}:{MIDNIGHT + start * HOUR}:{MIDNIGHT + end * HOUR}"
                            for stage, start, end in SLEEP_STAGES))
        day = {"start": MIDNIGHT, "end": MIDNIGHT + 24 * HOUR}
        check_equal(int(device.helper(WRITER_A, "aggregate-steps", **day)),
                    EXPECTED_STEPS, "Health Connect's own step total")
        check_equal(int(device.helper(WRITER_A, "aggregate-sleep", **day)),
                    EXPECTED_SLEEP_HOURS * HOUR * 1000, "Health Connect's own sleep total (ms)")

    def grant_health_access(self, name):
        """Health Connect's permission screen, after its one-time introduction."""
        if self.device.wait_for("Get started|Allow all", timeout=90).text == "Get started":
            self.device.tap("Get started")
        self.device.tap("Allow all")
        time.sleep(1)
        self.device.screenshot(f"{name}-health-access")
        self.device.tap("Allow")

    def sign_up(self):
        device = self.device
        device.adb("install", self.apks["distributor"])
        device.adb("install", self.apks["app"])
        # Android delivers broadcasts only to apps that were opened once.
        device.launch(DISTRIBUTOR, "com.rousecontext.e2e.DistributorActivity")
        device.launch(APP, ".app.MainActivity")
        device.wait_for("Get Started")
        device.screenshot("welcome")
        device.tap("Get Started")
        device.wait_for("Background delivery")
        device.screenshot("delivery-picker")
        device.tap("E2E push stub")
        device.wait_for("Notification Preferences")
        device.screenshot("notification-preferences")
        device.tap("Continue")
        device.tap("Allow", timeout=20)
        device.wait_for(r"Send crash reports\?", timeout=90)
        device.screenshot("crash-report-consent")
        device.tap("Not now")
        device.wait_for("Add your first", timeout=30)
        device.screenshot("home")
        deadline = time.monotonic() + 60
        while "issued" not in self.backend.log("acme"):
            if time.monotonic() > deadline:
                raise AssertionError("no certificate was issued")
            time.sleep(1)
        stats = self.backend.relay_stats()
        check_equal((stats["register_calls"], stats["register_certs_calls"]), (1, 1),
                    "registrations and certificate requests")

    def allow_background(self):
        """What Home asks for: without it Android blocks waking the FOSS app."""
        device = self.device
        device.tap("Fix this")
        device.wait_for("Allow")
        device.screenshot("battery-dialog")
        device.tap("Allow")
        device.wait_for("Add your first")
        exempt = device.sh("dumpsys deviceidle whitelist")
        check_equal(f",{APP}," in exempt, True, "exempt from battery optimization")
        check_equal(device.find("Battery optimization is on"), None, "the battery banner")

    def add_health(self):
        device = self.device
        device.tap("Add your first")
        device.tap("Health Connect")
        device.wait_for("Health Connect Setup")
        device.screenshot("health-setup")
        device.scroll_to("Grant All Health Access")
        device.screenshot("health-setup-end")
        device.tap("Grant All Health Access")
        self.grant_health_access("app")
        device.scroll_to("Continue")
        device.tap("Continue")
        self.url = device.wait_for(rf"https://.*\.{re.escape(DOMAIN)}/mcp", timeout=90).text

    def copy_url(self):
        device = self.device
        device.tap("Copy URL")
        time.sleep(1)
        device.screenshot("url-copied")
        # Another app reads it, as pasting it elsewhere would.
        pasted = device.helper(WRITER_A, "clipboard")
        device.sh("input keyevent BACK")
        device.wait_for("Copy URL")
        check_equal(pasted, self.url, "the clipboard")

    def deliver_wake(self):
        """The distributor app's part of a push, run when the relay tries to send one."""
        self.device.sh(
            f"am broadcast -n {DISTRIBUTOR}/com.rousecontext.e2e.DistributorReceiver"
            " -a com.rousecontext.e2e.PUSH --es message '{\"type\":\"wake\"}'")

    def has_tunnel(self):
        return self.backend.wait_for_tunnel(self.client.host.split(".")[1], 0)

    def through_wake(self, call):
        """Runs a client call that can only succeed by waking the phone."""
        check_equal(self.has_tunnel(), False, "a tunnel before the call")
        pushes, upgrades = self.push_server.attempts, self.backend.upgrades()
        try:
            call()
        except (OSError, http.client.HTTPException) as error:
            # Expected, see push_server.py: the relay thinks its push failed.
            note(f"the relay hung up after trying to push: {error!r}")
        else:
            raise AssertionError("the call was answered without waking the phone")
        check_equal(self.push_server.attempts - pushes, 1, "pushes the call caused")
        # The relay holds this one until the phone is there.
        result = call()
        check_equal(self.push_server.attempts - pushes, 1, "pushes after the second try")
        check_equal(self.backend.upgrades() - upgrades, 1, "tunnels the phone opened")
        return result

    def authorize_client(self):
        device = self.device
        self.client = McpClient(self.url, self.backend.dir / "ca.pem")
        self.through_wake(self.client.discover)
        check_equal(self.client.rpc("tools/list")[0], 401, "status without a token")
        code = self.client.begin_authorization("Emulator E2E")
        device.wait_for(re.escape(code), timeout=30)
        device.screenshot("approve-client")
        check_equal("code" in self.client.authorization_status(), False,
                    "a code before the approval")
        device.scroll_to("Approve")
        device.tap("Approve")
        self.client.finish_authorization()
        device.wait_for("Authorized Clients")

    def wake_from_background(self):
        """The normal case: the app is off screen and has closed its tunnel."""
        self.device.sh("input keyevent HOME")
        pid = self.device.pid(APP)
        started = time.monotonic()
        # The app hangs up by itself 30 s after the last useful request.
        while self.has_tunnel():
            if time.monotonic() - started > 180:
                raise AssertionError("the app never closed its idle tunnel")
            time.sleep(2)
        note(f"the tunnel closed by itself {time.monotonic() - started:.0f} s after HOME")
        check_equal(self.device.pid(APP), pid, "the app's process")
        note(f"server: {self.through_wake(self.client.initialize)['serverInfo']}")
        self.check_off_screen()

    def check_off_screen(self):
        resumed = self.device.sh("dumpsys activity activities | grep -i ResumedActivity")
        check_equal(f"{APP}/" in resumed, False, "the app on screen")

    def call_health_tools(self):
        # Still in the session that woke the phone.
        _, listed = self.client.rpc("tools/list")
        note(f"tools: {sorted(tool['name'] for tool in listed['tools'])}")
        summary = self.client.tool("get_health_summary", period="week")
        note(f"summary: {summary}")
        check_equal(summary["steps_total"], EXPECTED_STEPS, "steps_total")
        check_equal(summary["sleep_hours"], float(EXPECTED_SLEEP_HOURS), "sleep_hours")
        daily = self.client.tool(
            "query_health_data", record_type="Steps",
            since=YESTERDAY.date().isoformat(), until=TODAY.date().isoformat())
        note(f"daily steps: {daily}")
        self.check_off_screen()
        check_equal([day["count"] for day in daily["records"]], [EXPECTED_STEPS],
                    "the daily step totals")
        # Health Connect again, now over the days the summary covers.
        week = {"start": MIDNIGHT - 6 * 24 * HOUR, "end": int(time.time())}
        check_equal(int(self.device.helper(WRITER_A, "aggregate-steps", **week)),
                    summary["steps_total"], "Health Connect's step total for the week")

    def app_never_crashed(self):
        """Until here nothing crashed it on purpose."""
        check_equal(app_deaths(self.device), {}, "crashes and ANRs of the app, {pid: reason}")

    # ---- running them ----

    def step(self, name, action, needs=()):
        missing = [need for need in needs if self.results.get(need) != "passed"]
        if missing:
            self.results[name] = f"skipped: needs {', '.join(missing)}"
            return
        note(f"---- {name}")
        try:
            action()
            self.results[name] = "passed"
            self.device.screenshot(f"passed-{name}")
        except Exception as error:  # noqa: BLE001 - later steps and the report still run
            traceback.print_exc()
            self.results[name] = f"FAILED: {error}"
            self.device.capture_failure(name)
        note(f"{name}: {self.results[name]}")

    def run(self):
        self.backend.start()
        self.push_server.start()
        self.device.prepare(self.backend.dir / "ca.pem")
        crashes = self.crashes
        self.step("write-health-data", self.write_health_data)
        self.step("sign-up", self.sign_up)
        self.step("allow-background", self.allow_background, ["sign-up"])
        self.step("add-health", self.add_health, ["write-health-data", "sign-up"])
        self.step("copy-url", self.copy_url, ["add-health"])
        self.step("authorize-client", self.authorize_client, ["add-health"])
        self.step("wake-from-background", self.wake_from_background,
                  ["authorize-client", "allow-background"])
        self.step("health-tools", self.call_health_tools, ["wake-from-background"])
        self.step("app-never-crashed", self.app_never_crashed)
        self.step("crash-before-opt-in", crashes.before_opt_in, ["sign-up"])
        self.step("crash-sent-once", crashes.once_per_crash, ["crash-before-opt-in"])
        self.step("anr-not-sent", crashes.anr_is_not_sent, ["crash-before-opt-in"])
        self.step("crash-quick-relaunch", crashes.quick_relaunch, ["crash-before-opt-in"])
        self.step("live-relay-untouched", self.backend.check_never_live)
        (self.device.artifacts / "logcat.txt").write_text(self.device.adb("logcat", "-d"))
        self.backend.stop()
        return self.report()

    def report(self):
        rows = [f"| {name} | {result.replace('|', '/')} |" for name, result in
                self.results.items()]
        table = "\n".join(["| Step | Result |", "| --- | --- |", *rows])
        note("results\n" + table)
        if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
            with open(summary, "a") as file:
                file.write(f"## Emulator end-to-end run\n\n{table}\n")
        return all(result == "passed" for result in self.results.values())


def main():
    parser = argparse.ArgumentParser()
    for name in ("relay", "app", "writera", "writerb", "distributor", "out"):
        parser.add_argument(f"--{name}", required=True)
    sys.exit(0 if Run(parser.parse_args()).run() else 1)


if __name__ == "__main__":
    main()
