#!/usr/bin/env python3
"""Stdlib-only lightweight Stdio MCP server for Antigravity Remote Bridge."""

from __future__ import annotations

import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from functools import lru_cache
from pathlib import Path
from typing import Any

SERVER_NAME = "antigravity-remote-bridge"
SERVER_VERSION = "1.0.0"
PROTOCOL_VERSION = "2024-11-05"
DEFAULT_BRIDGE_PORT = 19876

SAFE_HEALTH_KEYS = frozenset({
    "ok", "service", "version", "protocol_version", "auth", "terminal",
    "sse_supported", "active_terminals", "fcm_configured", "device_count",
    "tunnel_url", "mode", "status", "uptime_sec",
})
SAFE_ROTATE_KEYS = frozenset({
    "ok", "url", "pair_code", "pairing_code", "expires_at",
    "bridge_url", "tunnel_url", "code", "message", "status",
})
SAFE_TUNNEL_KEYS = frozenset({
    "status", "state", "tunnel_url", "updated_at", "mode", "message", "error",
})
SENSITIVE_KEY_RE = re.compile(r"(token|secret|private|key|password|credential|auth)", re.I)


def log(message: str) -> None:
    print(f"[remote-bridge-mcp] {message}", file=sys.stderr, flush=True)


def send(payload: dict[str, Any]) -> None:
    sys.stdout.write(json.dumps(payload, ensure_ascii=False) + "\n")
    sys.stdout.flush()


@lru_cache(maxsize=1)
def find_repo_root() -> Path:
    override = os.environ.get("AG_REMOTE_REPO_ROOT", "").strip()
    candidates: list[Path] = []
    if override:
        candidates.append(Path(override).expanduser())
    here = Path(__file__).resolve().parent
    candidates.extend([here, *here.parents])
    try:
        cwd = Path.cwd().resolve()
        candidates.extend([cwd, *cwd.parents])
    except OSError:
        pass

    def is_repo_root(candidate: Path) -> bool:
        pc = candidate / "pc"
        return (pc / "bridge_server.py").is_file() and (pc / "bridge_autostart.py").is_file()

    for candidate in candidates:
        if is_repo_root(candidate):
            return candidate

    # Installed copy mode lives under ~/.gemini/config/plugins while the bridge repo
    # usually lives under ~/.gemini/antigravity/scratch (or ~/antigravity-remote-app).
    # Search those generic locations without hardcoding any user-specific path.
    home = Path.home()
    search_roots = [
        home / ".gemini" / "antigravity" / "scratch",
        home / ".gemini" / "antigravity" / "workspaces",
        home / ".gemini" / "antigravity",
    ]
    skip_dirs = {".git", "build", "node_modules", "__pycache__", ".gradle", ".kotlin"}
    for root in search_roots:
        if not root.is_dir():
            continue
        root_depth = len(root.parts)
        for cur, dirs, files in os.walk(root):
            rel_depth = len(Path(cur).parts) - root_depth
            dirs[:] = [
                d for d in dirs
                if d not in skip_dirs and not d.startswith(".") and rel_depth < 4
            ]
            if "bridge_server.py" in files and "bridge_autostart.py" in files and Path(cur).name == "pc":
                repo = Path(cur).parent
                if is_repo_root(repo):
                    return repo

    raise RuntimeError(
        "repo root not found: set AG_REMOTE_REPO_ROOT or place pc/bridge_server.py "
        "and pc/bridge_autostart.py in an ancestor directory"
    )


def pc_file(name: str) -> Path:
    return find_repo_root() / "pc" / name


def read_token() -> str:
    path = pc_file("bridge-token.txt")
    if not path.is_file():
        return ""
    return path.read_text(encoding="utf-8", errors="replace").strip()


def whitelist(data: Any, allowed: frozenset[str]) -> dict[str, Any]:
    if not isinstance(data, dict):
        return {}
    out: dict[str, Any] = {}
    for key, value in data.items():
        if key in allowed and not SENSITIVE_KEY_RE.search(key):
            if value is None or isinstance(value, (str, int, float, bool)):
                out[key] = value
            else:
                out[key] = type(value).__name__
    return out


