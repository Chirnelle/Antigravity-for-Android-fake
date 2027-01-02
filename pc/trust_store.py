"""PC-side trust store + live Antigravity session/account detection.

Pure Python 3 standard library only. Persists trusted phone devices (hashed
device tokens) to JSON, written atomically with 0600 permissions on POSIX.
"""

from __future__ import annotations

import ctypes
import hashlib
import hmac
import json
import os
import re
import secrets
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import uuid
from pathlib import Path
from typing import Any

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

TEMP_TRUST_GRACE_SECONDS = 3 * 3600
TRUST_MODE_PERMANENT = "permanent"
TRUST_MODE_TEMPORARY = "temporary"
MAX_TRUSTED_DEVICES = 32
ACCOUNT_CACHE_TTL = 3.0

_AG_PROCESS_NAMES = {"antigravity", "antigravity-app", "agy", "antigravity-ide"}
_HASH_RE = re.compile(r"^[0-9a-f]{64}$")


# ---------------------------------------------------------------------------
# Email & hash helpers
# ---------------------------------------------------------------------------


def normalize_email(email: Any) -> str:
    """Strip + lower; return "" if invalid (no "@" or whitespace inside)."""
    value = str(email or "").strip().lower()
    if not value or "@" not in value:
        return ""
    if any(ch.isspace() for ch in value):
        return ""
    local, _, domain = value.partition("@")
    if not local or not domain:
        return ""
    return value


def email_hash(email: Any) -> str:
    norm = normalize_email(email)
    if not norm:
        return ""
    return hashlib.sha256(norm.encode("utf-8")).hexdigest()


def mask_email(email: Any) -> str:
    norm = normalize_email(email)
    if not norm:
        return ""
    local, domain = norm.split("@", 1)
    prefix = local[:1] if len(local) <= 2 else local[:2]
    return f"{prefix}***@{domain}"


def parse_account_hashes(raw: Any) -> set[str]:
    """Accept None, comma-separated str, or iterable of str -> set of hashes."""
    out: set[str] = set()
    if raw is None:
        return out
    if isinstance(raw, str):
        items: list[Any] = raw.split(",")
    else:
        try:
            items = list(raw)
        except TypeError:
            return out
    for item in items:
        if not isinstance(item, str):
            if item is None:
                continue
            item = str(item)
        candidate = item.strip().lower()
        if _HASH_RE.match(candidate):
            out.add(candidate)
    return out


# ---------------------------------------------------------------------------
# PC identity
# ---------------------------------------------------------------------------


def _atomic_write_text(path: Path, text: str, mode: int = 0o600) -> None:
    path = Path(path)
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
    except Exception:
        pass
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent)
    )
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(text)
        if os.name == "posix":
            try:
                os.chmod(tmp_name, mode)
            except Exception:
                pass
        os.replace(tmp_name, str(path))
    except Exception:
        try:
            os.unlink(tmp_name)
        except Exception:
            pass
        raise


def get_pc_device_id(script_dir: Path) -> str:
    """Stable PC identity: pbtxt installation_uuid, else pc-device-id.txt."""
    state_file = (
        Path.home() / ".gemini" / "antigravity" / "antigravity_state.pbtxt"
    )
    try:
        if state_file.is_file():
            text = state_file.read_text(encoding="utf-8", errors="ignore")
            match = re.search(r'installation_uuid\s*:\s*"([^"]+)"', text)
            if match:
                value = match.group(1).strip()
                if value:
                    return value
    except Exception:
        pass

    id_file = Path(script_dir) / "pc-device-id.txt"
    try:
        if id_file.is_file():
            value = id_file.read_text(encoding="utf-8", errors="ignore").strip()
            if value:
                return value
    except Exception:
        pass

    value = str(uuid.uuid4())
    try:
        _atomic_write_text(id_file, value)
    except Exception:
        pass
    return value


def get_computer_name(pc_device_id: str) -> str:
    env_name = os.environ.get("AG_COMPUTER_NAME", "").strip()
    if env_name:
        return env_name
    try:
        host = socket.gethostname().strip()
    except Exception:
        host = ""
    if host:
        return host
    return "Antigravity-PC"


