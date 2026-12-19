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
    version = {"base": "0.4.0", "previous": "0.5.0"}.get(mode, "0.8.0")
    if f"versionName={version}" not in state or "DEBUGGABLE" not in state:
        raise RuntimeError(f"Install the {version} debug APK before this test.")
    run("shell", "run-as", PACKAGE, "test", "!", "-e", "files/musegadget/pairing.json")
    if "GadgetService" in run("shell", "dumpsys", "activity", "services", PACKAGE):
        raise RuntimeError("Stop the gadget before running the test.")
    previous = access()
    if previous not in ("null", "", ACCESS):
        raise RuntimeError("Use a clean test AVD without other accessibility services.")
    try:
        # Instrumentation restarts the app, so reconnect accessibility after it starts.
        set_access("null")
        with subprocess.Popen(adb + ["shell", "am", "instrument", "-w", "-e", "class",
                              PACKAGE + ".SpeedTest", "-e", "speed", mode, "-e", "loops", str(loops),
                              "-e", "effects", "on" if effects else "off",
                              PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"],
                              stdout=subprocess.PIPE, encoding="utf-8") as proc:
            for _ in range(60):
                if proc.poll() is not None:
                    break
                if "GadgetService" in run("shell", "dumpsys", "activity", "services", PACKAGE):
                    set_access(ACCESS)
                    break
                time.sleep(.15)
            try:
                out, _ = proc.communicate(timeout=120)
            except subprocess.TimeoutExpired:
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