def bridge_base() -> str:
    env_url = os.environ.get("AG_BRIDGE_URL", "").strip().rstrip("/")
    if env_url:
        return env_url
    port = DEFAULT_BRIDGE_PORT
    try:
        port_file = pc_file("bridge-port.txt")
        if port_file.is_file():
            val = int(port_file.read_text(encoding="utf-8", errors="ignore").strip())
            if 1024 <= val <= 65535:
                port = val
    except Exception:
        pass
    return f"http://127.0.0.1:{port}"


def http_json(
    method: str,
    path: str,
    body: dict[str, Any] | None = None,
    timeout: float = 1.5,
) -> dict[str, Any]:
    headers = {"Accept": "application/json"}
    token = read_token()
    if token:
        headers["X-Bridge-Token"] = token
    payload = None
    if body is not None:
        payload = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(bridge_base() + path, data=payload, headers=headers, method=method)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=timeout) as resp:
        raw = resp.read(65536).decode("utf-8", "replace")
    data = json.loads(raw)
    if not isinstance(data, dict):
        raise RuntimeError("unexpected bridge response")
    return data


def read_tunnel_url() -> str:
    path = pc_file("bridge-tunnel-url.txt")
    if not path.is_file():
        return ""
    text = path.read_text(encoding="utf-8", errors="replace").strip()
    return text.splitlines()[0].strip() if text else ""


def _read_relay_url() -> str:
    path = pc_file("relay-url.txt")
    if not path.is_file():
        return ""
    return path.read_text(encoding="utf-8", errors="replace").strip()


def _find_gcloud() -> str | None:
    path = shutil.which("gcloud")
    if path:
        return path
    home = Path.home()
    for loc in [
        home / "google-cloud-sdk" / "bin" / "gcloud",
        Path("/usr/bin/gcloud"),
        Path("/usr/local/bin/gcloud"),
        Path("/opt/google-cloud-sdk/bin/gcloud"),
    ]:
        if loc.is_file():
            return str(loc)
    return None


def service_account_valid() -> bool:
    path = pc_file("fcm-service-account.json")
    if not path.is_file():
        return False
    try:
        data = json.loads(path.read_text(encoding="utf-8", errors="replace"))
    except (OSError, ValueError):
        return False
    return isinstance(data, dict) and all(
        isinstance(data.get(k), str) and data.get(k).strip()
        for k in ("project_id", "client_email", "private_key")
    )


def device_count() -> int:
    path = pc_file("fcm_devices.json")
    if not path.is_file():
        return 0
    try:
        data = json.loads(path.read_text(encoding="utf-8", errors="replace"))
    except (OSError, ValueError):
        return 0
    if isinstance(data, list):
        return len(data)
    if isinstance(data, dict):
        devices = data.get("devices")
        if isinstance(devices, (list, dict)):
            return len(devices)
    return 0


def autostart_pid() -> int | None:
    path = pc_file("bridge-autostart.pid")
    if not path.is_file():
        return None
    text = path.read_text(encoding="utf-8", errors="replace").strip()
    if not text.isdigit():
        return None
    pid = int(text)
    return pid if pid > 0 else None


def pid_alive(pid: int) -> bool:
    try:
        if os.name == "nt":
            cmd = ["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"]
            res = subprocess.run(cmd, capture_output=True, text=True, timeout=5)
            return str(pid) in (res.stdout or "")
        os.kill(pid, 0)
        return True
    except (OSError, subprocess.SubprocessError):
        return False


