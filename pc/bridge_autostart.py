#!/usr/bin/env python3
"""Auto-start watcher for Antigravity PC Bridge with Cloudflare + Cloud Run dual insurance.

Lifecycle is managed in real time by the bundled Antigravity plugin MCP server:
- starts when Antigravity opens and restarts if the watcher crashes;
- exits cleanly when Antigravity closes (or when its MCP owner PID disappears).

Monitors whether Antigravity is running AND logged in on Windows or Linux:
- Strictly gated on Antigravity login state (never retries tunnels when not logged in).
- Primary traffic path: Cloudflare Tunnel (`cloudflared`) for unlimited free data transfer.
- Dual-insurance URL delivery: whenever Antigravity starts/recovers with a verified Cloudflare
  URL, publishes it simultaneously via BOTH FCM push AND a lightweight (~50ms, no persistent WS)
  Cloud Run `POST /_relay/endpoint` directory update.
- Seamless fallback: if Cloudflare fails to connect or drops while Antigravity is logged in,
  temporarily starts `pc/relay_client.py` (Cloud Run WebSocket tunnel) to keep communication
  uninterrupted while retrying Cloudflare in the background with exponential backoff. Once
  Cloudflare recovers and passes health check, dual-delivers the new Cloudflare URL, waits a
  short handoff grace period, and closes the Cloud Run WebSocket so Cloud Run scales back to 0.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
BRIDGE_SCRIPT = SCRIPT_DIR / "bridge_server.py"
RELAY_SCRIPT = SCRIPT_DIR / "relay_client.py"
TOKEN_FILE = SCRIPT_DIR / "bridge-token.txt"
TUNNEL_URL_FILE = SCRIPT_DIR / "bridge-tunnel-url.txt"
TUNNEL_STATUS_FILE = SCRIPT_DIR / "bridge-tunnel-status.json"
PUBLIC_URL_FILE = SCRIPT_DIR / "bridge-public-url.txt"
CF_TOKEN_FILE = SCRIPT_DIR / "cloudflared-token.txt"
RELAY_URL_FILE = SCRIPT_DIR / "relay-url.txt"
RELAY_TOKEN_FILE = SCRIPT_DIR / "relay-token.txt"
BOOTSTRAP_KEY_FILE = SCRIPT_DIR / "bootstrap-key.txt"
PORT_FILE = SCRIPT_DIR / "bridge-port.txt"
PID_FILE = SCRIPT_DIR / "bridge-autostart.pid"
RECONNECT_FLAG_FILE = SCRIPT_DIR / "bridge-reconnect.request"
RECONNECT_UDP_PORT = 45878
POLL_SECONDS = 1.5
BRIDGE_PORT = 19876
BRIDGE_BACKUP_PORT = 19877
CF_STARTUP_GRACE_SECONDS = 12.0
CF_HEALTH_CHECK_INTERVAL = 30.0
CF_RETRY_MIN_SECONDS = 15.0
CF_RETRY_MAX_SECONDS = 300.0
RELAY_HANDOFF_GRACE_SECONDS = 15.0
RELAY_IDLE_TIMEOUT_SECONDS = 90
RELAY_IDLE_COOLDOWN_SECONDS = 300.0
FIRESTORE_POLL_INTERVAL_SECONDS = 45.0

_login_cache_lock = threading.Lock()
_login_cache: dict[str, object] = {"at": 0.0, "value": False}
_wake_event = threading.Event()
_sig_reconnect_pending = False
_shutdown_requested = False
OWNER_PID = os.environ.get("AG_BRIDGE_OWNER_PID", "").strip()


def _scripts_mtime() -> float:
    mt = 0.0
    for name in ("bridge_server.py", "automations_store.py", "overview_store.py", "plugins_store.py"):
        p = SCRIPT_DIR / name
        try:
            if p.is_file():
                mt = max(mt, p.stat().st_mtime)
        except Exception:
            pass
    return mt


def _process_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    if sys.platform == "win32":
        try:
            import ctypes
            from ctypes import wintypes

            kernel32 = ctypes.windll.kernel32
            handle = kernel32.OpenProcess(0x1000 | 0x00100000, False, int(pid))
            if not handle:
                return False
            try:
                code = wintypes.DWORD()
                if not kernel32.GetExitCodeProcess(handle, ctypes.byref(code)):
                    return False
                return code.value == 259
            finally:
                kernel32.CloseHandle(handle)
        except Exception:
            return False
    try:
        os.kill(pid, 0)
    except Exception:
        return False
    try:
        stat_path = Path(f"/proc/{pid}/stat")
        if stat_path.is_file():
            rest = stat_path.read_text(encoding="utf-8", errors="ignore").rsplit(")", 1)[-1].strip()
            if rest.startswith("Z"):
                return False
    except Exception:
        pass
    return True


def _owner_alive() -> bool:
    if not OWNER_PID.isdigit():
        return True
    pid = int(OWNER_PID)
    if pid <= 0:
        return True
    if not _process_alive(pid):
        return False
    if sys.platform != "win32":
        try:
            cmd_path = Path(f"/proc/{pid}/cmdline")
            if cmd_path.is_file():
                raw = cmd_path.read_bytes().replace(b"\x00", b" ").decode("utf-8", errors="ignore")
                if "remote_bridge_mcp" not in raw:
                    return False
        except Exception:
            pass
    return True


def _is_port_free(port: int) -> bool:
    import socket
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("0.0.0.0", port))
            return True
        except OSError:
            return False


def _select_bridge_port(primary: int, backup: int, token: str) -> int:
    """Pick primary port if free (or already our healthy bridge), else backup, else next free port."""
    candidates = [primary, backup] + [p for p in range(backup + 1, backup + 10) if p not in (primary, backup)]
    for p in candidates:
        if _bridge_http_healthy(p, token) or _is_port_free(p):
            try:
                PORT_FILE.write_text(f"{p}\n", encoding="utf-8")
            except Exception:
                pass
            return p
    return primary


def _read_active_port(default: int = BRIDGE_PORT) -> int:
    try:
        if PORT_FILE.is_file():
            val = int(PORT_FILE.read_text(encoding="utf-8", errors="ignore").strip())
            if 1024 <= val <= 65535:
                return val
    except Exception:
        pass
    return default


def _bridge_http_healthy(port: int, token: str) -> bool:
    import urllib.request
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/health",
        headers={"X-Bridge-Token": token},
        method="GET",
    )
    try:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(req, timeout=2.0) as resp:
            return 200 <= resp.status < 300
    except Exception:
        return False
TRY_CF_RE = re.compile(r"https://[a-z0-9-]+\.trycloudflare\.com", re.IGNORECASE)


def ensure_token() -> str:
    if TOKEN_FILE.is_file():
        existing = TOKEN_FILE.read_text(encoding="utf-8", errors="ignore").strip()
        if len(existing) >= 24:
            return existing
    token = secrets.token_hex(32)
    TOKEN_FILE.write_text(token + "\n", encoding="utf-8")
    return token


AG_LINUX_PROC_NAMES = ("antigravity-app", "antigravity", "agy")


def _linux_antigravity_instance_id() -> str:
    """Detect the main Linux Antigravity process via /proc: min_pid:starttime_ticks."""
    proc = Path("/proc")
    try:
        pids = [int(p.name) for p in proc.iterdir() if p.name.isdigit()]
    except Exception:
        return ""
    main_pids: list[int] = []
    all_pids: list[int] = []
    for pid in pids:
        try:
            comm = (proc / str(pid) / "comm").read_text(
                encoding="utf-8", errors="ignore"
            ).strip().lower()
            raw_cmdline = (proc / str(pid) / "cmdline").read_bytes()
            argv0 = raw_cmdline.split(b"\0", 1)[0].decode("utf-8", errors="ignore") if raw_cmdline else ""
            argv0_base = Path(argv0).name.lower() if argv0 else ""
            cmdline = raw_cmdline.replace(b"\0", b" ").decode("utf-8", errors="ignore")
            if not any(name in comm or name in argv0_base for name in AG_LINUX_PROC_NAMES):
                continue
            all_pids.append(pid)
            if "--type=" not in cmdline:
                main_pids.append(pid)
        except Exception:
            continue
    chosen = main_pids or all_pids
    if not chosen:
        return ""
    min_pid = min(chosen)
    try:
        stat = (proc / str(min_pid) / "stat").read_text(encoding="utf-8", errors="ignore")
        fields = stat.rsplit(")", 1)[1].split()
        # Fields after comm start at field 3 (state); field 22 (starttime) is index 19.
        start_ticks = fields[19]
        if start_ticks.isdigit():
            return f"{min_pid}:{start_ticks}"
    except Exception:
        pass
    return f"pid:{min_pid}"


def _antigravity_instance_id() -> str:
    """Return a stable identity for the current Antigravity process: min PID + start ticks."""
    if sys.platform.startswith("linux"):
        return _linux_antigravity_instance_id()
    if sys.platform != "win32":
        try:
            out = subprocess.check_output(
                ["pgrep", "-f", "antigravity-app|antigravity|agy"],
                text=True,
                errors="ignore",
                timeout=3,
                stderr=subprocess.DEVNULL,
            )
            pids = [int(x) for x in out.split() if x.isdigit()]
            if pids:
                return f"pid:{min(pids)}"
            return ""
        except Exception:
            return "non-win32"
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        ps_cmd = (
            "Get-Process -Name Antigravity -ErrorAction SilentlyContinue | "
            "Sort-Object Id | Select-Object -First 1 | "
            "ForEach-Object { '{0}:{1}' -f $_.Id, $_.StartTime.ToUniversalTime().Ticks }"
        )
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", ps_cmd],
            creationflags=flags,
            text=True,
            errors="ignore",
            timeout=5,
            stderr=subprocess.DEVNULL,
        ).strip().splitlines()
        if out:
            ident = out[0].strip()
            parts = ident.split(":")
            if len(parts) == 2 and parts[0].isdigit() and parts[1].isdigit() and parts[0] != "0":
                return ident
    except Exception:
        pass
    try:
        out = subprocess.check_output(
            ["tasklist", "/FO", "CSV", "/NH"],
            creationflags=flags,
            text=True,
            errors="ignore",
            timeout=5,
        )
        pids = []
        for line in out.splitlines():
            parts = line.split(",")
            if not parts:
                continue
            name = parts[0].strip().strip('"').lower()
            if name in ("antigravity.exe", "antigravity") and len(parts) >= 2:
                pid = parts[1].strip().strip('"')
                if pid.isdigit():
                    pids.append(int(pid))
        if pids:
            return f"pid:{min(pids)}"
    except Exception:
        pass
    return ""


def is_antigravity_running() -> bool:
    return bool(_antigravity_instance_id())


def is_antigravity_logged_in(force: bool = False) -> bool:
    """Verify Antigravity is both running AND logged into an account on this PC.

    Uses the local Antigravity language_server `GetUserStatus` RPC (Linux & Windows)
    so we never keep retrying tunnels when Antigravity is on the sign-in screen or closed.
    """
    if not is_antigravity_running():
        with _login_cache_lock:
            _login_cache["at"] = time.monotonic()
            _login_cache["value"] = False
        return False

    now = time.monotonic()
    with _login_cache_lock:
        if not force and now - float(_login_cache.get("at") or 0.0) < 5.0:
            return bool(_login_cache.get("value"))

    logged_in = False
    try:
        if str(SCRIPT_DIR) not in sys.path:
            sys.path.insert(0, str(SCRIPT_DIR))
        import plugins_store
        resp = plugins_store._call_ls_rpc("GetUserStatus", {})
        if isinstance(resp, dict):
            us = resp.get("userStatus") if isinstance(resp.get("userStatus"), dict) else resp
            if isinstance(us, dict) and (str(us.get("email") or "").strip() or str(us.get("name") or "").strip()):
                logged_in = True
    except Exception:
        logged_in = False

    with _login_cache_lock:
        _login_cache["at"] = now
        _login_cache["value"] = logged_in
    return logged_in


def _find_python_console() -> str:
    exe = Path(sys.executable)
    py = exe.with_name("python.exe")
    return str(py) if py.is_file() else str(exe)


def _find_pythonw() -> str:
    exe = Path(sys.executable)
    pw = exe.with_name("pythonw.exe")
    return str(pw) if pw.is_file() else str(exe)


def _find_cloudflared() -> str:
    found = shutil.which("cloudflared")
    if found:
        return found
    candidates = [
        Path(r"C:\Program Files (x86)\cloudflared\cloudflared.exe"),
        Path(r"C:\Program Files\cloudflared\cloudflared.exe"),
    ]
    local_appdata = os.environ.get("LOCALAPPDATA", "").strip()
    if local_appdata:
        candidates.append(Path(local_appdata) / "cloudflared" / "cloudflared.exe")
    if os.name == "posix":
        candidates.extend([
            Path.home() / ".local" / "bin" / "cloudflared",
            Path("/usr/local/bin/cloudflared"),
            Path("/usr/bin/cloudflared"),
            Path("/opt/cloudflared/cloudflared"),
        ])
    for c in candidates:
        if c.is_file():
            return str(c)
    return ""


def _terminate_proc(proc: subprocess.Popen | None) -> None:
    if proc is None or proc.poll() is not None:
        return
    try:
        proc.terminate()
        proc.wait(timeout=5)
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass


def _is_private_reconnect_ip(ip_str: str) -> bool:
    try:
        ip = ipaddress.ip_address(ip_str)
        return ip.is_private or ip.is_loopback or (
            isinstance(ip, ipaddress.IPv4Address) and ip in ipaddress.ip_network("100.64.0.0/10")
        )
    except Exception:
        return False


def _request_reconnect(reason: str = "") -> None:
    try:
        RECONNECT_FLAG_FILE.write_text(f"{int(time.time())}:{reason}\n", encoding="utf-8")
    except Exception:
        pass
    _wake_event.set()


def _consume_reconnect_request() -> bool:
    global _sig_reconnect_pending
    pending = _sig_reconnect_pending
    _sig_reconnect_pending = False
    try:
        if RECONNECT_FLAG_FILE.exists():
            RECONNECT_FLAG_FILE.unlink(missing_ok=True)
            pending = True
    except Exception:
        pass
    return pending


def _start_reconnect_udp_listener(token_getter) -> None:
    import socket

    def _loop() -> None:
        sock = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.settimeout(1.0)
            sock.bind(("0.0.0.0", RECONNECT_UDP_PORT))
        except Exception:
            if sock:
                try:
                    sock.close()
                except Exception:
                    pass
            return
        while True:
            try:
                data, addr = sock.recvfrom(512)
            except socket.timeout:
                continue
            except Exception:
                time.sleep(0.5)
                continue
            try:
                peer_ip = addr[0]
                if not _is_private_reconnect_ip(peer_ip):
                    continue
                msg = data.decode("utf-8", errors="ignore").strip()
                parts = msg.split()
                if len(parts) != 3 or parts[0] != "AG_BRIDGE_RECONNECT":
                    continue
                ts_raw, mac = parts[1], parts[2].lower()
                ts_val = int(ts_raw)
                now_ms = int(time.time() * 1000)
                if abs(now_ms - ts_val) > 120_000:
                    continue
                token = (token_getter() or "").strip()
                if not token:
                    continue
                expected = hmac.new(
                    token.encode("utf-8"),
                    f"ag-bridge-reconnect:{ts_val}".encode("utf-8"),
                    "sha256",
                ).hexdigest()
                if not hmac.compare_digest(mac, expected):
                    continue
                _request_reconnect("udp")
                try:
                    sock.sendto(b"AG_BRIDGE_RECONNECT_ACK", addr)
                except Exception:
                    pass
            except Exception:
                continue

    threading.Thread(target=_loop, name="bridge-reconnect-udp", daemon=True).start()


def _wait_tunnel_ready(url: str, timeout: float = 18) -> bool:
    """Poll /health until the quick tunnel answers (any HTTP response counts as ready)."""
    import urllib.request

    health = url.rstrip("/") + "/health"
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(urllib.request.Request(health), timeout=3) as resp:
                resp.read(1)
            return True
        except Exception as exc:
            if getattr(exc, "code", None) is not None:
                return True
            time.sleep(0.8)
    return False


def _probe_public_url_healthy(url: str, token: str, timeout: float = 5.0) -> bool:
    import urllib.request
    if not url or not url.startswith("https://"):
        return False
    req = urllib.request.Request(
        url.rstrip("/") + "/health",
        headers={"X-Bridge-Token": token},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return 200 <= resp.status < 300
    except Exception:
        return False


def _read_relay_token() -> str:
    env_tok = os.environ.get("AG_RELAY_TOKEN", "").strip()
    if env_tok:
        return env_tok
    if RELAY_TOKEN_FILE.is_file():
        tok = RELAY_TOKEN_FILE.read_text(encoding="utf-8", errors="ignore").strip()
        if tok:
            return tok
    return ensure_token()


def _publish_relay_endpoint(
    relay_url: str,
    cf_url: str,
    cf_healthy: bool,
    fallback_active: bool,
    ts: int | None = None,
) -> bool:
    """One-shot short HTTP POST to Cloud Run /_relay/endpoint (no persistent WebSocket)."""
    import json
    import socket
    import urllib.request

    if not relay_url or not relay_url.startswith(("https://", "http://")):
        return False
    token = _read_relay_token()
    if not token:
        return False
    payload = json.dumps({
        "cf_url": cf_url.rstrip("/") if cf_url else "",
        "cf_healthy": bool(cf_healthy and cf_url),
        "fallback_active": bool(fallback_active),
        "pc_host": socket.gethostname(),
        "updated_at": int(ts if ts is not None else time.time()),
    }, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        relay_url.rstrip("/") + "/_relay/endpoint",
        data=payload,
        headers={
            "Content-Type": "application/json",
            "X-Relay-Token": token,
        },
        method="POST",
    )
    for _ in range(2):
        try:
            with urllib.request.urlopen(req, timeout=8.0) as resp:
                if 200 <= resp.status < 300:
                    return True
        except Exception:
            time.sleep(0.6)
    return False


def _write_tunnel_status(
    status: str,
    tunnel_url: str,
    *,
    cf_healthy: bool | None = None,
    fallback_active: bool | None = None,
    relay_url: str = "",
) -> None:
    import json

    payload: dict[str, object] = {
        "status": status,
        "tunnel_url": tunnel_url,
        "updated_at": int(time.time()),
        "event": "bridge_url_update",
    }
    if cf_healthy is not None:
        payload["cf_healthy"] = bool(cf_healthy)
    if fallback_active is not None:
        payload["fallback_active"] = bool(fallback_active)
    if relay_url:
        payload["relay_url"] = relay_url
    tmp = TUNNEL_STATUS_FILE.with_suffix(".json.tmp")
    try:
        tmp.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        os.replace(tmp, TUNNEL_STATUS_FILE)
    except Exception:
        pass


def _push_tunnel_url_via_fcm(
    tunnel_url: str,
    *,
    relay_url: str = "",
    fallback_active: bool = False,
    ts: int | None = None,
) -> None:
    """Push the active bridge URL directly to each QR-paired device's FCM token."""
    def _worker() -> None:
        try:
            if str(SCRIPT_DIR) not in sys.path:
                sys.path.insert(0, str(SCRIPT_DIR))
            import socket
            import fcm_push

            devices = fcm_push.load_registry()
            tokens = [str(d.get("token", "")).strip() for d in devices if d.get("token")]
            if not tokens:
                legacy = fcm_push.legacy_device_token_path()
                if legacy.is_file():
                    t = legacy.read_text(encoding="utf-8", errors="ignore").strip()
                    if t:
                        tokens = [t]
            if not tokens:
                _write_tunnel_status(
                    "PENDING_NO_DEVICE",
                    tunnel_url,
                    cf_healthy=not fallback_active,
                    fallback_active=fallback_active,
                    relay_url=relay_url,
                )
                return
            host = socket.gethostname()
            ts_str = str(int(ts if ts is not None else time.time()))
            sent = 0
            extra: dict[str, str] = {
                "bridge_url": tunnel_url,
                "pc_host": host,
                "ts": ts_str,
                "fallback_active": "1" if fallback_active else "0",
            }
            if relay_url:
                extra["relay_url"] = relay_url
            for tok in tokens:
                try:
                    fcm_push.push(
                        title="Antigravity Bridge",
                        body="",
                        using_pc=True,
                        event_type="bridge_url_update",
                        extra_data=extra,
                        device_token=tok,
                    )
                    sent += 1
                except Exception:
                    pass
            _write_tunnel_status(
                "SENT" if sent else "FAILED",
                tunnel_url,
                cf_healthy=not fallback_active,
                fallback_active=fallback_active,
                relay_url=relay_url,
            )
        except Exception:
            _write_tunnel_status(
                "FAILED",
                tunnel_url,
                cf_healthy=not fallback_active,
                fallback_active=fallback_active,
                relay_url=relay_url,
            )

    threading.Thread(target=_worker, name="fcm-tunnel-sync", daemon=True).start()


