"""Exercise the generated Android AutoSync module against a disposable local host and AVD."""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
import time


ROOT = Path(__file__).resolve().parents[1]
TOOLCHAIN = Path(r"C:\AI-Work\Toolchains\MobileBasicTool")
ADB = TOOLCHAIN / "android-sdk" / "platform-tools" / "adb.exe"
EMULATOR = TOOLCHAIN / "android-sdk" / "emulator" / "emulator.exe"
AVD_NAME = "MA_A34_Sim"
APP_CONFIG = json.loads((ROOT / "mobile-app.json").read_text(encoding="utf-8"))
PACKAGE = APP_CONFIG["application_id"]
APP_ID = APP_CONFIG["app_id"]
TOKEN = "autosync-local-emulator-test-token-0000000000000000"

AUTOSYNC_SOURCE = ROOT.parent / "AutoSync"
sys.path.insert(0, str(AUTOSYNC_SOURCE))
from src.autosync_server import create_server  # noqa: E402


def run(command: list[str], **kwargs) -> subprocess.CompletedProcess:
    check = kwargs.pop("check", True)
    return subprocess.run(command, cwd=ROOT, check=check, **kwargs)


def connected_emulators() -> list[str]:
    result = subprocess.run([str(ADB), "devices"], check=True, capture_output=True,
                            text=True, encoding="utf-8", errors="replace")
    return re.findall(r"^(emulator-\d+)\s+device$", result.stdout, re.M)


def main() -> int:
    if not ADB.is_file() or not EMULATOR.is_file():
        raise RuntimeError("Bundled Android SDK adb/emulator is missing.")

    devices = connected_emulators()
    started_emulator = None
    if not devices:
        started_emulator = subprocess.Popen(
            [str(EMULATOR), "-avd", AVD_NAME, "-no-window", "-no-audio", "-no-boot-anim"],
            cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        serial = "emulator-5554"
        deadline = time.monotonic() + 240
        while time.monotonic() < deadline:
            if started_emulator.poll() is not None:
                raise RuntimeError(f"Disposable AVD {AVD_NAME} exited during startup.")
            if serial in connected_emulators():
                boot = subprocess.run([str(ADB), "-s", serial, "shell", "getprop", "sys.boot_completed"],
                                      check=False, capture_output=True, text=True,
                                      encoding="utf-8", errors="replace")
                if boot.stdout.strip() == "1":
                    break
            time.sleep(2)
        else:
            run([str(ADB), "-s", serial, "emu", "kill"], check=False)
            raise RuntimeError(f"Disposable AVD {AVD_NAME} did not finish booting.")
    else:
        if len(devices) != 1:
            raise RuntimeError("Keep exactly one Android emulator connected; this runner never targets a phone.")
        serial = devices[0]

    def adb(*args: str) -> list[str]:
        return [str(ADB), "-s", serial, *args]

    installed = False
    server = None
    server_thread = None
    temporary = tempfile.TemporaryDirectory(prefix="app-one-autosync-avd-")
    try:
        existing = subprocess.run(adb("shell", "pm", "path", PACKAGE), check=False,
                                  capture_output=True, text=True, encoding="utf-8", errors="replace").stdout.strip()
        if existing:
            raise RuntimeError(f"Refusing to replace an already-installed {PACKAGE} test app.")

        server = create_server("127.0.0.1", 0, Path(temporary.name) / "synthetic-host", {APP_ID: TOKEN})
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        endpoint = f"http://10.0.2.2:{server.server_address[1]}"

        base_env = os.environ.copy()
        base_env.pop("APP_VERSION_NAME", None)
        base_env.pop("APP_VERSION_CODE", None)
        run([os.environ.get("COMSPEC") or "cmd.exe", "/d", "/c", "build-mobile.cmd", "debug"],
            env=base_env)
        baseline = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
        run(adb("install", str(baseline)))
        installed = True

        test_env = base_env.copy()
        test_env["LOCAL_AUTOSYNC_SERVER_URL"] = endpoint
        test_env["LOCAL_AUTOSYNC_TOKEN"] = TOKEN
        test_env["LOCAL_INSTRUMENTATION_TEST_CLASS"] = (
            "com.siny.mobilebasic.modules.AutoSyncLocalHostTest"
        )
        run(adb("logcat", "-c"))
        try:
            run([os.environ.get("COMSPEC") or "cmd.exe", "/d", "/c", "build-mobile.cmd", "instrumented"],
                env=test_env)
        except Exception:
            log = subprocess.run(adb("logcat", "-d", "-s", "TestRunner", "AndroidRuntime"), check=False,
                                 capture_output=True, text=True, encoding="utf-8", errors="replace").stdout
            failure_log = ROOT / "tests" / "autosync-avd-failure.log"
            failure_log.write_text(log, encoding="utf-8")
            raise
        log = subprocess.run(adb("logcat", "-d", "-s", "TestRunner"), check=True,
                             capture_output=True, text=True, encoding="utf-8", errors="replace").stdout
        if "run finished: 1 tests, 0 failed, 0 ignored" not in log:
            raise RuntimeError("Android AutoSync local-host test did not report a clean pass.")

        state = server.store.state(APP_ID)
        records = {record["record_id"]: record for record in state["records"]}
        sync_record = "android-sync-" + APP_ID.replace("-", "_")
        if sync_record not in records or not records[sync_record]["deleted"]:
            raise RuntimeError("Android edits/deletes did not reach the isolated AutoSync host.")
        offline_record = sync_record + "-offline"
        if offline_record not in records or records[offline_record]["payload"].get("text") != "keep while offline":
            raise RuntimeError("Android did not replay its queued offline change after reconnecting.")
    finally:
        if server is not None:
            server.shutdown()
            if server_thread is not None:
                server_thread.join(timeout=5)
            server.server_close()
        temporary.cleanup()
        if installed:
            run(adb("shell", "am", "force-stop", PACKAGE), check=False,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            subprocess.run(adb("uninstall", PACKAGE), check=False, capture_output=True,
                           text=True, encoding="utf-8", errors="replace")
        if started_emulator is not None:
            run(adb("emu", "kill"), check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                started_emulator.wait(timeout=20)
            except subprocess.TimeoutExpired:
                started_emulator.terminate()

    print("Android AutoSync verified through the installed app: pull, push, peer conflict, both conflict choices, tombstone, offline queue, authentication retry, and replay.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