def get_fingerprint(pc_device_id: str, master_token: str) -> str:
    digest = hashlib.sha256(
        f"ag-pc-fp:{pc_device_id}:{master_token}".encode("utf-8")
    ).hexdigest().upper()
    return f"{digest[:4]}-{digest[4:8]}"


# ---------------------------------------------------------------------------
# Live Antigravity session & active account detection
# ---------------------------------------------------------------------------


def _pid_alive(pid: int) -> bool:
    try:
        pid = int(pid)
    except Exception:
        return False
    if pid <= 0:
        return False
    if os.name == "nt":
        try:
            handle = ctypes.windll.kernel32.OpenProcess(0x1000, False, pid)
            if not handle:
                return False
            try:
                ctypes.windll.kernel32.CloseHandle(handle)
            except Exception:
                pass
            return True
        except Exception:
            return False
    try:
        os.kill(pid, 0)
        return True
    except PermissionError:
        return True
    except ProcessLookupError:
        return False
    except Exception:
        return False


def _mtime(path: Path) -> float:
    try:
        return path.stat().st_mtime
    except Exception:
        return 0.0


def _to_int(value: Any) -> int:
    try:
        return int(str(value).strip())
    except Exception:
        return 0


def _ag_dir() -> Path:
    return Path.home() / ".gemini" / "antigravity"


def _detect_linux_session() -> tuple[bool, str]:
    if not os.path.isdir("/proc"):
        return (False, "")
    best: tuple[int, int, str] | None = None
    try:
        names = os.listdir("/proc")
    except Exception:
        return (False, "")
    for name in names:
        if not name.isdigit():
            continue
        pid = int(name)
        try:
            comm = Path(f"/proc/{pid}/comm").read_text(
                encoding="utf-8", errors="ignore"
            ).strip().lower()
        except Exception:
            continue
        if not comm:
            continue
        matched = comm in _AG_PROCESS_NAMES
        if not matched and comm.startswith("language_server"):
            try:
                cmdline = Path(f"/proc/{pid}/cmdline").read_bytes().decode(
                    "utf-8", errors="ignore"
                ).lower()
            except Exception:
                cmdline = ""
            matched = "antigravity" in cmdline
        if not matched:
            continue
        try:
            stat_text = Path(f"/proc/{pid}/stat").read_text(
                encoding="utf-8", errors="ignore"
            )
        except Exception:
            continue
        idx = stat_text.rfind(")")
        if idx < 0:
            continue
        fields = stat_text[idx + 2 :].split()
        if len(fields) <= 19:
            continue
        starttime = _to_int(fields[19])
        key = (starttime, pid)
        if best is None or key < (best[0], best[1]):
            best = (starttime, pid, f"linux:{pid}:{starttime}")
    if best is not None:
        return (True, best[2])
    return (False, "")


def _detect_hub_session() -> tuple[bool, str]:
    hub_dir = _ag_dir() / "daemon"
    try:
        files = sorted(
            hub_dir.glob("hub_*.json"), key=_mtime, reverse=True
        )
    except Exception:
        return (False, "")
    for path in files:
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(data, dict):
            continue
        pid = _to_int(data.get("pid"))
        if pid and _pid_alive(pid):
            return (True, f"hub:{pid}")
    return (False, "")


def _detect_windows_session() -> tuple[bool, str]:
    if os.name != "nt":
        return (False, "")
    try:
        proc = subprocess.run(
            ["tasklist", "/FI", "IMAGENAME eq Antigravity.exe"],
            capture_output=True,
            text=True,
            timeout=2,
        )
        if "antigravity.exe" in (proc.stdout or "").lower():
            return (True, "win:antigravity")
    except Exception:
        pass
    return (False, "")