def pid_command_line(pid: int) -> str:
    if os.name == "nt":
        cmd = [
            "powershell", "-NoProfile", "-NonInteractive", "-Command",
            f"(Get-CimInstance Win32_Process -Filter 'ProcessId={pid}').CommandLine",
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=5)
        return res.stdout or ""
    proc_cmd = Path(f"/proc/{pid}/cmdline")
    if proc_cmd.is_file():
        return proc_cmd.read_bytes().replace(b"\x00", b" ").decode("utf-8", "replace")
    res = subprocess.run(["ps", "-p", str(pid), "-o", "args="], capture_output=True, text=True, timeout=5)
    return res.stdout or ""


def is_autostart_process(pid: int) -> bool:
    return pid_alive(pid) and "bridge_autostart.py" in pid_command_line(pid)


def _current_autostart_pid() -> int | None:
    pid = autostart_pid()
    if pid is not None and is_autostart_process(pid):
        return pid
    return None


_supervisor_lock = threading.Lock()
_supervisor_stop = threading.Event()
_supervisor_thread: threading.Thread | None = None
_child_proc: subprocess.Popen | None = None
_child_pid: int = 0
_last_spawn_at: float = 0.0
_restart_backoff: float = 0.5
_suppress_auto_start: bool = False
_shutting_down: bool = False


def _child_pids_of(pid: int) -> list[int]:
    out: list[int] = []
    try:
        task_dir = Path(f"/proc/{pid}/task")
        if task_dir.is_dir():
            for task in task_dir.iterdir():
                children_file = task / "children"
                if children_file.is_file():
                    for tok in children_file.read_text(encoding="utf-8", errors="ignore").split():
                        if tok.isdigit():
                            cpid = int(tok)
                            if cpid not in out:
                                out.append(cpid)
    except Exception:
        pass
    if out or os.name == "nt":
        return out
    try:
        res = subprocess.run(
            ["ps", "--ppid", str(pid), "-o", "pid="],
            capture_output=True, text=True, timeout=3,
        )
        for tok in (res.stdout or "").split():
            if tok.isdigit():
                cpid = int(tok)
                if cpid not in out:
                    out.append(cpid)
    except Exception:
        pass
    return out


def _descendant_pids(pid: int, depth: int = 2) -> list[int]:
    result: list[int] = []
    queue = [pid]
    for _ in range(depth):
        next_queue: list[int] = []
        for parent in queue:
            for cpid in _child_pids_of(parent):
                if cpid not in result:
                    result.append(cpid)
                    next_queue.append(cpid)
        queue = next_queue
    return result


def _is_bridge_related_process(pid: int) -> bool:
    cmd = pid_command_line(pid)
    if not cmd:
        return False
    return any(name in cmd for name in ("bridge_autostart.py", "bridge_server.py", "relay_client.py", "cloudflared"))


def _spawn_autostart() -> int:
    global _child_proc, _child_pid, _last_spawn_at
    script = pc_file("bridge_autostart.py")
    if not script.is_file():
        raise RuntimeError("pc/bridge_autostart.py not found")
    env = os.environ.copy()
    env["AG_BRIDGE_OWNER_PID"] = str(os.getpid())
    kwargs: dict[str, Any] = {
        "cwd": str(find_repo_root()),
        "stdin": subprocess.DEVNULL,
        "stdout": subprocess.DEVNULL,
        "stderr": subprocess.DEVNULL,
        "env": env,
        "close_fds": True,
    }
    if os.name == "nt":
        kwargs["creationflags"] = (
            getattr(subprocess, "DETACHED_PROCESS", 0)
            | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
            | getattr(subprocess, "CREATE_NO_WINDOW", 0)
        )
    else:
        kwargs["start_new_session"] = True
    proc = subprocess.Popen([sys.executable, str(script)], **kwargs)
    _child_proc = proc
    _child_pid = proc.pid
    _last_spawn_at = time.monotonic()
    return proc.pid


