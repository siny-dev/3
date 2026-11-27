"""Run the generic AutoUpdate base-tool flow against a disposable Android AVD."""
from __future__ import annotations

import hashlib
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import time


ROOT = Path(__file__).resolve().parents[1]
TOOLCHAIN = Path(r"C:\AI-Work\Toolchains\MobileBasicTool")
ADB = TOOLCHAIN / "android-sdk" / "platform-tools" / "adb.exe"
EMULATOR = TOOLCHAIN / "android-sdk" / "emulator" / "emulator.exe"
AVD_NAME = "MA_A34_Sim"
APP_CONFIG = json.loads((ROOT / "mobile-app.json").read_text(encoding="utf-8"))
APP_VERSION = json.loads((ROOT / "version.json").read_text(encoding="utf-8"))
PACKAGE = APP_CONFIG["application_id"]
APP_ID = APP_CONFIG["app_id"]
BASE_VERSION = APP_VERSION["version"]
BASE_CODE = int(APP_VERSION["version_code"])
NEXT_CODE = BASE_CODE + 1
ROLLBACK_INSTALL_CODE = NEXT_CODE + 4


def next_patch(version: str) -> str:
    match = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)", version)
    if not match:
        raise RuntimeError("The app's starting version must use semantic X.Y.Z format.")
    major, minor, patch = map(int, match.groups())
    return f"{major}.{minor}.{patch + 1}"


NEXT_VERSION = next_patch(BASE_VERSION)
PORT = 18766


def run(command: list[str], **kwargs) -> subprocess.CompletedProcess:
    check = kwargs.pop("check", True)
    return subprocess.run(command, cwd=ROOT, check=check, **kwargs)