_fs_token_cache: dict[str, object] = {"token": "", "exp": 0.0, "project_id": ""}


def _read_bootstrap_key() -> str:
    env_k = os.environ.get("AG_BOOTSTRAP_KEY", "").strip()
    if env_k:
        return env_k
    if BOOTSTRAP_KEY_FILE.is_file():
        k = BOOTSTRAP_KEY_FILE.read_text(encoding="utf-8", errors="ignore").strip()
        if k:
            return k
    return _read_relay_token() or ensure_token()


def _encrypt_bootstrap_envelope(key_str: str, payload: dict) -> dict | None:
    if not key_str:
        return None
    aes_key = hashlib.sha256(("ag-bootstrap-v1:" + key_str).encode("utf-8")).digest()
    iv = os.urandom(12)
    aad = b"ag-bootstrap-v1"
    plaintext = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    ct: bytes | None = None
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM  # type: ignore

        ct = AESGCM(aes_key).encrypt(iv, plaintext, aad)
    except Exception:
        try:
            from Crypto.Cipher import AES  # type: ignore

            cipher = AES.new(aes_key, AES.MODE_GCM, nonce=iv)
            cipher.update(aad)
            c, tag = cipher.encrypt_and_digest(plaintext)
            ct = c + tag
        except Exception:
            return None
    return {
        "v": 1,
        "iv": base64.b64encode(iv).decode("ascii"),
        "ct": base64.b64encode(ct).decode("ascii"),
        "updated_at": int(time.time()),
    }