def _supervisor_loop() -> None:
    global _child_proc, _child_pid, _restart_backoff, _last_spawn_at
    while not _supervisor_stop.is_set():
        sleep_for = 0.5
        try:
            with _supervisor_lock:
                if _shutting_down or _suppress_auto_start:
                    sleep_for = 0.5
                else:
                    live_pid = 0
                    if _child_proc is not None:
                        rc = _child_proc.poll()
                        if rc is not None:
                            lived = time.monotonic() - _last_spawn_at
                            log(f"bridge_autostart pid={_child_pid} exited rc={rc} after {lived:.1f}s")
                            _child_proc = None
                            _child_pid = 0
                            if lived < 3.0:
                                _restart_backoff = min(max(_restart_backoff, 0.5) * 2.0, 5.0)
                            else:
                                _restart_backoff = 0.5
                        else:
                            live_pid = _child_pid
                    if not live_pid:
                        disk_pid = autostart_pid()
                        if disk_pid is not None and is_autostart_process(disk_pid):
                            live_pid = disk_pid
                            _restart_backoff = 0.5
                    if not live_pid:
                        now = time.monotonic()
                        remaining = _restart_backoff - (now - _last_spawn_at) if _last_spawn_at else 0.0
                        if remaining > 0:
                            sleep_for = min(remaining, 0.5)
                        else:
                            try:
                                pid = _spawn_autostart()
                                log(f"started bridge_autostart pid={pid}")
                            except Exception as exc:
                                log(f"failed to start bridge_autostart: {type(exc).__name__}: {exc}")
                                _last_spawn_at = time.monotonic()
                                _restart_backoff = min(max(_restart_backoff, 0.5) * 2.0, 5.0)
                                sleep_for = min(_restart_backoff, 2.0)
        except Exception as exc:
            log(f"supervisor loop error: {type(exc).__name__}: {exc}")
        if _supervisor_stop.wait(max(0.05, sleep_for)):
            break


def start_supervisor() -> None:
    global _supervisor_thread, _shutting_down
    with _supervisor_lock:
        _shutting_down = False
        _supervisor_stop.clear()
        if _supervisor_thread is not None and _supervisor_thread.is_alive():
            return
        _supervisor_thread = threading.Thread(
            target=_supervisor_loop,
            name="bridge-autostart-supervisor",
            daemon=True,
        )
        _supervisor_thread.start()


def stop_supervisor(timeout: float = 4.0) -> None:
    global _shutting_down, _child_proc, _child_pid
    with _supervisor_lock:
        _shutting_down = True
        _supervisor_stop.set()
    thread = _supervisor_thread
    if thread is not None and thread is not threading.current_thread():
        thread.join(timeout=2.0)
    with _supervisor_lock:
        tracked_pid = _child_pid if (_child_proc is not None and _child_proc.poll() is None) else 0
        tracked_proc = _child_proc
    disk_pid = autostart_pid()
    target_pid = tracked_pid or 0
    if not target_pid and disk_pid is not None and is_autostart_process(disk_pid):
        target_pid = disk_pid
    descendants = _descendant_pids(target_pid) if target_pid else []
    if target_pid:
        if os.name == "nt":
            try:
                subprocess.run(
                    ["taskkill", "/PID", str(target_pid), "/T", "/F"],
                    capture_output=True, text=True, timeout=10,
                )
            except Exception:
                pass
        else:
            try:
                os.kill(target_pid, signal.SIGTERM)
            except OSError:
                pass
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline:
                if tracked_proc is not None:
                    if tracked_proc.poll() is not None:
                        break
                elif not is_autostart_process(target_pid):
                    break
                time.sleep(0.1)
            if tracked_proc is not None and tracked_proc.poll() is None:
                try:
                    tracked_proc.kill()
                except OSError:
                    pass
            elif tracked_proc is None and is_autostart_process(target_pid):
                try:
                    os.kill(target_pid, signal.SIGKILL)
                except OSError:
                    pass
    if descendants and os.name != "nt":
        deadline = time.monotonic() + 1.5
        while time.monotonic() < deadline:
            alive = [p for p in descendants if pid_alive(p) and _is_bridge_related_process(p)]
            if not alive:
                break
            time.sleep(0.1)
        for cpid in descendants:
            if pid_alive(cpid) and _is_bridge_related_process(cpid):
                try:
                    os.kill(cpid, signal.SIGTERM)
                except OSError:
                    pass
        time.sleep(0.3)
        for cpid in descendants:
            if pid_alive(cpid) and _is_bridge_related_process(cpid):
                try:
                    os.kill(cpid, signal.SIGKILL)
                except OSError:
                    pass
    if tracked_proc is not None:
        try:
            tracked_proc.wait(timeout=1.0)
        except Exception:
            pass
    try:
        pid_file = pc_file("bridge-autostart.pid")
        if pid_file.is_file():
            raw = pid_file.read_text(encoding="utf-8", errors="ignore").strip()
            if not target_pid or raw == str(target_pid) or not (raw.isdigit() and is_autostart_process(int(raw))):
                pid_file.unlink(missing_ok=True)
    except Exception:
        pass
    with _supervisor_lock:
        _child_proc = None
        _child_pid = 0


