"""Run the opt-in UI test on an unpaired, disposable SpeedCheck AVD only."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time

PACKAGE = "io.github.yamichi77.musedroid"
ACCESS = PACKAGE + "/.ScreenAccess"
KEY = "enabled_accessibility_services"
sdk = Path(os.getenv("ANDROID_HOME", Path(os.getenv("LOCALAPPDATA", ".")) / "Android/Sdk"))
adb = [shutil.which("adb") or str(sdk / "platform-tools/adb.exe"), "-s", "emulator-5580"]


def run(*args):
    return subprocess.check_output(adb + list(args), timeout=10, encoding="utf-8").strip()


def check_target():
    if run("emu", "avd", "name").splitlines()[0] != "SpeedCheck":
        raise RuntimeError("Use the disposable SpeedCheck emulator on port 5580 only.")


def access():
    return run("shell", "settings", "get", "secure", KEY)


def app_pid():
    probe = subprocess.run(adb + ["shell", "pidof", PACKAGE], timeout=3,
                           capture_output=True, encoding="utf-8")
    if probe.returncode == 1 and not probe.stdout.strip() and not probe.stderr.strip():
        return None
    probe.check_returncode()
    pid = probe.stdout.strip()
    if not pid.isdecimal():
        raise RuntimeError("Expected one test app process on the disposable AVD.")
    return pid


def set_access(value):
    check_target()
    if access() not in ("null", "", ACCESS):
        raise RuntimeError("Unexpected accessibility service. Leaving settings untouched.")
    if value == "null":
        run("shell", "settings", "delete", "secure", KEY)
    else:
        run("shell", "settings", "put", "secure", KEY, value or "''")


def measure(mode, loops, effects=True):
    check_target()
    state = run("shell", "dumpsys", "package", PACKAGE)
    version = {"base": "0.4.0", "previous": "0.5.0"}.get(mode, "1.0.0")
    if f"versionName={version}" not in state or "DEBUGGABLE" not in state:
        raise RuntimeError(f"Install the {version} debug APK before this test.")
    # On Android 10 test is a shell built-in, with no executable for run-as.
    run("shell", f"run-as {PACKAGE} /system/bin/sh -c "
        "'test ! -e files/musegadget/pairing.json && test ! -e files/musegadget/sdk_token'")
    if "GadgetService" in run("shell", "dumpsys", "activity", "services", PACKAGE):
        raise RuntimeError("Stop the gadget before running the test.")
    previous = access()
    if previous not in ("null", "", ACCESS):
        raise RuntimeError("Use a clean test AVD without other accessibility services.")
    try:
        # Instrumentation restarts the app, so reconnect accessibility after it starts.
        set_access("null")
        previous_pid = app_pid()
        with subprocess.Popen(adb + ["shell", "am", "instrument", "-w", "-e", "class",
                              PACKAGE + ".SpeedTest", "-e", "speed", mode, "-e", "loops", str(loops),
                              "-e", "detachAccess", "true",
                              "-e", "effects", "on" if effects else "off",
                              PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"],
                              stdout=subprocess.PIPE, encoding="utf-8") as proc:
            try:
                # Dumping services can block longer than the test's entire setup window.
                # Only the new app process can retain the accessibility connection.
                until = time.monotonic() + 20
                while proc.poll() is None and time.monotonic() < until:
                    try:
                        pid = app_pid()
                    except subprocess.TimeoutExpired:
                        continue
                    if pid and pid != previous_pid:
                        set_access(ACCESS)
                        break
                    time.sleep(.15)
                out, _ = proc.communicate(timeout=120)
            except BaseException:
                proc.kill()
                raise
        if proc.returncode or "OK (1 test)" not in out or "speed_result=" not in out:
            raise RuntimeError(out)
        return json.loads(re.search(r"speed_result=(.+)", out)[1])
    finally:
        set_access(previous)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("checks", "fast", "base", "batch_checks", "batch", "previous", "effects"))
    parser.add_argument("--no-effects", action="store_true", help="Measure without visual feedback")
    parser.add_argument("--loops", type=int, default=12)
    args = parser.parse_args()
    if not 1 <= args.loops <= 100:
        parser.error("--loops must be between 1 and 100")
    print(json.dumps(measure(args.mode, args.loops, not args.no_effects), indent=2))
