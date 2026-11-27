#!/usr/bin/env python3
"""Build, sign and publish a mobile app candidate; promote only after review."""
from __future__ import annotations

import argparse
import base64
import ctypes
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
TOOLCHAIN = Path(r"C:\AI-Work\Toolchains\MobileBasicTool")
APP_ID_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,62}$")
VERSION_RE = re.compile(r"^[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}$")
SOURCE_REF_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$")
REPO_RE = re.compile(r"^https://github\.com/([A-Za-z0-9-]+)/([A-Za-z0-9._-]+)$")
MAX_APK_BYTES = 256 * 1024 * 1024
MAX_ROLLBACK_VERSIONS = 50
AUTOUPDATE_REPOSITORY = "siny-dev/auto-update"


class ReleaseError(RuntimeError):
    pass


def read_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise ReleaseError(f"Cannot read required JSON: {path.name}") from exc
    if not isinstance(value, dict):
        raise ReleaseError(f"Expected an object in {path.name}")
    return value


def validate_version(version_name: str, version_code: int) -> tuple[str, int]:
    if not VERSION_RE.fullmatch(version_name) or "/" in version_name or "\\" in version_name:
        raise ValueError("Version name must be a short version label without path characters.")
    if type(version_code) is not int or not 1 <= version_code <= 2_100_000_000:
        raise ValueError("versionCode must be a positive Android integer.")
    return version_name, version_code


def candidate_tag(version_name: str, version_code: int, app_id: str = "") -> str:
    validate_version(version_name, version_code)
    if app_id and not APP_ID_RE.fullmatch(app_id):
        raise ValueError("Invalid app_id for candidate release tag.")
    prefix = f"candidate-{app_id}-" if app_id else "candidate-"
    return f"{prefix}v{version_name}-{version_code}"


def parse_repository_url(value: str) -> tuple[str, str]:
    match = REPO_RE.fullmatch(value.rstrip("/"))
    if not match:
        raise ReleaseError("github-app.json must contain this app's HTTPS GitHub repository URL.")
    return match.group(1), match.group(2)

def update_target(mapping: dict[str, Any], app_id: str) -> tuple[str, str, str, str]:
    modules = mapping.get("module_repositories")
    updater = modules.get("AutoUpdate", {}) if isinstance(modules, dict) else {}
    repository = str(updater.get("repository") or AUTOUPDATE_REPOSITORY)
    match = re.fullmatch(r"([A-Za-z0-9-]+)/([A-Za-z0-9._-]+)", repository)
    if not match:
        raise ReleaseError("AutoUpdate module repository must be owner/repository.")
    owner, repo = match.groups()
    path = str(updater.get("manifest_path") or f"feeds/{app_id}/stable.json")
    if path != f"feeds/{app_id}/stable.json":
        raise ReleaseError("AutoUpdate feed path must be scoped to this app_id.")
    url = f"https://raw.githubusercontent.com/{owner}/{repo}/main/{path}"
    configured = str(mapping.get("update_manifest_url") or updater.get("manifest_url") or url)
    if configured != url:
        raise ReleaseError("AutoUpdate manifest URL does not match its fixed module repository.")
    return owner, repo, path, url


def build_release_metadata(app_id: str, package_name: str, version_name: str,
                           version_code: int, apk_name: str, digest: str,
                           source_ref: str = "", source_version_code: int = 0) -> dict[str, Any]:
    validate_version(version_name, version_code)
    if not APP_ID_RE.fullmatch(app_id):
        raise ValueError("Invalid app_id in mobile-app.json.")
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", package_name):
        raise ValueError("Invalid Android package name in mobile-app.json.")
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("Invalid APK SHA-256.")
    if Path(apk_name).name != apk_name or not apk_name.endswith(".apk"):
        raise ValueError("Invalid APK asset name.")
    result = {"schema": 1, "app_id": app_id, "package_name": package_name,
              "version": version_name, "version_code": version_code,
              "apk_name": apk_name, "sha256": digest}
    if source_ref:
        if not re.fullmatch(r"[0-9a-f]{40,64}", source_ref) or type(source_version_code) is not int or source_version_code <= 0:
            raise ValueError("Rollback source metadata must contain an exact commit and positive source versionCode.")
        result.update({"source_ref": source_ref, "source_version_code": source_version_code})
    elif source_version_code:
        raise ValueError("A source versionCode cannot be stored without its exact source commit.")
    return result


class DataBlob(ctypes.Structure):
    _fields_ = [("cbData", ctypes.c_uint32), ("pbData", ctypes.POINTER(ctypes.c_ubyte))]