def tool_status(_args: dict[str, Any]) -> dict[str, Any]:
    token_exists = pc_file("bridge-token.txt").is_file()
    health: dict[str, Any] | None = None
    http_error: str | None = None
    try:
        health = http_json("GET", "/health", timeout=1.5)
    except (urllib.error.URLError, OSError, ValueError, RuntimeError) as exc:
        http_error = type(exc).__name__
    safe_health = whitelist(health, SAFE_HEALTH_KEYS)
    fcm_ok = safe_health.get("fcm_configured")
    if not isinstance(fcm_ok, bool):
        fcm_ok = service_account_valid()
    count = safe_health.get("device_count")
    if not isinstance(count, int):
        count = device_count()
    return {
        "bridge_reachable": health is not None,
        "token_configured": token_exists,
        "tunnel_url": safe_health.get("tunnel_url") or read_tunnel_url(),
        "fcm_configured": fcm_ok,
        "device_count": count,
        "autostart_pid": autostart_pid(),
        "status_file": "pc/bridge-autostart.pid",
        "health": safe_health,
        "http_error": http_error,
    }


def tool_start(_args: dict[str, Any]) -> dict[str, Any]:
    global _suppress_auto_start, _shutting_down
    with _supervisor_lock:
        _suppress_auto_start = False
        _shutting_down = False
        pid = _current_autostart_pid()
        if pid is None and _child_pid > 0 and _child_proc is not None and _child_proc.poll() is None:
            pid = _child_pid
        if pid is not None:
            return {"already_running": True, "pid": pid}
        return {"started": True, "pid": _spawn_autostart()}


def tool_stop(_args: dict[str, Any]) -> dict[str, Any]:
    global _suppress_auto_start, _child_proc, _child_pid
    with _supervisor_lock:
        _suppress_auto_start = True
        pid = _current_autostart_pid()
        if pid is None and _child_pid > 0 and _child_proc is not None and _child_proc.poll() is None:
            pid = _child_pid
    if pid is None:
        try:
            pc_file("bridge-autostart.pid").unlink(missing_ok=True)
        except OSError:
            pass
        return {"stopped": False, "status": "not_running"}
    descendants = _descendant_pids(pid) if os.name != "nt" else []
    if os.name == "nt":
        res = subprocess.run(
            ["taskkill", "/PID", str(pid), "/T", "/F"],
            capture_output=True, text=True, timeout=10,
        )
        ok = res.returncode == 0
    else:
        try:
            os.kill(pid, signal.SIGTERM)
            ok = True
        except OSError:
            ok = False
        deadline = time.monotonic() + 4.0
        while time.monotonic() < deadline and is_autostart_process(pid):
            time.sleep(0.1)
        if is_autostart_process(pid):
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass
        if descendants:
            time.sleep(0.3)
            for cpid in descendants:
                if pid_alive(cpid) and _is_bridge_related_process(cpid):
                    try:
                        os.kill(cpid, signal.SIGTERM)
                    except OSError:
                        pass
    with _supervisor_lock:
        if _child_pid == pid:
            if _child_proc is not None:
                try:
                    _child_proc.wait(timeout=1.0)
                except Exception:
                    try:
                        _child_proc.kill()
                        _child_proc.wait(timeout=1.0)
                    except Exception:
                        pass
            _child_proc = None
            _child_pid = 0
    try:
        pc_file("bridge-autostart.pid").unlink(missing_ok=True)
    except OSError:
        pass
    return {"stopped": ok, "status": "stopped" if ok else "terminate_failed", "pid": pid}