def _publish_bootstrap_envelope(relay_url: str, cf_url: str = "", lan_url: str = "") -> bool:
    """Uploads an AES-256-GCM encrypted pairing envelope to Cloud Run POST /_relay/bootstrap."""
    import urllib.request

    if not relay_url or not relay_url.startswith(("https://", "http://")):
        return False
    relay_tok = _read_relay_token()
    boot_key = _read_bootstrap_key()
    if not relay_tok or not boot_key:
        return False
    fcm_cfg = None
    fcm_cfg_file = SCRIPT_DIR / "fcm-client-config.json"
    if fcm_cfg_file.is_file():
        try:
            fcm_cfg = json.loads(fcm_cfg_file.read_text(encoding="utf-8", errors="ignore"))
        except Exception:
            fcm_cfg = None
    payload = {
        "bridge_token": ensure_token(),
        "cf_url": cf_url.rstrip("/") if cf_url else "",
        "lan_url": lan_url.rstrip("/") if lan_url else "",
        "relay_url": relay_url.rstrip("/"),
        "fcm_client_config": fcm_cfg,
    }
    envelope = _encrypt_bootstrap_envelope(boot_key, payload)
    if envelope is None:
        return False
    req = urllib.request.Request(
        relay_url.rstrip("/") + "/_relay/bootstrap",
        data=json.dumps(envelope, ensure_ascii=False).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "X-Relay-Token": relay_tok,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            return 200 <= resp.status < 300
    except Exception:
        return False


def _get_firestore_access_token() -> tuple[str, str]:
    """Mint a cached Google OAuth token (datastore scope) from pc/fcm-service-account.json."""
    now = time.time()
    if _fs_token_cache["token"] and now < float(_fs_token_cache["exp"]) - 60.0:
        return str(_fs_token_cache["project_id"]), str(_fs_token_cache["token"])
    sa_file = SCRIPT_DIR / "fcm-service-account.json"
    if not sa_file.is_file():
        return "", ""
    try:
        import urllib.parse
        import urllib.request
        from cryptography.hazmat.primitives import hashes, serialization  # type: ignore
        from cryptography.hazmat.primitives.asymmetric import padding  # type: ignore

        sa = json.loads(sa_file.read_text(encoding="utf-8"))
        project_id = str(sa.get("project_id") or "").strip()
        client_email = str(sa.get("client_email") or "").strip()
        private_key_pem = str(sa.get("private_key") or "").strip()
        token_uri = str(sa.get("token_uri") or "https://oauth2.googleapis.com/token").strip()
        if not (project_id and client_email and private_key_pem):
            return "", ""

        def _b64u(raw: bytes) -> str:
            return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")

        iat = int(now)
        hdr = _b64u(json.dumps({"alg": "RS256", "typ": "JWT"}, separators=(",", ":")).encode("utf-8"))
        clm = _b64u(json.dumps({
            "iss": client_email,
            "scope": "https://www.googleapis.com/auth/datastore",
            "aud": token_uri,
            "iat": iat,
            "exp": iat + 3600,
        }, separators=(",", ":")).encode("utf-8"))
        signing_input = f"{hdr}.{clm}".encode("ascii")
        key = serialization.load_pem_private_key(private_key_pem.encode("utf-8"), password=None)
        sig = key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
        assertion = f"{hdr}.{clm}.{_b64u(sig)}"
        body = urllib.parse.urlencode({
            "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion": assertion,
        }).encode("ascii")
        req = urllib.request.Request(
            token_uri,
            data=body,
            headers={"Content-Type": "application/x-www-form-urlencoded"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        tok = str(data.get("access_token") or "")
        expires_in = int(data.get("expires_in") or 3600)
        if tok:
            _fs_token_cache["token"] = tok
            _fs_token_cache["exp"] = now + expires_in
            _fs_token_cache["project_id"] = project_id
            return project_id, tok
    except Exception:
        pass
    return "", ""


def _poll_firestore_reconnect_nonce() -> str:
    """Zero-Cloud-Run-cost check of Firestore ag_relay/state for remote reconnect_nonce."""
    import urllib.request

    project_id, tok = _get_firestore_access_token()
    if not project_id or not tok:
        return ""
    url = f"https://firestore.googleapis.com/v1/projects/{project_id}/databases/(default)/documents/ag_relay/state"
    req = urllib.request.Request(url, headers={"Authorization": f"Bearer {tok}"}, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=3.5) as resp:
            if not (200 <= resp.status < 300):
                return ""
            doc = json.loads(resp.read().decode("utf-8"))
        raw_state = doc.get("fields", {}).get("state_json", {}).get("stringValue", "")
        if not raw_state:
            return ""
        parsed = json.loads(raw_state)
        return str(parsed.get("reconnect_nonce") or "").strip()
    except Exception:
        return ""


def _deliver_endpoint_dual(
    *,
    active_url: str,
    cf_url: str,
    cf_healthy: bool,
    relay_url: str,
    fallback_active: bool,
) -> None:
    """Dual-insurance delivery: push via BOTH FCM and Cloud Run /_relay/endpoint concurrently."""
    ts = int(time.time())
    if active_url:
        try:
            TUNNEL_URL_FILE.write_text(active_url + "\n", encoding="utf-8")
        except Exception:
            pass
        _push_tunnel_url_via_fcm(
            active_url,
            relay_url=relay_url,
            fallback_active=fallback_active,
            ts=ts,
        )
    if relay_url:
        threading.Thread(
            target=_publish_relay_endpoint,
            args=(relay_url, cf_url, cf_healthy, fallback_active, ts),
            name="relay-endpoint-sync",
            daemon=True,
        ).start()
        threading.Thread(
            target=_publish_bootstrap_envelope,
            args=(relay_url, cf_url, ""),
            name="relay-bootstrap-sync",
            daemon=True,
        ).start()


def _watch_tunnel_output(proc: subprocess.Popen, on_ready_url) -> None:
    stream = proc.stderr
    if stream is None:
        return
    last_pushed = ""
    try:
        for raw_line in stream:
            line = raw_line if isinstance(raw_line, str) else raw_line.decode("utf-8", errors="ignore")
            m = TRY_CF_RE.search(line)
            if m:
                url = m.group(0).rstrip("/")
                if url != last_pushed and _wait_tunnel_ready(url):
                    last_pushed = url
                    try:
                        on_ready_url(url)
                    except Exception:
                        pass
    except Exception:
        pass


def _existing_autostart_pid() -> int:
    try:
        raw = PID_FILE.read_text(encoding="utf-8", errors="ignore").strip()
        pid = int(raw) if raw.isdigit() else 0
    except Exception:
        return 0
    if pid <= 0 or pid == os.getpid():
        return 0
    if not _process_alive(pid):
        return 0
    if sys.platform.startswith("linux"):
        try:
            cmdline = Path(f"/proc/{pid}/cmdline").read_bytes().decode("utf-8", errors="ignore")
            if "bridge_autostart.py" not in cmdline:
                return 0
        except OSError:
            return 0
    return pid


def install_startup_task() -> int:
    """Install a resilient OS-level user guardian for pc/bridge_autostart.py.

    Survives abnormal Antigravity restarts (e.g. offline installer close/patch/reopen
    or plugin reloads). Zero idle network traffic when Antigravity is closed because
    bridge_autostart.py only starts bridge_server.py and tunnels while Antigravity is
    running and signed in.
    """
    script_path = Path(__file__).resolve()
    if sys.platform.startswith("linux"):
        unit_name = "antigravity-remote-bridge.service"
        unit_dir = Path.home() / ".config" / "systemd" / "user"
        unit_dir.mkdir(parents=True, exist_ok=True)
        unit_path = unit_dir / unit_name
        py_exec = _find_python_console() or sys.executable
        unit_text = (
            "[Unit]\n"
            "Description=Antigravity Remote PC Bridge Guardian\n"
            "After=network-online.target\n\n"
            "[Service]\n"
            "Type=simple\n"
            f"WorkingDirectory={script_path.parent}\n"
            f"ExecStart={py_exec} {script_path}\n"
            "Restart=always\n"
            "RestartSec=3\n"
            "Environment=PYTHONUNBUFFERED=1\n"
            "Environment=AG_BRIDGE_GUARDIAN=1\n\n"
            "[Install]\n"
            "WantedBy=default.target\n"
        )
        unit_path.write_text(unit_text, encoding="utf-8")
        # Stop any legacy plugin-owned child autostart so systemd cleanly owns the singleton.
        old_pid = _existing_autostart_pid()
        if old_pid > 0:
            try:
                os.kill(old_pid, signal.SIGTERM)
                time.sleep(0.5)
            except Exception:
                pass
        try:
            subprocess.run(["systemctl", "--user", "daemon-reload"], capture_output=True, text=True, timeout=10, check=False)
            res = subprocess.run(
                ["systemctl", "--user", "enable", "--now", unit_name],
                capture_output=True, text=True, timeout=15, check=False,
            )
            subprocess.run(
                ["systemctl", "--user", "restart", unit_name],
                capture_output=True, text=True, timeout=15, check=False,
            )
            if res.returncode == 0:
                print(f"Installed and started systemd user guardian: {unit_path}")
                return 0
            print(f"NOTICE: systemctl enable returned {res.returncode}: {(res.stderr or res.stdout).strip()}", file=sys.stderr)
        except Exception as exc:
            print(f"NOTICE: systemd user setup skipped: {exc}", file=sys.stderr)
        return 0
    elif sys.platform == "win32":
        pyw = _find_pythonw() or sys.executable
        appdata = os.environ.get("APPDATA", "").strip()
        if appdata:
            startup_dir = Path(appdata) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
            startup_dir.mkdir(parents=True, exist_ok=True)
            vbs_path = startup_dir / "AntigravityBridgeAutoStart.vbs"
            vbs_content = (
                'Set WshShell = CreateObject("WScript.Shell")\r\n'
                f'WshShell.Run """{pyw}"" ""{script_path}""", 0, False\r\n'
            )
            vbs_path.write_text(vbs_content, encoding="utf-8")
            print(f"Installed Windows startup guardian: {vbs_path}")
        if _existing_autostart_pid() <= 0:
            try:
                flags = getattr(subprocess, "DETACHED_PROCESS", 0) | getattr(subprocess, "CREATE_NO_WINDOW", 0)
                subprocess.Popen([pyw, str(script_path)], cwd=str(script_path.parent), creationflags=flags)
            except Exception as exc:
                print(f"NOTICE: could not launch background guardian: {exc}", file=sys.stderr)
        return 0
    else:
        print("Resilient guardian auto-start is supported on Linux and Windows.")
        return 0

def _read_named_tunnel_token() -> str:
    env_tok = os.environ.get("CLOUDFLARE_TUNNEL_TOKEN", "").strip()
    if env_tok:
        return env_tok
    if CF_TOKEN_FILE.is_file():
        return CF_TOKEN_FILE.read_text(encoding="utf-8", errors="ignore").strip()
    return ""


def _read_permanent_public_url() -> str:
    env_url = os.environ.get("BRIDGE_PUBLIC_URL", "").strip()
    if env_url:
        return env_url.rstrip("/")
    if PUBLIC_URL_FILE.is_file():
        return PUBLIC_URL_FILE.read_text(encoding="utf-8", errors="ignore").strip().rstrip("/")
    return ""


def _read_relay_url() -> str:
    env_url = os.environ.get("AG_RELAY_URL", "").strip()
    if env_url:
        return env_url.rstrip("/")
    if RELAY_URL_FILE.is_file():
        return RELAY_URL_FILE.read_text(encoding="utf-8", errors="ignore").strip().rstrip("/")
    return ""


def print_status() -> int:
    relay_url = _read_relay_url()
    named_tok = _read_named_tunnel_token()
    perm_url = _read_permanent_public_url()
    quick_url = TUNNEL_URL_FILE.read_text(encoding="utf-8", errors="ignore").strip() if TUNNEL_URL_FILE.is_file() else ""
    cf = _find_cloudflared()
    if cf and relay_url:
        mode = "dual_cloudflare_primary_cloudrun_insurance"
    elif relay_url:
        mode = "cloud_run_relay_only"
    elif named_tok:
        mode = "cloudflare_named"
    else:
        mode = "cloudflare_quick"
    print(f"antigravity_running={is_antigravity_running()}")
    print(f"antigravity_logged_in={is_antigravity_logged_in(force=True)}")
    print(f"bridge_port={_read_active_port()}")
    print(f"cloudflared={cf or 'NOT_FOUND'}")
    print(f"relay_url={relay_url or 'NONE'}")
    print(f"tunnel_mode={mode}")
    print(f"tunnel_url={perm_url or quick_url or relay_url or 'NONE'}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Auto-start Antigravity PC Bridge with Cloudflare primary + Cloud Run/FCM dual insurance."
    )
    parser.add_argument("--install-startup", action="store_true",
                        help="Clean up legacy boot/login startup entries; bridge auto-starts with Antigravity via plugin MCP")
    parser.add_argument("--status", action="store_true",
                        help="Print current watcher, login gate, Cloudflare and Cloud Run status")
    parser.add_argument("--no-tunnel", action="store_true",
                        help="Disable Cloudflare and Cloud Run remote tunnels (LAN only)")
    parser.add_argument("--allow-unlogged", action="store_true",
                        help="Allow starting bridge/tunnels even if Antigravity login cannot be confirmed (debug only)")
    parser.add_argument("--port", type=int, default=BRIDGE_PORT,
                        help=f"Primary listen port (default {BRIDGE_PORT})")
    parser.add_argument("--backup-port", type=int, default=BRIDGE_BACKUP_PORT,
                        help=f"Backup listen port if primary is occupied (default {BRIDGE_BACKUP_PORT})")
    args = parser.parse_args()

    if args.install_startup:
        return install_startup_task()
    if args.status:
        return print_status()

    # Never pin a long-running watcher to a single Antigravity session's ephemeral LS port/token.
    for stale_key in ("ANTIGRAVITY_LS_ADDRESS", "ANTIGRAVITY_CSRF_TOKEN"):
        os.environ.pop(stale_key, None)

    ensure_token()
    is_guardian = os.environ.get("AG_BRIDGE_GUARDIAN", "").strip() == "1"
    existing = _existing_autostart_pid()
    if existing > 0:
        if is_guardian:
            try:
                os.kill(existing, signal.SIGTERM)
                for _ in range(15):
                    if not _process_alive(existing):
                        break
                    time.sleep(0.1)
            except Exception:
                pass
        else:
            print(f"Antigravity Remote Bridge guardian already running (pid={existing}); exiting duplicate.")
            return 0
    PID_FILE.write_text(str(os.getpid()), encoding="utf-8")

    def _on_sigusr1(signum, frame) -> None:
        global _sig_reconnect_pending
        _sig_reconnect_pending = True
        _wake_event.set()

    def _on_shutdown(signum, frame) -> None:
        global _shutdown_requested
        _shutdown_requested = True
        _wake_event.set()

    if hasattr(signal, "SIGUSR1"):
        try:
            signal.signal(signal.SIGUSR1, _on_sigusr1)
        except Exception:
            pass
    for sig_name in ("SIGTERM", "SIGINT", "SIGHUP"):
        sig = getattr(signal, sig_name, None)
        if sig is not None:
            try:
                signal.signal(sig, _on_shutdown)
            except Exception:
                pass
    _start_reconnect_udp_listener(ensure_token)
    active_port = _select_bridge_port(args.port, args.backup_port, ensure_token())
    bridge_proc: subprocess.Popen | None = None
    cf_proc: subprocess.Popen | None = None
    relay_proc: subprocess.Popen | None = None
    last_instance = ""
    bridge_started_mtime = 0.0
    health_fail_streak = 0
    bridge_started_at = 0.0
    not_ready_streak = 0
    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0
    popen_extra: dict = (
        {"creationflags": creation_flags, "close_fds": True}
        if sys.platform == "win32"
        else {"start_new_session": True, "close_fds": True}
    )
    cloudflared_bin = "" if args.no_tunnel else _find_cloudflared()

    # Dual-insurance state (Cloudflare primary + Cloud Run fallback/directory)
    state_lock = threading.Lock()
    cf_state: dict[str, object] = {
        "url": "",
        "healthy": False,
        "started_at": 0.0,
        "last_check_at": 0.0,
        "fail_streak": 0,
        "retry_backoff": CF_RETRY_MIN_SECONDS,
        "next_retry_at": 0.0,
    }
    relay_stop_after = 0.0
    relay_idle_until = 0.0
    last_fs_poll_at = 0.0
    last_fs_nonce: str | None = None
    bootstrap_synced = False
    was_active = False
    last_reconnect_at = 0.0

    def _on_cf_ready(new_url: str) -> None:
        r_url = "" if args.no_tunnel else _read_relay_url()
        with state_lock:
            cf_state["url"] = new_url
            cf_state["healthy"] = True
            cf_state["last_check_at"] = time.monotonic()
            cf_state["fail_streak"] = 0
            cf_state["retry_backoff"] = CF_RETRY_MIN_SECONDS
            cf_state["next_retry_at"] = 0.0
        _deliver_endpoint_dual(
            active_url=new_url,
            cf_url=new_url,
            cf_healthy=True,
            relay_url=r_url,
            fallback_active=False,
        )

    try:
        while True:
            if _shutdown_requested or not _owner_alive():
                break
            now = time.monotonic()
            if _consume_reconnect_request() and (now - last_reconnect_at >= 2.0):
                last_reconnect_at = now
                relay_idle_until = 0.0
                _terminate_proc(cf_proc)
                cf_proc = None
                _terminate_proc(relay_proc)
                relay_proc = None
                _terminate_proc(bridge_proc)
                bridge_proc = None
                last_instance = ""
                relay_stop_after = 0.0
                with state_lock:
                    cf_state["url"] = ""
                    cf_state["healthy"] = False
                    cf_state["started_at"] = 0.0
                    cf_state["last_check_at"] = 0.0
                    cf_state["fail_streak"] = 0
                    cf_state["retry_backoff"] = CF_RETRY_MIN_SECONDS
                    cf_state["next_retry_at"] = 0.0
                try:
                    TUNNEL_URL_FILE.unlink(missing_ok=True)
                except Exception:
                    pass
            inst = _antigravity_instance_id()
            ag_ready = bool(inst) and (args.allow_unlogged or is_antigravity_logged_in())
            bridge_alive = bridge_proc is not None and bridge_proc.poll() is None
            cf_alive = cf_proc is not None and cf_proc.poll() is None
            relay_alive = relay_proc is not None and relay_proc.poll() is None
            relay_url = "" if args.no_tunnel else _read_relay_url()

            if ag_ready:
                not_ready_streak = 0
                was_active = True
                cur_mtime = _scripts_mtime()
                if bridge_alive and cur_mtime > bridge_started_mtime + 0.5:
                    _terminate_proc(bridge_proc)
                    bridge_proc = None
                    bridge_alive = False
                    health_fail_streak = 0
                elif bridge_alive and time.time() - bridge_started_at > 6.0:
                    if _bridge_http_healthy(active_port, ensure_token()):
                        health_fail_streak = 0
                    else:
                        health_fail_streak += 1
                        if health_fail_streak >= 3:
                            _terminate_proc(bridge_proc)
                            bridge_proc = None
                            bridge_alive = False
                            health_fail_streak = 0

                if inst and inst != last_instance:
                    if cloudflared_bin and not _read_named_tunnel_token() and cf_alive:
                        _terminate_proc(cf_proc)
                        cf_proc = None
                        cf_alive = False
                        with state_lock:
                            cf_state["url"] = ""
                            cf_state["healthy"] = False
                            cf_state["next_retry_at"] = 0.0
                    last_instance = inst

                if not bridge_alive:
                    token = ensure_token()
                    active_port = _select_bridge_port(args.port, args.backup_port, token)
                    bridge_started_mtime = _scripts_mtime()
                    bridge_started_at = time.time()
                    health_fail_streak = 0
                    bridge_proc = subprocess.Popen(
                        [
                            _find_python_console(),
                            str(BRIDGE_SCRIPT),
                            "--host", "0.0.0.0",
                            "--port", str(active_port),
                            "--token", token,
                            "--lan-auto-pair",
                        ],
                        cwd=str(SCRIPT_DIR),
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL,
                        **popen_extra,
                    )

                # 1. Primary path: Cloudflare Tunnel (normal data transfer)
                if cloudflared_bin:
                    if not cf_alive:
                        with state_lock:
                            had_proc = cf_proc is not None
                            if had_proc:
                                cf_state["healthy"] = False
                                cf_state["url"] = ""
                                backoff = float(cf_state["retry_backoff"])
                                cf_state["next_retry_at"] = now + backoff
                                cf_state["retry_backoff"] = min(backoff * 2.0, CF_RETRY_MAX_SECONDS)
                            should_spawn = now >= float(cf_state["next_retry_at"])
                        if had_proc:
                            cf_proc = None
                        if should_spawn:
                            named_tok = _read_named_tunnel_token()
                            perm_url = _read_permanent_public_url()
                            with state_lock:
                                cf_state["started_at"] = now
                                cf_state["fail_streak"] = 0
                            if named_tok:
                                cf_proc = subprocess.Popen(
                                    [
                                        cloudflared_bin,
                                        "tunnel",
                                        "--protocol", "http2",
                                        "--no-autoupdate",
                                        "run",
                                        "--token", named_tok,
                                    ],
                                    cwd=str(SCRIPT_DIR),
                                    stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL,
                                    **popen_extra,
                                )
                                if perm_url:
                                    threading.Thread(
                                        target=lambda u=perm_url: (_wait_tunnel_ready(u) and _on_cf_ready(u)),
                                        name="cf-named-ready",
                                        daemon=True,
                                    ).start()
                            else:
                                cf_proc = subprocess.Popen(
                                    [
                                        cloudflared_bin,
                                        "tunnel",
                                        "--protocol", "http2",
                                        "--url", f"http://127.0.0.1:{active_port}",
                                        "--no-autoupdate",
                                    ],
                                    cwd=str(SCRIPT_DIR),
                                    stdout=subprocess.DEVNULL,
                                    stderr=subprocess.PIPE,
                                    text=True,
                                    encoding="utf-8",
                                    errors="ignore",
                                    **popen_extra,
                                )
                                threading.Thread(
                                    target=_watch_tunnel_output,
                                    args=(cf_proc, _on_cf_ready),
                                    name="cloudflared-stderr",
                                    daemon=True,
                                ).start()
                    else:
                        # Periodic health check on active Cloudflare URL
                        with state_lock:
                            cur_cf_url = str(cf_state["url"] or "")
                            cur_cf_healthy = bool(cf_state["healthy"])
                            last_chk = float(cf_state["last_check_at"])
                        if cur_cf_url and cur_cf_healthy and (now - last_chk >= CF_HEALTH_CHECK_INTERVAL):
                            ok = _probe_public_url_healthy(cur_cf_url, ensure_token())
                            with state_lock:
                                cf_state["last_check_at"] = now
                                if ok:
                                    cf_state["fail_streak"] = 0
                                    cf_state["retry_backoff"] = CF_RETRY_MIN_SECONDS
                                else:
                                    streak = int(cf_state["fail_streak"]) + 1
                                    cf_state["fail_streak"] = streak
                                    if streak >= 2:
                                        cf_state["healthy"] = False
                                        cf_state["url"] = ""
                                        backoff = float(cf_state["retry_backoff"])
                                        cf_state["next_retry_at"] = now + backoff
                                        cf_state["retry_backoff"] = min(backoff * 2.0, CF_RETRY_MAX_SECONDS)
                            with state_lock:
                                dropped = not bool(cf_state["healthy"])
                            if dropped:
                                _terminate_proc(cf_proc)
                                cf_proc = None
                                cf_alive = False

                # 2. Seamless fallback: Cloud Run WebSocket ONLY while Cloudflare is unavailable
                with state_lock:
                    cf_healthy_now = bool(cf_state["healthy"])
                    cf_started_at = float(cf_state["started_at"])
                cf_still_booting = bool(cloudflared_bin and cf_alive and (now - cf_started_at < CF_STARTUP_GRACE_SECONDS))
                need_relay_fallback = bool(relay_url and RELAY_SCRIPT.is_file()) and (not cf_healthy_now) and (not cf_still_booting)

                if relay_url and not bootstrap_synced and bridge_alive:
                    bootstrap_synced = True
                    threading.Thread(
                        target=_publish_bootstrap_envelope,
                        args=(relay_url, str(cf_state.get("url") or ""), ""),
                        name="relay-bootstrap-init",
                        daemon=True,
                    ).start()

                if relay_url and (now - last_fs_poll_at >= FIRESTORE_POLL_INTERVAL_SECONDS):
                    last_fs_poll_at = now
                    nonce = _poll_firestore_reconnect_nonce()
                    if nonce:
                        if last_fs_nonce is None:
                            last_fs_nonce = nonce
                        elif nonce != last_fs_nonce:
                            last_fs_nonce = nonce
                            relay_idle_until = 0.0
                            _request_reconnect("firestore_mailbox")

                if relay_proc is not None and relay_proc.poll() is not None:
                    rc = relay_proc.returncode
                    relay_proc = None
                    relay_alive = False
                    if rc == 0 and need_relay_fallback:
                        # Clean idle exit from relay_client.py: let Cloud Run scale to 0 until woken.
                        relay_idle_until = now + RELAY_IDLE_COOLDOWN_SECONDS

                if need_relay_fallback:
                    relay_stop_after = 0.0
                    if not relay_alive and now >= relay_idle_until:
                        relay_proc = subprocess.Popen(
                            [
                                _find_python_console(),
                                str(RELAY_SCRIPT),
                                "--relay-url", relay_url,
                                "--local-port", str(active_port),
                                "--idle-timeout", str(RELAY_IDLE_TIMEOUT_SECONDS),
                            ],
                            cwd=str(SCRIPT_DIR),
                            stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL,
                            **popen_extra,
                        )
                        _deliver_endpoint_dual(
                            active_url=relay_url,
                            cf_url="",
                            cf_healthy=False,
                            relay_url=relay_url,
                            fallback_active=True,
                        )
                elif relay_alive:
                    # Cloudflare is healthy again: keep relay alive briefly for smooth handoff, then disconnect
                    # so Cloud Run scales back to 0 and stops consuming free-tier vCPU-seconds.
                    if relay_stop_after == 0.0:
                        relay_stop_after = now + RELAY_HANDOFF_GRACE_SECONDS
                    elif now >= relay_stop_after:
                        _terminate_proc(relay_proc)
                        relay_proc = None
                        relay_stop_after = 0.0
            else:
                # Require 3 consecutive misses (~4.5s) while running to ride out brief Antigravity restarts
                # without killing the bridge; if Antigravity process itself exited, stop immediately.
                not_ready_streak += 1
                if inst and was_active and not_ready_streak < 3:
                    _wake_event.clear()
                    _wake_event.wait(POLL_SECONDS)
                    continue
                # Antigravity is NOT running or NOT logged in: stop everything, zero background retries.
                last_instance = ""
                relay_stop_after = 0.0
                with state_lock:
                    cf_state["url"] = ""
                    cf_state["healthy"] = False
                    cf_state["fail_streak"] = 0
                    cf_state["retry_backoff"] = CF_RETRY_MIN_SECONDS
                    cf_state["next_retry_at"] = 0.0
                if was_active:
                    was_active = False
                    if relay_url:
                        threading.Thread(
                            target=_publish_relay_endpoint,
                            args=(relay_url, "", False, False, int(time.time())),
                            name="relay-offline-sync",
                            daemon=True,
                        ).start()
                if cf_alive:
                    _terminate_proc(cf_proc)
                    cf_proc = None
                if relay_alive:
                    _terminate_proc(relay_proc)
                    relay_proc = None
                if bridge_alive:
                    _terminate_proc(bridge_proc)
                    bridge_proc = None
                try:
                    TUNNEL_URL_FILE.unlink(missing_ok=True)
                except Exception:
                    pass

            _wake_event.clear()
            _wake_event.wait(POLL_SECONDS)
    except KeyboardInterrupt:
        pass
    finally:
        _terminate_proc(cf_proc)
        _terminate_proc(relay_proc)
        _terminate_proc(bridge_proc)
        try:
            TUNNEL_URL_FILE.unlink(missing_ok=True)
        except Exception:
            pass
        try:
            if PID_FILE.is_file() and PID_FILE.read_text(encoding="utf-8", errors="ignore").strip() == str(os.getpid()):
                PID_FILE.unlink(missing_ok=True)
        except Exception:
            pass
        try:
            RECONNECT_FLAG_FILE.unlink(missing_ok=True)
        except Exception:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