def detect_antigravity_session() -> tuple[bool, str]:
    """Return (running, session_id) for the local Antigravity session."""
    if sys.platform.startswith("linux"):
        try:
            found, sid = _detect_linux_session()
        except Exception:
            found, sid = (False, "")
        if found:
            return (True, sid)
    try:
        found, sid = _detect_hub_session()
    except Exception:
        found, sid = (False, "")
    if found:
        return (True, sid)
    try:
        return _detect_windows_session()
    except Exception:
        return (False, "")


def _extract_email_from_json(obj: Any) -> str:
    if not isinstance(obj, dict):
        return ""
    try:
        status = obj.get("userStatus")
        if isinstance(status, dict):
            candidate = normalize_email(status.get("email"))
            if candidate:
                return candidate
    except Exception:
        pass
    found: list[str] = []

    def _walk(node: Any) -> None:
        if found:
            return
        if isinstance(node, dict):
            for key, value in node.items():
                if found:
                    return
                if key == "email" and isinstance(value, str) and "@" in value:
                    candidate = normalize_email(value)
                    if candidate:
                        found.append(candidate)
                        return
                _walk(value)
        elif isinstance(node, list):
            for item in node:
                if found:
                    return
                _walk(item)

    try:
        _walk(obj)
    except Exception:
        return ""
    return found[0] if found else ""


def _query_language_server_email() -> str:
    hub_dir = _ag_dir() / "daemon"
    try:
        files = sorted(hub_dir.glob("hub_*.json"), key=_mtime, reverse=True)
    except Exception:
        return ""
    checked = 0
    for path in files:
        if checked >= 5:
            break
        try:
            hub = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(hub, dict):
            continue
        pid = _to_int(hub.get("pid"))
        if not pid or not _pid_alive(pid):
            continue
        checked += 1
        http_port = _to_int(hub.get("httpPort") or hub.get("http_port"))
        https_port = _to_int(hub.get("httpsPort") or hub.get("https_port"))
        csrf = str(hub.get("csrfToken") or hub.get("csrf_token") or "")
        headers = {
            "Content-Type": "application/json",
            "Connect-Protocol-Version": "1",
            "X-Codeium-Csrf-Token": csrf,
        }
        path_suffix = (
            "/exa.language_server_pb.LanguageServerService/GetUserStatus"
        )
        urls: list[str] = []
        if http_port:
            urls.append(f"http://127.0.0.1:{http_port}{path_suffix}")
        if https_port:
            urls.append(f"https://127.0.0.1:{https_port}{path_suffix}")
        for url in urls:
            try:
                request = urllib.request.Request(
                    url, data=b"{}", headers=headers, method="POST"
                )
                context = None
                if url.startswith("https"):
                    context = ssl._create_unverified_context()
                with urllib.request.urlopen(
                    request, timeout=1.0, context=context
                ) as response:
                    raw = response.read().decode("utf-8", errors="ignore")
                payload = json.loads(raw)
                email = _extract_email_from_json(payload)
                if email:
                    return email
            except Exception:
                continue
    return ""


def _read_app_storage_email() -> str:
    candidates: list[Path] = []
    if os.name == "nt":
        appdata = os.environ.get("APPDATA", "").strip()
        if appdata:
            candidates.append(Path(appdata) / "Antigravity" / "app_storage.json")
    if sys.platform == "darwin":
        candidates.append(
            Path.home()
            / "Library"
            / "Application Support"
            / "Antigravity"
            / "app_storage.json"
        )
    xdg = os.environ.get("XDG_CONFIG_HOME", "").strip()
    if xdg:
        candidates.append(Path(xdg) / "Antigravity" / "app_storage.json")
    candidates.append(
        Path.home() / ".config" / "Antigravity" / "app_storage.json"
    )
    for path in candidates:
        try:
            if not path.is_file():
                continue
            data = json.loads(path.read_text(encoding="utf-8", errors="ignore"))
        except Exception:
            continue
        if not isinstance(data, dict):
            continue
        value = data.get("agy.onboarding.lastLoginUsername")
        if value is None:
            nested = data.get("agy")
            if isinstance(nested, dict):
                onboarding = nested.get("onboarding")
                if isinstance(onboarding, dict):
                    value = onboarding.get("lastLoginUsername")
        candidate = normalize_email(value)
        if candidate:
            return candidate
    return ""