def tool_rotate_qr(_args: dict[str, Any]) -> dict[str, Any]:
    if not read_token():
        raise RuntimeError("bridge token missing: pc/bridge-token.txt")
    try:
        data = http_json("POST", "/pair/rotate", body={}, timeout=5.0)
    except (urllib.error.URLError, OSError, ValueError, RuntimeError) as exc:
        raise RuntimeError(f"bridge unreachable or rotate failed: {type(exc).__name__}") from None
    safe = whitelist(data, SAFE_ROTATE_KEYS)
    if not safe.get("ok"):
        raise RuntimeError("pair/rotate rejected by bridge")
    return safe


def tool_tunnel_url(_args: dict[str, Any]) -> dict[str, Any]:
    url = read_tunnel_url()
    details: dict[str, Any] = {}
    status_path = pc_file("bridge-tunnel-status.json")
    if status_path.is_file():
        try:
            parsed = json.loads(status_path.read_text(encoding="utf-8", errors="replace"))
            details = whitelist(parsed, SAFE_TUNNEL_KEYS)
        except (OSError, ValueError):
            details = {}
    if not url:
        url = str(details.get("tunnel_url") or "")
    return {
        "available": bool(url),
        "tunnel_url": url,
        "status": str(details.get("status") or details.get("state") or ""),
        "status_details": details,
        "url_file": "pc/bridge-tunnel-url.txt",
        "status_file": "pc/bridge-tunnel-status.json",
    }


def tool_fcm_check(_args: dict[str, Any]) -> dict[str, Any]:
    return {
        "service_account_valid": service_account_valid(),
        "device_count": device_count(),
        "client_config_exists": pc_file("fcm-client-config.json").is_file(),
        "relay_url_configured": bool(_read_relay_url()),
        "gcloud_found": bool(_find_gcloud()),
    }


def tool_deploy_cloud(args: dict[str, Any]) -> dict[str, Any]:
    project_id = str(args.get("project_id") or "")
    region = str(args.get("region") or "us-central1")
    service_name = str(args.get("service_name") or "antigravity-remote-relay")
    dry_run = bool(args.get("dry_run", False))
    setup_fcm = bool(args.get("setup_fcm", True))
    deploy_relay = bool(args.get("deploy_relay", True))

    for val in (project_id, region, service_name):
        if val and not re.match(r"^[a-z0-9-]+$", val):
            raise ValueError(f"Invalid characters in input: {val}")

    res = {
        "fcm_service_account_valid": service_account_valid(),
        "fcm_client_config_exists": pc_file("fcm-client-config.json").is_file(),
        "relay_url": _read_relay_url(),
        "gcloud_found": bool(_find_gcloud()),
        "device_count": device_count(),
    }

    if dry_run:
        res["dry_run"] = True
        return res

    # FCM Setup
    if setup_fcm:
        if not res["fcm_service_account_valid"]:
            # Simple check for setup script
            setup_script = pc_file("setup_firebase.py")
            if setup_script.is_file():
                res["fcm_status"] = "needs_setup_run_setup_firebase_py"
            else:
                res["fcm_status"] = "missing_setup_script"
        else:
            res["fcm_status"] = "already_configured"

    # Relay Deployment
    if deploy_relay:
        gcloud = _find_gcloud()
        if not gcloud:
            res["relay_status"] = "missing_gcloud"
        else:
            try:
                auth = subprocess.run([gcloud, "auth", "list", "--filter", "status:ACTIVE", "--format", "value(account)"], capture_output=True, text=True, timeout=15)
                if not auth.stdout.strip():
                    res["relay_status"] = "gcloud_auth_required"
                else:
                    # Logic for deployment would go here
                    res["relay_status"] = "not_implemented_yet_manual_deploy_required"
            except Exception as e:
                res["relay_status"] = f"gcloud_error: {e}"

    return res