def _windows_dpapi(data: bytes, protect: bool) -> bytes:
    if os.name != "nt":
        raise ReleaseError("Android release signing is available from this Windows development PC.")
    crypt32 = ctypes.WinDLL("crypt32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    source = ctypes.create_string_buffer(data)
    input_blob = DataBlob(len(data), ctypes.cast(source, ctypes.POINTER(ctypes.c_ubyte)))
    output_blob = DataBlob()
    flags = 0x1  # CRYPTPROTECT_UI_FORBIDDEN
    if protect:
        ok = crypt32.CryptProtectData(ctypes.byref(input_blob), None, None, None, None,
                                      flags, ctypes.byref(output_blob))
    else:
        ok = crypt32.CryptUnprotectData(ctypes.byref(input_blob), None, None, None, None,
                                        flags, ctypes.byref(output_blob))
    if not ok:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        return ctypes.string_at(output_blob.pbData, output_blob.cbData)
    finally:
        kernel32.LocalFree(output_blob.pbData)


def _signing_root(app_id: str) -> Path:
    local = os.environ.get("LOCALAPPDATA")
    if not local:
        raise ReleaseError("Windows local application data path is unavailable.")
    return Path(local) / "Siny" / "AndroidSigning" / app_id


def _run(command: list[str], *, cwd: Path | None = None, env: dict[str, str] | None = None,
         input_text: str | None = None) -> str:
    try:
        result = subprocess.run(command, cwd=cwd, env=env, input=input_text, text=True,
                                encoding="utf-8", errors="replace",
                                capture_output=True, check=False, timeout=1800,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise ReleaseError(f"Command could not finish: {Path(command[0]).name}") from exc
    if result.returncode:
        detail = (result.stderr or result.stdout).strip().splitlines()
        raise ReleaseError(f"{Path(command[0]).name} failed: " + (detail[-1][:350] if detail else "unknown error"))
    return result.stdout.strip()


def _tool(name: str) -> Path:
    executable = TOOLCHAIN / "jdk17" / "jdk-17.0.21+9" / "bin" / f"{name}.exe"
    if not executable.is_file():
        raise ReleaseError(f"Bundled Android tool is missing: {name}")
    return executable


def ensure_signing_key(app_id: str) -> tuple[Path, str, str]:
    root = _signing_root(app_id)
    root.mkdir(parents=True, exist_ok=True)
    config_path = root / "signing.json"
    key_path = root / "release.p12"
    alias = "app-release"
    keytool = _tool("keytool")
    if config_path.exists() or key_path.exists():
        if not config_path.is_file() or not key_path.is_file():
            raise ReleaseError("A partial signing-key setup exists. It was preserved; no new key was generated.")
        config = read_json(config_path)
        if config.get("schema") != 1 or config.get("app_id") != app_id or config.get("key_file") != str(key_path):
            raise ReleaseError("The existing signing-key record does not match this app; it was preserved.")
        try:
            password = _windows_dpapi(base64.b64decode(config["password_dpapi"], validate=True), False).decode("utf-8")
        except Exception as exc:
            raise ReleaseError("The protected signing-key password cannot be recovered under this Windows account.") from exc
        if not password:
            raise ReleaseError("The recovered signing-key password is empty.")
        return key_path, alias, password

    import secrets
    password = secrets.token_urlsafe(36)
    fd, password_file_name = tempfile.mkstemp(prefix=".android-signing-", suffix=".txt", dir=root)
    password_file = Path(password_file_name)
    try:
        with os.fdopen(fd, "w", encoding="ascii", newline="") as stream:
            stream.write(password)
        _run([str(keytool), "-genkeypair", "-noprompt", "-alias", alias,
              "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000",
              "-storetype", "PKCS12", "-keystore", str(key_path),
              "-storepass:file", str(password_file), "-keypass:file", str(password_file),
              "-dname", "CN=" + app_id])
        protected = _windows_dpapi(password.encode("utf-8"), True)
        config = {"schema": 1, "app_id": app_id, "key_file": str(key_path),
                  "key_alias": alias, "password_dpapi": base64.b64encode(protected).decode("ascii")}
        temporary = config_path.with_suffix(".tmp")
        temporary.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
        os.replace(temporary, config_path)
        return key_path, alias, password
    except Exception:
        if key_path.exists():
            key_path.unlink()
        raise
    finally:
        try:
            password_file.unlink()
        except FileNotFoundError:
            pass


def _github_token() -> str:
    result = subprocess.run(["git", "credential", "fill"],
                            input="protocol=https\nhost=github.com\n\n", text=True,
                            encoding="utf-8", errors="replace",
                            capture_output=True, check=False,
                            env={**os.environ, "GIT_TERMINAL_PROMPT": "0"},
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if result.returncode:
        raise ReleaseError("Git Credential Manager has no GitHub sign-in for this Windows account.")
    values = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
    token = values.get("password", "")
    if not token:
        raise ReleaseError("Git Credential Manager returned no GitHub credential.")
    return token


def _api(method: str, url: str, token: str, body: dict[str, Any] | bytes | None = None,
         content_type: str = "application/vnd.github+json", accept: str = "application/vnd.github+json") -> dict[str, Any] | bytes:
    data = body if isinstance(body, bytes) else (json.dumps(body).encode("utf-8") if body is not None else None)
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Authorization", "Bearer " + token)
    request.add_header("Accept", accept)
    request.add_header("X-GitHub-Api-Version", "2022-11-28")
    if data is not None:
        request.add_header("Content-Type", content_type)
    try:
        with urllib.request.urlopen(request, timeout=45) as response:
            payload = response.read(MAX_APK_BYTES + 1)
            if len(payload) > MAX_APK_BYTES:
                raise ReleaseError("GitHub response exceeded the allowed file size.")
            if "json" in response.headers.get("Content-Type", ""):
                value = json.loads(payload.decode("utf-8"))
                return value if isinstance(value, dict) else {}
            return payload
    except urllib.error.HTTPError as exc:
        try:
            body_text = exc.read(4096).decode("utf-8", "replace")
            message = json.loads(body_text).get("message", "")
        except Exception:
            message = ""
        raise ReleaseError(f"GitHub API request failed (HTTP {exc.code}). {str(message)[:240]}") from exc
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        raise ReleaseError("GitHub could not be reached or returned invalid JSON.") from exc


def _download_public_asset(url: str) -> bytes:
    parsed = urllib.parse.urlparse(url)
    if (parsed.scheme != "https" or parsed.hostname != "github.com" or parsed.username
            or parsed.password or parsed.fragment or "/releases/download/" not in parsed.path):
        raise ReleaseError("Release asset URL is not a public GitHub release download.")
    request = urllib.request.Request(url, headers={"Accept": "application/octet-stream"})
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            payload = response.read(MAX_APK_BYTES + 1)
    except (urllib.error.URLError, TimeoutError) as exc:
        raise ReleaseError("The public candidate release asset could not be downloaded.") from exc
    if not 0 < len(payload) <= MAX_APK_BYTES:
        raise ReleaseError("The candidate release asset is empty or too large.")
    return payload


def _load_identity(project: Path) -> tuple[dict[str, Any], dict[str, Any], str, str]:
    app = read_json(project / "mobile-app.json")
    mapping = read_json(project / "github-app.json")
    app_id = str(app.get("app_id", ""))
    if not APP_ID_RE.fullmatch(app_id) or mapping.get("app_id") != app_id:
        raise ReleaseError("mobile-app.json and github-app.json app IDs do not match.")
    if app.get("platform") != "android":
        raise ReleaseError("This release command accepts only an Android project.")
    owner, repository = parse_repository_url(str(mapping.get("repository_url", "")))
    package_name = str(app.get("application_id", ""))
    expected_clone = f"https://github.com/{owner}/{repository}.git"
    if (mapping.get("repository_name") != repository or mapping.get("application_id") != package_name
            or str(mapping.get("clone_url", expected_clone)).rstrip("/") not in (expected_clone, expected_clone[:-4])):
        raise ReleaseError("GitHub repository mapping does not match the generated app identity.")
    build_file = project / "app" / "build.gradle"
    if not package_name or not build_file.is_file():
        raise ReleaseError("Generated Android app identity or Gradle build file is missing.")
    return app, mapping, owner, repository


def _git(project: Path, *args: str) -> str:
    return _run(["git", "-C", str(project), *args])


def _assert_publishable_tree(project: Path) -> str:
    if _git(project, "status", "--porcelain"):
        raise ReleaseError("Git working tree has local edits. Commit or preserve them before releasing.")
    branch = _git(project, "branch", "--show-current")
    if branch != "main":
        raise ReleaseError("Releases must start from the main branch; no branch was switched automatically.")
    return _git(project, "rev-parse", "HEAD")


def _extract_archive(project: Path, source_ref: str, destination: Path) -> None:
    if not SOURCE_REF_RE.fullmatch(source_ref):
        raise ReleaseError("Rollback source must be a Git commit, tag, or branch name without option syntax.")
    raw = subprocess.run(["git", "-C", str(project), "archive", "--format=zip", source_ref],
                         capture_output=True, check=False, timeout=120)
    if raw.returncode:
        raise ReleaseError("Rollback source ref is not present in this repository.")
    destination.mkdir(parents=True, exist_ok=False)
    with zipfile.ZipFile(__import__("io").BytesIO(raw.stdout)) as archive:
        root = destination.resolve()
        for member in archive.infolist():
            rel = PurePosixPath(member.filename)
            if rel.is_absolute() or ".." in rel.parts:
                raise ReleaseError("Git archive contains an unsafe path; extraction stopped.")
            target = (destination / Path(*rel.parts)).resolve()
            if root not in target.parents and target != root:
                raise ReleaseError("Git archive path escaped the temporary project directory.")
        archive.extractall(destination)


def _stable_version(mapping: dict[str, Any], app_id: str, package_name: str) -> tuple[dict[str, Any], int]:
    _, _, _, url = update_target(mapping, app_id)
    request = urllib.request.Request(url, headers={"Accept": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            raw = response.read(256 * 1024 + 1)
    except (urllib.error.URLError, TimeoutError) as exc:
        raise ReleaseError("AutoUpdate stable feed could not be read from the fixed repository.") from exc
    if len(raw) > 256 * 1024:
        raise ReleaseError("AutoUpdate stable feed is too large.")
    try:
        manifest = json.loads(raw.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ReleaseError("AutoUpdate stable feed is invalid JSON.") from exc
    if (not isinstance(manifest, dict) or manifest.get("schema") != 1
            or manifest.get("platform") != "android" or manifest.get("app_id") != app_id
            or manifest.get("package_name") != package_name):
        raise ReleaseError("Stable update feed identity is invalid.")
    try:
        code = int(manifest["version_code"])
    except (KeyError, TypeError, ValueError) as exc:
        raise ReleaseError("Stable update feed versionCode is invalid.") from exc
    return manifest, code

def _publish_stable_feed(mapping: dict[str, Any], app_id: str, manifest: dict[str, Any], token: str) -> str:
    owner, repo, path, _ = update_target(mapping, app_id)
    api = f"https://api.github.com/repos/{owner}/{repo}"
    encoded_path = urllib.parse.quote(path, safe="/")
    current = _api("GET", api + "/contents/" + encoded_path, token)
    sha = current.get("sha") if isinstance(current, dict) else None
    if not isinstance(sha, str) or not sha:
        raise ReleaseError("AutoUpdate stable feed is missing from the fixed repository.")
    payload = {"message": f"Promote {app_id} Android {manifest['version']} ({manifest['version_code']})",
               "content": base64.b64encode((json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode("utf-8")).decode("ascii"),
               "sha": sha, "branch": "main"}
    result = _api("PUT", api + "/contents/" + encoded_path, token, payload)
    commit = result.get("commit", {}) if isinstance(result, dict) else {}
    return str(commit.get("html_url") or f"https://github.com/{owner}/{repo}/commits/main/{encoded_path}")


def _require_version_code_advance(version_code: int, stable_code: int) -> None:
    if version_code <= stable_code:
        raise ReleaseError(f"versionCode {version_code} must be higher than the stable versionCode {stable_code}.")


def _max_installer_version_code(feed: dict[str, Any], stable_code: int) -> int:
    maximum = stable_code
    emergency = feed.get("emergency_patch")
    if isinstance(emergency, dict) and emergency.get("enabled") is True and emergency.get("mandatory") is True:
        emergency_code = emergency.get("version_code")
        if type(emergency_code) is int and 0 < emergency_code <= 2_100_000_000:
            maximum = max(maximum, emergency_code)
    entries = feed.get("rollback_versions", [])
    if isinstance(entries, list):
        for item in entries:
            if not isinstance(item, dict):
                continue
            install_code = item.get("version_code")
            if type(install_code) is int and 0 < install_code <= 2_100_000_000:
                maximum = max(maximum, install_code)
    return maximum


def _stable_source_code(feed: dict[str, Any], source_version_code: int) -> int:
    if type(source_version_code) is not int or source_version_code <= 0:
        raise ReleaseError("Stable source versionCode must be a positive integer.")
    current = feed.get("source_version_code", feed.get("version_code"))
    rollback_entries = feed.get("rollback_versions", [])
    known = {
        item.get("source_version_code")
        for item in rollback_entries if isinstance(item, dict)
    } if isinstance(rollback_entries, list) else set()
    if source_version_code != current and source_version_code not in known:
        raise ReleaseError("Mark stability only for the current source or a verified rollback catalog entry.")
    return source_version_code


def _emergency_patch_entry(version_name: str, version_code: int, apk_url: str,
                           digest: str, release_tag: str, message: str,
                           stable_code: int) -> dict[str, Any]:
    validate_version(version_name, version_code)
    _require_version_code_advance(version_code, stable_code)
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ReleaseError("Emergency patch APK SHA-256 is invalid.")
    parsed = urllib.parse.urlsplit(apk_url)
    if (parsed.scheme != "https" or parsed.hostname != "github.com" or parsed.username
            or parsed.password or parsed.fragment or not parsed.path.endswith(".apk")):
        raise ReleaseError("Emergency patch APK must be a public HTTPS GitHub release asset.")
    if not release_tag.strip():
        raise ReleaseError("Emergency candidate release tag is missing.")
    return {"enabled": True, "mandatory": True, "version": version_name,
            "version_code": version_code, "apk_url": apk_url, "sha256": digest,
            "release_tag": release_tag, "message": " ".join(message.split())[:200]}


def _mark_stable(project: Path, source_version_code: int) -> str:
    app, mapping, _, _ = _load_identity(project)
    _assert_publishable_tree(project)
    app_id = str(app["app_id"])
    package = str(app["application_id"])
    current, _ = _stable_version(mapping, app_id, package)
    selected = _stable_source_code(current, source_version_code)
    updated = dict(current)
    updated["stable_source_version_code"] = selected
    return _publish_stable_feed(mapping, app_id, updated, _github_token())


def _publish_emergency_patch(project: Path, tag: str, message: str = "") -> str:
    app, mapping, _, _ = _load_identity(project)
    _assert_publishable_tree(project)
    app_id = str(app["app_id"])
    package = str(app["application_id"])
    if not re.fullmatch(r"candidate-" + re.escape(app_id) + r"-v[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}-[1-9][0-9]*", tag):
        raise ReleaseError("Select a candidate release tag created for this app_id.")
    current, stable_code = _stable_version(mapping, app_id, package)
    owner, repo, _, _ = update_target(mapping, app_id)
    token = _github_token()
    api = f"https://api.github.com/repos/{owner}/{repo}"
    release = _api("GET", api + "/releases/tags/" + urllib.parse.quote(tag, safe=""), token)
    if not isinstance(release, dict) or release.get("draft") or not release.get("prerelease"):
        raise ReleaseError("Emergency patches accept only published candidate prereleases.")
    assets = release.get("assets", [])
    metadata_asset = next((asset for asset in assets if asset.get("name") == "release-metadata.json"), None)
    if not metadata_asset:
        raise ReleaseError("Emergency candidate has no release-metadata.json asset.")
    prefix = f"https://github.com/{owner}/{repo}/releases/download/{tag}/"
    metadata_url = str(metadata_asset.get("browser_download_url", ""))
    if metadata_url != prefix + "release-metadata.json":
        raise ReleaseError("Emergency candidate metadata URL does not match its release.")
    try:
        metadata = json.loads(_download_public_asset(metadata_url).decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ReleaseError("Emergency candidate metadata is invalid.") from exc
    if metadata.get("schema") != 1 or metadata.get("app_id") != app_id or metadata.get("package_name") != package:
        raise ReleaseError("Emergency candidate belongs to another app or package.")
    version_name, version_code = validate_version(str(metadata.get("version", "")), metadata.get("version_code"))
    if tag != candidate_tag(version_name, version_code, app_id):
        raise ReleaseError("Emergency candidate tag does not match its version metadata.")
    _require_version_code_advance(version_code, _max_installer_version_code(current, stable_code))
    previous = current.get("emergency_patch")
    previous_code = previous.get("version_code", 0) if isinstance(previous, dict) else 0
    if type(previous_code) is int and previous_code > 0 and version_code <= previous_code:
        raise ReleaseError("Emergency patch versionCode must advance beyond the active emergency patch.")
    apk_name = str(metadata.get("apk_name", ""))
    apk_asset = next((asset for asset in assets if asset.get("name") == apk_name), None)
    apk_url = str(apk_asset.get("browser_download_url", "")) if apk_asset else ""
    if not apk_name.endswith(".apk") or apk_url != prefix + urllib.parse.quote(apk_name, safe=""):
        raise ReleaseError("Emergency candidate APK URL does not match its release asset.")
    payload = _download_public_asset(apk_url)
    digest = hashlib.sha256(payload).hexdigest()
    if digest != metadata.get("sha256"):
        raise ReleaseError("Emergency candidate APK SHA-256 does not match its release metadata.")
    with tempfile.TemporaryDirectory(prefix="mobile-emergency-") as temp_name:
        apk = Path(temp_name) / "emergency.apk"
        apk.write_bytes(payload)
        _verify_apk(apk, package, version_code)
    updated = dict(current)
    updated["emergency_patch"] = _emergency_patch_entry(
        version_name, version_code, apk_url, digest, tag, message, stable_code)
    return _publish_stable_feed(mapping, app_id, updated, token)


def _clear_emergency_patch(project: Path) -> str:
    app, mapping, _, _ = _load_identity(project)
    _assert_publishable_tree(project)
    app_id = str(app["app_id"])
    package = str(app["application_id"])
    current, _ = _stable_version(mapping, app_id, package)
    if "emergency_patch" not in current:
        return "No emergency patch is active; stable feed was not changed."
    updated = dict(current)
    updated.pop("emergency_patch", None)
    return _publish_stable_feed(mapping, app_id, updated, _github_token())


def _source_version_metadata(project: Path, source_ref: str) -> tuple[str, int]:
    if not SOURCE_REF_RE.fullmatch(source_ref):
        raise ReleaseError("Rollback source must be a Git commit, tag, or branch name without option syntax.")
    try:
        raw = subprocess.run(["git", "-C", str(project), "show", f"{source_ref}:version.json"],
                             capture_output=True, check=False, timeout=30)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise ReleaseError("Rollback source version could not be read from Git.") from exc
    if raw.returncode:
        raise ReleaseError("Rollback source has no version.json; select a valid app source commit or tag.")
    try:
        source = json.loads(raw.stdout.decode("utf-8"))
        version, _ = validate_version(str(source["version"]), 1)
        source_code = source["version_code"]
        if type(source_code) is not int or source_code <= 0:
            raise ValueError("invalid source versionCode")
    except (UnicodeError, json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
        raise ReleaseError("Rollback source version.json contains invalid version metadata.") from exc
    return version, source_code


def _resolve_source_commit(project: Path, source_ref: str) -> str:
    if not SOURCE_REF_RE.fullmatch(source_ref):
        raise ReleaseError("Source ref is not a supported local Git commit, tag, or branch.")
    resolved = _git(project, "rev-parse", f"{source_ref}^{{commit}}")
    if not re.fullmatch(r"[0-9a-f]{40,64}", resolved):
        raise ReleaseError("Source ref did not resolve to an exact Git commit.")
    return resolved


def _verified_rollback_entry(project: Path, tag: str, token: str | None = None) -> dict[str, Any]:
    app, mapping, _, _ = _load_identity(project)
    app_id = str(app["app_id"])
    package = str(app["application_id"])
    owner, repo, _, _ = update_target(mapping, app_id)
    if not re.fullmatch(r"candidate-" + re.escape(app_id) + r"-v[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}-[1-9][0-9]*", tag):
        raise ReleaseError("Rollback catalog accepts only this app's candidate releases.")
    auth = token or _github_token()
    api = f"https://api.github.com/repos/{owner}/{repo}"
    release = _api("GET", api + "/releases/tags/" + urllib.parse.quote(tag, safe=""), auth)
    if not isinstance(release, dict) or release.get("draft") or not release.get("prerelease"):
        raise ReleaseError("Rollback catalog accepts only published candidate prereleases.")
    assets = release.get("assets", [])
    prefix = f"https://github.com/{owner}/{repo}/releases/download/{tag}/"
    metadata_asset = next((item for item in assets if item.get("name") == "release-metadata.json"), None)
    metadata_url = str(metadata_asset.get("browser_download_url", "")) if metadata_asset else ""
    if metadata_url != prefix + "release-metadata.json":
        raise ReleaseError("Rollback candidate metadata URL does not match its release.")
    try:
        metadata = json.loads(_download_public_asset(metadata_url).decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ReleaseError("Rollback candidate metadata is invalid.") from exc
    if metadata.get("schema") != 1 or metadata.get("app_id") != app_id or metadata.get("package_name") != package:
        raise ReleaseError("Rollback candidate belongs to another app or package.")
    version_name, install_code = validate_version(str(metadata.get("version", "")), metadata.get("version_code"))
    source_code = metadata.get("source_version_code")
    source_ref = str(metadata.get("source_ref", ""))
    if (tag != candidate_tag(version_name, install_code, app_id)
            or type(source_code) is not int or source_code <= 0
            or not re.fullmatch(r"[0-9a-f]{40,64}", source_ref)):
        raise ReleaseError("Rollback candidate does not identify a verifiable source version.")
    if _resolve_source_commit(project, source_ref) != source_ref:
        raise ReleaseError("Rollback candidate source commit is not present in this app repository.")
    apk_name = str(metadata.get("apk_name", ""))
    apk_asset = next((item for item in assets if item.get("name") == apk_name), None)
    apk_url = str(apk_asset.get("browser_download_url", "")) if apk_asset else ""
    if not apk_name.endswith(".apk") or apk_url != prefix + urllib.parse.quote(apk_name, safe=""):
        raise ReleaseError("Rollback candidate APK URL does not match its release asset.")
    payload = _download_public_asset(apk_url)
    digest = hashlib.sha256(payload).hexdigest()
    if digest != metadata.get("sha256"):
        raise ReleaseError("Rollback candidate APK SHA-256 does not match release metadata.")
    with tempfile.TemporaryDirectory(prefix="mobile-rollback-verify-") as temp_name:
        apk = Path(temp_name) / "rollback.apk"
        apk.write_bytes(payload)
        _verify_apk(apk, package, install_code)
    return {"version": version_name, "source_version_code": source_code,
            "version_code": install_code, "source_ref": source_ref,
            "apk_url": apk_url, "sha256": digest, "release_tag": tag}


def _append_rollback_candidate(project: Path, tag: str) -> str:
    app, mapping, _, _ = _load_identity(project)
    app_id = str(app["app_id"])
    package = str(app["application_id"])
    current, stable_code = _stable_version(mapping, app_id, package)
    token = _github_token()
    entry = _verified_rollback_entry(project, tag, token)
    required = _max_installer_version_code(current, stable_code)
    if entry["version_code"] <= required:
        raise ReleaseError("Rollback candidate versionCode must exceed every published installable version.")
    entries = current.get("rollback_versions", [])
    entries = [item for item in entries if isinstance(item, dict)
               and item.get("source_ref") != entry["source_ref"]] if isinstance(entries, list) else []
    entries.append(entry)
    entries.sort(key=lambda item: item.get("source_version_code", 0), reverse=True)
    updated = dict(current)
    updated["rollback_versions"] = entries[:MAX_ROLLBACK_VERSIONS]
    return _publish_stable_feed(mapping, app_id, updated, token)


def _refresh_rollback_catalog(project: Path, current_feed: dict[str, Any],
                              next_stable_version_code: int, next_source_ref: str,
                              token: str) -> list[dict[str, Any]]:
    sources: list[dict[str, Any]] = []
    raw_entries = current_feed.get("rollback_versions", [])
    if isinstance(raw_entries, list):
        for item in raw_entries:
            if (isinstance(item, dict) and re.fullmatch(r"[0-9a-f]{40,64}", str(item.get("source_ref", "")))
                    and type(item.get("source_version_code")) is int and item["source_version_code"] > 0
                    and isinstance(item.get("version"), str)):
                sources.append({"version": item["version"], "source_version_code": item["source_version_code"],
                                "source_ref": item["source_ref"]})
    current_source_ref = str(current_feed.get("source_ref", ""))
    current_source_code = current_feed.get("source_version_code", current_feed.get("version_code"))
    if (re.fullmatch(r"[0-9a-f]{40,64}", current_source_ref)
            and type(current_source_code) is int and current_source_code > 0
            and isinstance(current_feed.get("version"), str)):
        sources.append({"version": current_feed["version"], "source_version_code": current_source_code,
                        "source_ref": current_source_ref})
    unique: dict[str, dict[str, Any]] = {}
    for source in sources:
        if source["source_ref"] != next_source_ref:
            unique[source["source_ref"]] = source
    ordered = sorted(unique.values(), key=lambda item: item["source_version_code"], reverse=True)[:MAX_ROLLBACK_VERSIONS]
    entries: list[dict[str, Any]] = []
    for offset, source in enumerate(ordered, start=1):
        install_code = next_stable_version_code + offset
        _candidate(project, source["version"], install_code, source["source_ref"],
                   source_version_code=source["source_version_code"])
        tag = candidate_tag(source["version"], install_code, str(_load_identity(project)[0]["app_id"]))
        entries.append(_verified_rollback_entry(project, tag, token))
    return entries


def _rollback_candidate(project: Path, source_ref: str) -> tuple[str, str, int]:
    if not SOURCE_REF_RE.fullmatch(source_ref):
        raise ReleaseError("Rollback source must be a Git commit, tag, or branch name without option syntax.")
    app, _, _, _ = _load_identity(project)
    app_id = str(app["app_id"])
    package = str(app["application_id"])
    _assert_publishable_tree(project)
    current, stable_code = _stable_version(project, app_id, package)
    required_code = _max_installer_version_code(current, stable_code)
    if required_code >= 2_100_000_000:
        raise ReleaseError("Android versionCode limit reached; a rollback update cannot be created.")
    version_name, _ = _source_version_metadata(project, source_ref)
    version_code = required_code + 1
    resolved_source = _resolve_source_commit(project, source_ref)
    candidate_url = _candidate(project, version_name, version_code, resolved_source)
    _append_rollback_candidate(project, candidate_tag(version_name, version_code, app_id))
    return candidate_url, version_name, version_code


def _verify_apk(apk: Path, package_name: str, version_code: int) -> str:
    if not apk.is_file() or not 0 < apk.stat().st_size <= MAX_APK_BYTES:
        raise ReleaseError("Built APK is missing or outside the allowed size.")
    build_tools = TOOLCHAIN / "android-sdk" / "build-tools" / "36.0.0"
    apksigner = build_tools / "lib" / "apksigner.jar"
    aapt = build_tools / "aapt.exe"
    if not apksigner.is_file() or not aapt.is_file():
        raise ReleaseError("Bundled Android APK verification tools are missing.")
    _run([str(_tool("java")), "-Xmx1G", "-jar", str(apksigner), "verify", "--verbose", str(apk)])
    badging = _run([str(aapt), "dump", "badging", str(apk)])
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']*)'", badging, re.M)
    if not match or match.group(1) != package_name or int(match.group(2)) != version_code:
        raise ReleaseError("Signed APK package name or versionCode does not match release metadata.")
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    return digest


def _build_environment(app_id: str, version_name: str, version_code: int) -> dict[str, str]:
    key, alias, password = ensure_signing_key(app_id)
    env = os.environ.copy()
    env.update({
        "JAVA_HOME": str(TOOLCHAIN / "jdk17" / "jdk-17.0.21+9"),
        "ANDROID_HOME": str(TOOLCHAIN / "android-sdk"),
        "ANDROID_SDK_ROOT": str(TOOLCHAIN / "android-sdk"),
        "GRADLE_USER_HOME": str(TOOLCHAIN / "gradle-home"),
        "APP_VERSION_NAME": version_name,
        "APP_VERSION_CODE": str(version_code),
        "ANDROID_KEYSTORE_PATH": str(key),
        "ANDROID_KEYSTORE_PASSWORD": password,
        "ANDROID_KEY_ALIAS": alias,
        "ANDROID_KEY_PASSWORD": password,
    })
    env["PATH"] = str(Path(env["JAVA_HOME"]) / "bin") + os.pathsep + str(TOOLCHAIN / "android-sdk" / "platform-tools") + os.pathsep + env.get("PATH", "")
    return env


def _candidate(project: Path, version_name: str, version_code: int, source_ref: str | None,
               *, source_version_code: int | None = None) -> str:
    validate_version(version_name, version_code)
    if source_ref is not None and not SOURCE_REF_RE.fullmatch(source_ref):
        raise ReleaseError("Rollback source must be a Git commit, tag, or branch name without option syntax.")
    app, mapping, owner, repository = _load_identity(project)
    base_commit = _assert_publishable_tree(project)
    app_id = str(app["app_id"])
    update_owner, update_repo, _, _ = update_target(mapping, app_id)
    current_feed, stable_code = _stable_version(mapping, app_id, str(app["application_id"]))
    required_code = _max_installer_version_code(current_feed, stable_code)
    _require_version_code_advance(version_code, required_code)
    ref = _resolve_source_commit(project, source_ref or base_commit)
    source_code = version_code
    if source_ref is not None:
        if source_version_code is None:
            _, source_code = _source_version_metadata(project, ref)
        elif type(source_version_code) is not int or source_version_code <= 0:
            raise ReleaseError("Rollback source versionCode must be positive.")
        else:
            source_code = source_version_code
    tag = candidate_tag(version_name, version_code, app_id)
    token = _github_token()
    api = f"https://api.github.com/repos/{update_owner}/{update_repo}"
    _api("GET", api, token)
    with tempfile.TemporaryDirectory(prefix="siny-mobile-release-") as temp_name:
        build_root = Path(temp_name) / "project"
        _extract_archive(project, ref, build_root)
        env = _build_environment(str(app["app_id"]), version_name, version_code)
        build_script = build_root / "build-mobile.cmd"
        if not build_script.is_file():
            raise ReleaseError("Generated app does not contain the isolated Android build command.")
        command = [os.environ.get("COMSPEC", "cmd.exe"), "/d", "/c", str(build_script), "release"]
        _run(command, cwd=build_root, env=env)
        apk = build_root / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
        digest = _verify_apk(apk, str(app["application_id"]), version_code)
        asset_name = f"{mapping['repository_name']}-{version_name}-{version_code}.apk"
        metadata = build_release_metadata(str(app["app_id"]), str(app["application_id"]),
                                          version_name, version_code, asset_name, digest,
                                          ref, source_code)
        request_data = {"tag_name": tag, "target_commitish": "main", "name": tag,
                        "body": "Basic Tool signed Android candidate. Promote to stable only after device verification.",
                        "draft": True, "prerelease": True}
        release = _api("POST", api + "/releases", token, request_data)
        if not isinstance(release, dict) or not release.get("upload_url"):
            raise ReleaseError("GitHub created no upload destination for the candidate release.")
        upload_url = str(release["upload_url"]).split("{", 1)[0]
        if not upload_url.startswith("https://uploads.github.com/"):
            raise ReleaseError("GitHub returned an unexpected release upload URL.")
        _api("POST", upload_url + "?name=" + urllib.parse.quote(asset_name), token,
             apk.read_bytes(), "application/vnd.android.package-archive", "application/vnd.github+json")
        meta_name = "release-metadata.json"
        _api("POST", upload_url + "?name=" + urllib.parse.quote(meta_name), token,
             json.dumps(metadata, separators=(",", ":")).encode("utf-8"), "application/json", "application/vnd.github+json")
        _api("PATCH", api + "/releases/" + str(release["id"]), token,
             {"draft": False, "prerelease": True})
        return str(release.get("html_url") or f"https://github.com/{update_owner}/{update_repo}/releases/tag/{tag}")


def _promote(project: Path, tag: str) -> str:
    app, mapping, owner, repository = _load_identity(project)
    _assert_publishable_tree(project)
    app_id = str(app["app_id"])
    if not re.fullmatch(r"candidate-" + re.escape(app_id) + r"-v[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}-[1-9][0-9]*", tag):
        raise ReleaseError("Select a candidate release tag created for this app_id.")
    package = str(app["application_id"])
    current_feed, stable_code = _stable_version(mapping, app_id, package)
    update_owner, update_repo, _, _ = update_target(mapping, app_id)
    token = _github_token()
    api = f"https://api.github.com/repos/{update_owner}/{update_repo}"
    release = _api("GET", api + "/releases/tags/" + urllib.parse.quote(tag, safe=""), token)
    if not isinstance(release, dict) or release.get("draft") or not release.get("prerelease"):
        raise ReleaseError("Promotion accepts only a published candidate prerelease.")
    assets = release.get("assets", [])
    metadata_asset = next((x for x in assets if x.get("name") == "release-metadata.json"), None)
    if not metadata_asset:
        raise ReleaseError("Candidate has no release-metadata.json asset.")
    expected_asset_prefix = f"https://github.com/{update_owner}/{update_repo}/releases/download/{tag}/"
    metadata_url = str(metadata_asset.get("browser_download_url", ""))
    if metadata_url != expected_asset_prefix + "release-metadata.json":
        raise ReleaseError("Candidate metadata URL does not belong to the selected release tag.")
    metadata_bytes = _download_public_asset(metadata_url)
    try:
        metadata = json.loads(metadata_bytes.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ReleaseError("Candidate metadata asset is invalid.") from exc
    if metadata.get("schema") != 1 or metadata.get("app_id") != app_id or metadata.get("package_name") != package:
        raise ReleaseError("Candidate belongs to another app or package.")
    version_name, version_code = validate_version(str(metadata.get("version", "")), metadata.get("version_code"))
    if tag != candidate_tag(version_name, version_code, app_id):
        raise ReleaseError("Candidate tag does not match the version metadata.")
    _require_version_code_advance(version_code, _max_installer_version_code(current_feed, stable_code))
    apk_asset = next((x for x in assets if x.get("name") == metadata.get("apk_name")), None)
    if not apk_asset:
        raise ReleaseError("Candidate APK asset is missing.")
    apk_url = str(apk_asset.get("browser_download_url", ""))
    if apk_url != expected_asset_prefix + urllib.parse.quote(str(metadata.get("apk_name", "")), safe=""):
        raise ReleaseError("Candidate APK URL does not match the selected release tag and asset name.")
    payload = _download_public_asset(apk_url)
    digest = hashlib.sha256(payload).hexdigest()
    if digest != metadata.get("sha256"):
        raise ReleaseError("Candidate APK SHA-256 does not match its signed release metadata.")
    with tempfile.TemporaryDirectory(prefix="siny-mobile-promote-") as temp_name:
        apk = Path(temp_name) / "candidate.apk"
        apk.write_bytes(payload)
        _verify_apk(apk, package, version_code)
    new_feed = dict(current_feed)
    new_feed.update({"version": version_name, "version_code": version_code,
                     "apk_url": apk_url, "sha256": digest, "release_tag": tag})
    new_feed.setdefault("stable_source_version_code",
                        current_feed.get("source_version_code", stable_code))
    source_ref = str(metadata.get("source_ref", ""))
    source_version_code = metadata.get("source_version_code")
    if re.fullmatch(r"[0-9a-f]{40,64}", source_ref) and type(source_version_code) is int and source_version_code > 0:
        if _resolve_source_commit(project, source_ref) != source_ref:
            raise ReleaseError("Candidate source commit is not present in this app repository.")
        new_feed["source_ref"] = source_ref
        new_feed["source_version_code"] = source_version_code
        new_feed["rollback_versions"] = _refresh_rollback_catalog(
            project, current_feed, version_code, source_ref, token)
    emergency = current_feed.get("emergency_patch")
    emergency_code = emergency.get("version_code", 0) if isinstance(emergency, dict) else 0
    if type(emergency_code) is int and emergency_code <= version_code:
        new_feed.pop("emergency_patch", None)
    return _publish_stable_feed(mapping, app_id, new_feed, token)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build a locally signed Android release and promote verified candidates to AutoUpdate stable.")
    sub = parser.add_subparsers(dest="command", required=True)
    candidate = sub.add_parser("candidate", help="build and upload a signed GitHub prerelease")
    candidate.add_argument("version_name")
    candidate.add_argument("version_code", type=int)
    candidate.add_argument("source_ref", nargs="?", help="optional old Git commit/tag to rebuild for a rollback")
    rollback = sub.add_parser("rollback", help="build a higher-version rollback package and add it to the app's rollback list")
    rollback.add_argument("source_ref", help="old app commit or tag to rebuild")
    promote = sub.add_parser("promote", help="verify an uploaded candidate and publish it to the stable update feed")
    promote.add_argument("tag")
    mark_stable = sub.add_parser("mark-stable", help="mark the verified source version as the stable rollback target")
    mark_stable.add_argument("source_version_code", type=int)
    emergency = sub.add_parser("emergency", help="publish a verified candidate as a mandatory emergency patch")
    emergency.add_argument("tag")
    emergency.add_argument("--message", default="", help="short reason shown with the required patch")
    sub.add_parser("clear-emergency", help="remove the active mandatory emergency patch")
    args = parser.parse_args(argv)
    try:
        project = ROOT.resolve()
        if args.command == "candidate":
            result = _candidate(project, args.version_name, args.version_code, args.source_ref)
        elif args.command == "rollback":
            url, version_name, version_code = _rollback_candidate(project, args.source_ref)
            result = f"{url}\nRollback option added: {version_name} (install versionCode {version_code}); active version unchanged."
        elif args.command == "mark-stable":
            result = _mark_stable(project, args.source_version_code)
        elif args.command == "emergency":
            result = _publish_emergency_patch(project, args.tag, args.message)
        elif args.command == "clear-emergency":
            result = _clear_emergency_patch(project)
        else:
            result = _promote(project, args.tag)
        print(result)
        return 0
    except (ReleaseError, ValueError, OSError) as exc:
        print("Mobile release stopped safely: " + str(exc), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