def connected_emulators() -> list[str]:
    result = subprocess.run([str(ADB), "devices"], check=True,
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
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
                                     check=False, capture_output=True, text=True, encoding="utf-8", errors="replace")
                if boot.stdout.strip() == "1":
                    break
            time.sleep(2)
        else:
            raise RuntimeError(f"Disposable AVD {AVD_NAME} did not finish booting.")
    else:
        if len(devices) != 1:
            raise RuntimeError("Keep exactly one Android emulator connected; the runner never targets a physical phone.")
        serial = devices[0]

    def adb(*args: str) -> list[str]:
        return [str(ADB), "-s", serial, *args]

    existing = subprocess.run(adb("shell", "pm", "path", PACKAGE),
                              check=False, capture_output=True, text=True).stdout.strip()
    if existing:
        if started_emulator is not None:
            subprocess.run(adb("emu", "kill"), check=False, capture_output=True)
        raise RuntimeError(f"Refusing to replace an already-installed {PACKAGE} test app.")

    with tempfile.TemporaryDirectory(prefix="base-autoupdate-avd-") as temp_name:
        temp = Path(temp_name)
        builder = temp / "build-candidate.cmd"
        builder.write_text(
            "@echo off\n"
            f'set "APP_VERSION_NAME={NEXT_VERSION}"\n'
            f'set "APP_VERSION_CODE={NEXT_CODE}"\n'
            "call build-mobile.cmd debug\n"
            "exit /b %ERRORLEVEL%\n",
            encoding="ascii",
        )
        run([os.environ.get("COMSPEC", "cmd.exe"), "/d", "/c", str(builder)])
        candidate = temp / "candidate.apk"
        shutil.copy2(ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk", candidate)
        digest = hashlib.sha256(candidate.read_bytes()).hexdigest()

        rollback_builder = temp / "build-rollback-candidate.cmd"
        rollback_builder.write_text(
            "@echo off\n"
            f'set "APP_VERSION_NAME={BASE_VERSION}"\n'
            f'set "APP_VERSION_CODE={ROLLBACK_INSTALL_CODE}"\n'
            "call build-mobile.cmd debug\n"
            "exit /b %ERRORLEVEL%\n",
            encoding="ascii",
        )
        run([os.environ.get("COMSPEC", "cmd.exe"), "/d", "/c", str(rollback_builder)])
        rollback_candidate = temp / "rollback.apk"
        shutil.copy2(ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk",
                     rollback_candidate)
        rollback_digest = hashlib.sha256(rollback_candidate.read_bytes()).hexdigest()

        base_env = os.environ.copy()
        base_env["APP_VERSION_NAME"] = BASE_VERSION
        base_env["APP_VERSION_CODE"] = str(BASE_CODE)
        run([os.environ.get("COMSPEC", "cmd.exe"), "/d", "/c",
             str(ROOT / "build-mobile.cmd"), "debug"], env=base_env)
        baseline = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
        run(adb("install", str(baseline)))

        def manifest(version: str, code: int, emergency: dict | None = None,
                     rollback: list[dict] | None = None, bad_sha: bool = False) -> bytes:
            value = {"schema": 1, "platform": "android", "app_id": APP_ID,
                     "package_name": PACKAGE, "version": version, "version_code": code,
                     "apk_url": f"http://127.0.0.1:{PORT}/candidate.apk",
                     "sha256": ("0" * 64 if bad_sha else digest)}
            if emergency is not None:
                value["emergency_patch"] = emergency
            if rollback is not None:
                value["stable_source_version_code"] = 4
                value["rollback_versions"] = rollback
            return json.dumps(value).encode("utf-8")

        normal = manifest(NEXT_VERSION, NEXT_CODE)
        emergency_feed = {
            "schema": 1, "platform": "android", "app_id": APP_ID,
            "package_name": PACKAGE,
            # A valid mandatory emergency payload must take precedence even if
            # the ordinary latest-release fields are absent or malformed.
            "emergency_patch": {
            "enabled": True, "mandatory": True, "version": NEXT_VERSION,
            "version_code": NEXT_CODE, "apk_url": f"http://127.0.0.1:{PORT}/candidate.apk",
            "sha256": digest, "message": "Local emergency patch test",
            },
        }
        emergency_feed = json.dumps(emergency_feed).encode("utf-8")
        rollback_versions = []
        for source_code in range(1, 581):
            selected_stable = source_code == 4
            rollback_versions.append({
                "version": BASE_VERSION if selected_stable else f"1.0.{source_code}",
                "source_version_code": source_code,
                "version_code": NEXT_CODE + source_code,
                "apk_url": f"http://127.0.0.1:{PORT}/rollback.apk" if selected_stable
                else f"http://127.0.0.1:{PORT}/candidate.apk",
                "sha256": rollback_digest if selected_stable else digest,
                "release_notes": "Simulated release history " + ("x" * 420),
            })
        rollback_feed = manifest(BASE_VERSION, BASE_CODE, rollback=rollback_versions)
        bad_feed = manifest(NEXT_VERSION, NEXT_CODE, bad_sha=True)

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                routes = {
                    "/manifest": (normal, "application/json"),
                    "/emergency-manifest": (emergency_feed, "application/json"),
                    "/rollback-manifest": (rollback_feed, "application/json"),
                    "/bad-manifest": (bad_feed, "application/json"),
                    "/candidate.apk": (candidate.read_bytes(), "application/vnd.android.package-archive"),
                    "/rollback.apk": (rollback_candidate.read_bytes(), "application/vnd.android.package-archive"),
                }
                item = routes.get(self.path)
                if item is None:
                    self.send_error(404)
                    return
                body, content_type = item
                self.send_response(200)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            run(adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}"))
            env = base_env.copy()
            env["LOCAL_UPDATE_MANIFEST_URL"] = f"http://127.0.0.1:{PORT}/manifest"
            env["LOCAL_UPDATE_VERSION_CODE"] = str(NEXT_CODE)
            env["LOCAL_UPDATE_TEST_CLASS"] = (
                "com.siny.mobilebasic.modules.AutoUpdateBaseFeedTest"
            )
            run(adb("logcat", "-c"))
            run(["build-mobile.cmd", "instrumented"], env=env)
            log = subprocess.run(adb("logcat", "-d", "-s", "TestRunner", "BaseAutoUpdateTest"),
                                 check=True, capture_output=True, text=True, encoding="utf-8",
                                 errors="replace").stdout
            if "run finished: 2 tests, 0 failed, 0 ignored" not in log:
                raise RuntimeError("Base AutoUpdate instrumentation test did not report a clean pass.")
            if "PackageInstaller state: needs-permission" not in log:
                raise RuntimeError("Clean AVD did not exercise Android's update-install permission boundary.")
            if "Automatic launch update reached Android permission gate" not in log:
                raise RuntimeError("The base app did not automatically check and stage its launch update.")
        finally:
            server.shutdown()
            thread.join(timeout=5)
            run(adb("reverse", "--remove", f"tcp:{PORT}"), check=False)
            uninstall_error = ""
            for attempt in range(6):
                run(adb("shell", "am", "force-stop", PACKAGE), check=False,
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                uninstall = subprocess.run(adb("uninstall", PACKAGE), cwd=ROOT, check=False,
                                           capture_output=True, text=True, encoding="utf-8", errors="replace")
                if uninstall.returncode == 0:
                    uninstall_error = ""
                    break
                uninstall_error = (uninstall.stderr or uninstall.stdout).strip()
                time.sleep(2)
            remaining = subprocess.run(adb("shell", "pm", "path", PACKAGE), check=False,
                                       capture_output=True, text=True, encoding="utf-8", errors="replace").stdout.strip()
            if started_emulator is not None:
                run(adb("emu", "kill"), check=False)
                try:
                    started_emulator.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    started_emulator.terminate()
            if remaining:
                raise RuntimeError("Disposable test app cleanup failed: " + uninstall_error)
    print("Base-tool AutoUpdate verified automatic launch download, selected rollback APK verification/staging, emergency staging, SHA rejection, and Android's install-permission boundary.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
