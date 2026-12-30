#!/usr/bin/env python3
"""Silent auto-start watcher for Antigravity PC Bridge with Cloudflare + Cloud Run dual insurance.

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
import os
import re
import secrets
import shutil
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
PORT_FILE = SCRIPT_DIR / "bridge-port.txt"
PID_FILE = SCRIPT_DIR / "bridge-autostart.pid"
POLL_SECONDS = 2.5
BRIDGE_PORT = 19876
BRIDGE_BACKUP_PORT = 19877
CF_STARTUP_GRACE_SECONDS = 12.0
CF_HEALTH_CHECK_INTERVAL = 30.0
CF_RETRY_MIN_SECONDS = 15.0
CF_RETRY_MAX_SECONDS = 300.0
RELAY_HANDOFF_GRACE_SECONDS = 15.0

_login_cache_lock = threading.Lock()
_login_cache: dict[str, object] = {"at": 0.0, "value": False}


def _scripts_mtime() -> float:
    mt = 0.0
    for name in ("bridge_server.py", "automations_store.py"):
        p = SCRIPT_DIR / name
        try:
            if p.is_file():
                mt = max(mt, p.stat().st_mtime)
        except Exception:
            pass
    return mt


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


def _install_linux_startup_task() -> int:
    python = Path(sys.executable).resolve()
    script = Path(__file__).resolve()
    exec_line = f'ExecStart="{python}" "{script}"'
    unit_dir = Path.home() / ".config" / "systemd" / "user"
    unit_dir.mkdir(parents=True, exist_ok=True)
    unit_name = "antigravity-remote-bridge.service"
    unit_path = unit_dir / unit_name
    unit_text = (
        "[Unit]\n"
        "Description=Antigravity Remote Bridge AutoStart\n"
        "After=network-online.target\n"
        "Wants=network-online.target\n"
        "\n"
        "[Service]\n"
        "Type=simple\n"
        f"{exec_line}\n"
        "Restart=on-failure\n"
        "RestartSec=5\n"
        "\n"
        "[Install]\n"
        "WantedBy=default.target\n"
    )
    unit_path.write_text(unit_text, encoding="utf-8")
    try:
        reload = subprocess.run(
            ["systemctl", "--user", "daemon-reload"],
            capture_output=True, text=True, timeout=10, check=False,
        )
        enable = subprocess.run(
            ["systemctl", "--user", "enable", "--now", unit_name],
            capture_output=True, text=True, timeout=10, check=False,
        )
        if reload.returncode == 0 and enable.returncode == 0:
            print(f"Installed systemd --user service: {unit_path}")
            return 0
    except Exception:
        pass

    autostart_dir = Path.home() / ".config" / "autostart"
    autostart_dir.mkdir(parents=True, exist_ok=True)
    desktop_path = autostart_dir / "antigravity-remote-bridge.desktop"
    desktop_text = (
        "[Desktop Entry]\n"
        "Type=Application\n"
        "Name=Antigravity Remote Bridge AutoStart\n"
        f'Exec="{python}" "{script}"\n'
        "Terminal=false\n"
        "Hidden=false\n"
        "X-GNOME-Autostart-enabled=true\n"
    )
    desktop_path.write_text(desktop_text, encoding="utf-8")
    print(f"Installed XDG autostart entry: {desktop_path}")
    return 0


def install_startup_task() -> int:
    if sys.platform.startswith("linux"):
        return _install_linux_startup_task()
    if sys.platform != "win32":
        print("Startup install is only supported on Windows or Linux.")
        return 1
    appdata = os.environ.get("APPDATA", "").strip()
    if not appdata:
        print("APPDATA not set.", file=sys.stderr)
        return 1
    startup_dir = Path(appdata) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
    startup_dir.mkdir(parents=True, exist_ok=True)
    pythonw = _find_pythonw()
    script = str(Path(__file__).resolve())
    vbs_path = startup_dir / "AntigravityBridgeAutoStart.vbs"
    vbs = (
        'Set WshShell = CreateObject("WScript.Shell")\n'
        f'WshShell.Run """{pythonw}"" ""{script}""", 0, False\n'
    )
    vbs_path.write_text(vbs, encoding="utf-8")
    print(f"Installed silent logon startup entry: {vbs_path}")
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
                        help="Register silent logon Startup entry (Windows Startup / Linux systemd --user) and exit")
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
    PID_FILE.write_text(str(os.getpid()), encoding="utf-8")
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
    was_active = False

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
            now = time.monotonic()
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

                if need_relay_fallback:
                    relay_stop_after = 0.0
                    if not relay_alive:
                        relay_proc = subprocess.Popen(
                            [
                                _find_python_console(),
                                str(RELAY_SCRIPT),
                                "--relay-url", relay_url,
                                "--local-port", str(active_port),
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
                # Require 3 consecutive misses (~7.5s) while running to ride out brief Antigravity restarts
                # without killing the bridge; if Antigravity process itself exited, stop immediately.
                not_ready_streak += 1
                if inst and was_active and not_ready_streak < 3:
                    time.sleep(POLL_SECONDS)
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

            time.sleep(POLL_SECONDS)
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
    return 0


if __name__ == "__main__":
    sys.exit(main())