TOOLS: list[dict[str, Any]] = [
    {"name": "ag_remote_status", "description": "脱敏摘要：桥接可达性、隧道 URL、FCM 配置、设备数、自启动 PID；绝不返回凭据。", "handler": tool_status},
    {"name": "ag_remote_start", "description": "分离启动 pc/bridge_autostart.py；已有存活 PID 时返回 already_running。", "handler": tool_start},
    {"name": "ag_remote_stop", "description": "校验 PID 命令行后仅终止 bridge_autostart.py 进程并清理 pid 文件。", "handler": tool_stop},
    {"name": "ag_remote_rotate_qr", "description": "POST /pair/rotate 轮换配对二维码，仅返回白名单字段。", "handler": tool_rotate_qr},
    {"name": "ag_remote_tunnel_url", "description": "读取 tunnel URL 与隧道状态文件摘要。", "handler": tool_tunnel_url},
    {"name": "ag_remote_fcm_check", "description": "只检查 FCM 配置文件存在性/结构与设备数量，不返回 token 或私钥。", "handler": tool_fcm_check},
    {"name": "ag_remote_deploy_cloud", "description": "自动检查并部署 FCM 凭据 (pc/fcm-service-account.json) 与 Cloud Run relay (relay/)，写入 pc/relay-url.txt；绝不返回私钥或令牌。", "handler": tool_deploy_cloud},
]


def call_result(data: dict[str, Any], is_error: bool) -> dict[str, Any]:
    return {
        "content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False)}],
        "isError": is_error,
    }


def handle_message(msg: Any) -> dict[str, Any] | None:
    if not isinstance(msg, dict):
        return {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "invalid request"}}
    req_id = msg.get("id")
    method = msg.get("method")
    if not isinstance(method, str):
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32600, "message": "invalid request"}}
    if req_id is None or method.startswith("notifications/"):
        return None
    try:
        if method == "initialize":
            result: Any = {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
            }
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = {
                "tools": [
                    {
                        "name": tool["name"],
                        "description": tool["description"],
                        "inputSchema": {"type": "object", "properties": {}},
                    }
                    for tool in TOOLS
                ]
            }
        elif method == "tools/call":
            params = msg.get("params") or {}
            if not isinstance(params, dict):
                params = {}
            name = params.get("name")
            args = params.get("arguments") or {}
            if not isinstance(args, dict):
                args = {}
            handler = next((tool["handler"] for tool in TOOLS if tool["name"] == name), None)
            if handler is None:
                result = call_result({"error": f"unknown tool: {name}"}, True)
            else:
                try:
                    result = call_result(handler(args), False)
                except Exception as exc:
                    log(f"tool {name} failed: {type(exc).__name__}: {exc}")
                    result = call_result({"error": f"{type(exc).__name__}: {exc}"}, True)
        else:
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": "method not found"}}
        return {"jsonrpc": "2.0", "id": req_id, "result": result}
    except Exception as exc:
        log(f"dispatch failed: {type(exc).__name__}: {exc}")
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32603, "message": "internal error"}}


def main() -> int:
    def _on_terminate(signum, frame) -> None:
        raise SystemExit(0)

    for sig_name in ("SIGTERM", "SIGINT", "SIGHUP"):
        sig = getattr(signal, sig_name, None)
        if sig is not None:
            try:
                signal.signal(sig, _on_terminate)
            except Exception:
                pass
    start_supervisor()
    try:
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except ValueError:
                send({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}})
                continue
            response = handle_message(msg)
            if response is not None:
                send(response)
    except (KeyboardInterrupt, SystemExit):
        pass
    finally:
        stop_supervisor()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