_ACCOUNT_CACHE_LOCK = threading.Lock()
_ACCOUNT_CACHE: dict[str, Any] = {"ts": 0.0, "value": None}


def read_pc_active_account(
    force: bool = False,
    ag_running_override: bool | None = None,
    session_id_override: str | None = None,
) -> dict:
    """Detect whether Antigravity is running and which account is signed in."""
    use_cache = (
        not force
        and ag_running_override is None
        and session_id_override is None
    )
    if use_cache:
        with _ACCOUNT_CACHE_LOCK:
            cached = _ACCOUNT_CACHE.get("value")
            if (
                cached is not None
                and (time.time() - float(_ACCOUNT_CACHE.get("ts") or 0.0))
                < ACCOUNT_CACHE_TTL
            ):
                return dict(cached)

    if ag_running_override is None:
        try:
            ag_running, session_id = detect_antigravity_session()
        except Exception:
            ag_running, session_id = (False, "")
    else:
        ag_running = bool(ag_running_override)
        session_id = session_id_override or ""
    if session_id_override is not None:
        session_id = session_id_override

    if not ag_running:
        result = {
            "ag_running": False,
            "signed_in": False,
            "email_hash": "",
            "email_hint": "",
            "source": "closed",
            "ag_session_id": "",
        }
    else:
        email = ""
        source = "signed_out"
        try:
            email = _query_language_server_email()
        except Exception:
            email = ""
        if email:
            source = "language_server"
        else:
            try:
                email = _read_app_storage_email()
            except Exception:
                email = ""
            if email:
                source = "app_storage"
        result = {
            "ag_running": True,
            "signed_in": bool(email),
            "email_hash": email_hash(email),
            "email_hint": mask_email(email),
            "source": source if email else "signed_out",
            "ag_session_id": session_id,
        }

    if use_cache:
        with _ACCOUNT_CACHE_LOCK:
            _ACCOUNT_CACHE["ts"] = time.time()
            _ACCOUNT_CACHE["value"] = dict(result)
    return result


# ---------------------------------------------------------------------------
# Trusted device store
# ---------------------------------------------------------------------------


class TrustedDeviceStore:
    """Thread-safe JSON-backed store of trusted phone devices."""

    def __init__(self, store_path: Path):
        self.store_path = Path(store_path)
        self._lock = threading.Lock()
        self._devices: list[dict[str, Any]] = self._load()

    # -- persistence --------------------------------------------------------

    def _load(self) -> list[dict[str, Any]]:
        try:
            if not self.store_path.is_file():
                return []
            parsed = json.loads(
                self.store_path.read_text(encoding="utf-8", errors="ignore")
            )
        except Exception:
            return []
        if not isinstance(parsed, dict):
            return []
        raw = parsed.get("devices")
        if not isinstance(raw, list):
            return []
        out: list[dict[str, Any]] = []
        for item in raw:
            if isinstance(item, dict):
                entry = dict(item)
                hashes = parse_account_hashes(entry.get("account_hashes"))
                entry["account_hashes"] = sorted(hashes)
                out.append(entry)
        return out

    def _save_locked(self) -> None:
        payload = {"devices": self._devices}
        text = json.dumps(payload, ensure_ascii=False, indent=2)
        try:
            _atomic_write_text(self.store_path, text, mode=0o600)
        except Exception:
            pass

    # -- expiry -------------------------------------------------------------

    @staticmethod
    def is_entry_expired(
        entry: dict,
        now: float,
        ag_running: bool,
        current_ag_session_id: str = "",
    ) -> bool:
        if entry.get("trust_mode") != TRUST_MODE_TEMPORARY:
            return False
        if entry.get("expired_after_3h_close"):
            return True
        try:
            trusted_at = float(entry.get("trusted_at") or 0.0)
        except Exception:
            trusted_at = 0.0
        elapsed = float(now) - trusted_at
        if elapsed < TEMP_TRUST_GRACE_SECONDS:
            return False
        if not ag_running:
            return True
        saved_sid = str(entry.get("ag_session_id") or "")
        if (
            saved_sid
            and current_ag_session_id
            and str(current_ag_session_id) != saved_sid
        ):
            return True
        return False

    def sweep_expired(
        self,
        now: float | None = None,
        ag_running: bool = True,
        current_ag_session_id: str = "",
    ) -> list[str]:
        ts = float(now) if now is not None else time.time()
        newly_expired: list[str] = []
        with self._lock:
            mutated = False
            for entry in self._devices:
                if entry.get("trust_mode") != TRUST_MODE_TEMPORARY:
                    continue
                already = bool(entry.get("expired_after_3h_close"))
                if not already:
                    try:
                        trusted_at = float(entry.get("trusted_at") or 0.0)
                    except Exception:
                        trusted_at = 0.0
                    if (
                        (ts - trusted_at) < TEMP_TRUST_GRACE_SECONDS
                        and ag_running
                        and current_ag_session_id
                    ):
                        if entry.get("ag_session_id") != current_ag_session_id:
                            entry["ag_session_id"] = current_ag_session_id
                            mutated = True
                if self.is_entry_expired(
                    entry, ts, ag_running, current_ag_session_id
                ):
                    if not already:
                        entry["expired_after_3h_close"] = True
                        mutated = True
                        did = str(entry.get("device_id") or "")
                        if did:
                            newly_expired.append(did)
            if mutated:
                self._save_locked()
        return newly_expired

    # -- registration / auth ------------------------------------------------

    def register_device(
        self,
        device_id: str,
        device_name: str,
        trust_mode: str,
        account_hashes: set[str],
        ag_session_id: str = "",
        now: float | None = None,
    ) -> dict:
        ts = float(now) if now is not None else time.time()
        mode = (
            TRUST_MODE_TEMPORARY
            if str(trust_mode).lower() == "temporary"
            else TRUST_MODE_PERMANENT
        )
        clean_id = str(device_id or "").strip()
        if not clean_id:
            clean_id = f"phone-{secrets.token_hex(4)}"
        device_token = secrets.token_urlsafe(32)
        token_hash = hashlib.sha256(device_token.encode("utf-8")).hexdigest()
        hashes = sorted(parse_account_hashes(account_hashes))
        name = re.sub(r"\s+", " ", str(device_name or "")).strip()

        with self._lock:
            existing = next(
                (e for e in self._devices if e.get("device_id") == clean_id),
                None,
            )
            kept_fcm = ""
            if existing is not None:
                kept_fcm = str(existing.get("fcm_token") or "")
                self._devices = [
                    e for e in self._devices if e.get("device_id") != clean_id
                ]
            entry: dict[str, Any] = {
                "device_id": clean_id,
                "device_name": name or clean_id[:32],
                "trust_mode": mode,
                "token_hash": token_hash,
                "account_hashes": hashes,
                "trusted_at": ts,
                "last_seen": ts,
                "ag_session_id": str(ag_session_id or ""),
                "expired_after_3h_close": False,
            }
            if kept_fcm:
                entry["fcm_token"] = kept_fcm
            self._devices.append(entry)
            while len(self._devices) > MAX_TRUSTED_DEVICES:
                oldest = min(
                    self._devices,
                    key=lambda e: float(e.get("last_seen") or 0.0),
                )
                self._devices = [
                    e for e in self._devices if e is not oldest
                ]
            self._save_locked()

        return {
            "device_token": device_token,
            "device_id": clean_id,
            "trust_mode": mode,
            "trusted_at": int(ts),
            "grace_seconds": (
                TEMP_TRUST_GRACE_SECONDS
                if mode == TRUST_MODE_TEMPORARY
                else 0
            ),
        }

    def authenticate(
        self,
        token: str,
        ag_running: bool,
        current_ag_session_id: str = "",
        now: float | None = None,
    ) -> tuple[str, dict | None]:
        ts = float(now) if now is not None else time.time()
        tok = str(token or "").strip()
        if not tok:
            return ("unauthorized", None)
        digest = hashlib.sha256(tok.encode("utf-8")).hexdigest()
        with self._lock:
            entry = None
            for candidate in self._devices:
                stored = str(candidate.get("token_hash") or "")
                if stored and hmac.compare_digest(stored, digest):
                    entry = candidate
                    break
            if entry is None:
                return ("unauthorized", None)
            if self.is_entry_expired(
                entry, ts, ag_running, current_ag_session_id
            ):
                if not entry.get("expired_after_3h_close"):
                    entry["expired_after_3h_close"] = True
                    self._save_locked()
                return ("trust_expired", None)
            entry["last_seen"] = ts
            if (
                entry.get("trust_mode") == TRUST_MODE_TEMPORARY
                and ag_running
                and current_ag_session_id
            ):
                try:
                    trusted_at = float(entry.get("trusted_at") or 0.0)
                except Exception:
                    trusted_at = 0.0
                if (ts - trusted_at) < TEMP_TRUST_GRACE_SECONDS:
                    if entry.get("ag_session_id") != current_ag_session_id:
                        entry["ag_session_id"] = current_ag_session_id
            self._save_locked()
            return ("ok", dict(entry))

    # -- housekeeping -------------------------------------------------------

    def update_device_accounts(
        self,
        device_id: str,
        account_hashes: set[str] | None = None,
        fcm_token: str | None = None,
    ) -> None:
        did = str(device_id or "").strip()
        if not did:
            return
        with self._lock:
            changed = False
            for entry in self._devices:
                if entry.get("device_id") != did:
                    continue
                if account_hashes is not None:
                    entry["account_hashes"] = sorted(
                        parse_account_hashes(account_hashes)
                    )
                    changed = True
                if fcm_token is not None:
                    value = str(fcm_token or "").strip()
                    if value:
                        entry["fcm_token"] = value
                    else:
                        entry.pop("fcm_token", None)
                    changed = True
                break
            if changed:
                self._save_locked()

    def revoke_device(
        self, device_id: str = "", token: str = ""
    ) -> dict | None:
        did = str(device_id or "").strip()
        tok = str(token or "").strip()
        digest = (
            hashlib.sha256(tok.encode("utf-8")).hexdigest() if tok else ""
        )
        with self._lock:
            removed: dict[str, Any] | None = None
            kept: list[dict[str, Any]] = []
            for entry in self._devices:
                if removed is None:
                    if did and entry.get("device_id") == did:
                        removed = dict(entry)
                        continue
                    if digest:
                        stored = str(entry.get("token_hash") or "")
                        if stored and hmac.compare_digest(stored, digest):
                            removed = dict(entry)
                            continue
                kept.append(entry)
            if removed is not None:
                self._devices = kept
                self._save_locked()
            return removed

    def list_devices(self) -> list[dict]:
        with self._lock:
            out = [
                {k: v for k, v in entry.items() if k != "token_hash"}
                for entry in self._devices
            ]
        out.sort(
            key=lambda e: float(e.get("last_seen") or 0.0), reverse=True
        )
        return out

    def is_fcm_token_allowed(
        self,
        fcm_token: str,
        active_email_hash: str,
        ag_running: bool,
        current_ag_session_id: str = "",
        now: float | None = None,
    ) -> bool:
        if not ag_running:
            return False
        target_hash = str(active_email_hash or "").strip().lower()
        if not target_hash:
            return False
        fcm = str(fcm_token or "").strip()
        if not fcm:
            return False
        ts = float(now) if now is not None else time.time()
        with self._lock:
            for entry in self._devices:
                if str(entry.get("fcm_token") or "").strip() != fcm:
                    continue
                hashes = parse_account_hashes(entry.get("account_hashes"))
                if target_hash not in hashes:
                    continue
                if self.is_entry_expired(
                    entry, ts, ag_running, current_ag_session_id
                ):
                    continue
                return True
        return False


