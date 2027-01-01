"""PC-side Antigravity Automations (Sidecar schedule) manager for bridge_server."""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.request
import uuid
from pathlib import Path
from typing import Any

SIDECARS_DIR = Path.home() / ".gemini" / "config" / "sidecars"
STATE_FILE = SIDECARS_DIR / ".remote_automations_state.json"
LOGS_ROOT = Path.home() / ".gemini" / "antigravity" / "sidecar_data"
VALID_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")
CRON_5_RE = re.compile(r"^\S+\s+\S+\s+\S+\s+\S+\s+\S+$")
_STORE_LOCK = threading.RLock()
_LS_CACHE: dict[str, Any] = {"at": 0.0, "data": None}


def _ensure_dirs() -> None:
    SIDECARS_DIR.mkdir(parents=True, exist_ok=True)


def _read_state() -> dict[str, Any]:
    with _STORE_LOCK:
        try:
            if STATE_FILE.is_file():
                data = json.loads(STATE_FILE.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return data
        except Exception:
            pass
        return {}


def _write_state(state: dict[str, Any]) -> None:
    with _STORE_LOCK:
        _ensure_dirs()
        tmp = STATE_FILE.with_suffix(f".{uuid.uuid4().hex[:6]}.tmp")
        tmp.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(STATE_FILE)


def _call_ls_rpc(method: str, payload: dict[str, Any] | None = None, timeout: float = 0.6) -> dict[str, Any] | None:
    if method == "GetSidecars":
        now = time.monotonic()
        if now - _LS_CACHE["at"] < 5.0 and _LS_CACHE["data"] is not None:
            return _LS_CACHE["data"]
    try:
        import plugins_store
        res = plugins_store._call_ls_rpc(method, payload, timeout=timeout)
    except Exception:
        addr = os.environ.get("ANTIGRAVITY_LS_ADDRESS", "localhost:5387").strip() or "localhost:5387"
        csrf = os.environ.get("ANTIGRAVITY_CSRF_TOKEN", "").strip()
        url = f"http://{addr}/exa.language_server_pb.LanguageServerService/{method}"
        headers = {"Content-Type": "application/json"}
        if csrf:
            headers["x-codeium-csrf-token"] = csrf
        body = json.dumps(payload or {}).encode("utf-8")
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        res = None
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(req, timeout=timeout) as resp:
                if resp.status == 200:
                    res = json.loads(resp.read().decode("utf-8") or "{}")
        except Exception:
            res = None
    if method == "GetSidecars":
        _LS_CACHE["at"] = time.monotonic()
        _LS_CACHE["data"] = res
    return res


def _parse_args(args: list[str]) -> dict[str, Any]:
    cron_raw = str(args[0]).strip() if args else ""
    tz = ""
    cron = cron_raw
    if cron_raw.startswith("CRON_TZ="):
        parts = cron_raw.split(None, 1)
        tz = parts[0][len("CRON_TZ="):].strip()
        cron = parts[1].strip() if len(parts) > 1 else ""
    elif cron_raw.startswith("TZ="):
        parts = cron_raw.split(None, 1)
        tz = parts[0][len("TZ="):].strip()
        cron = parts[1].strip() if len(parts) > 1 else ""

    reuse = "--reuse-conversation" in args
    model = "flash"
    for a in args:
        if isinstance(a, str) and a.startswith("--model="):
            model = a.split("=", 1)[1].strip() or "flash"
            break
    prompt = ""
    if "--" in args:
        idx = args.index("--")
        if idx + 1 < len(args):
            prompt = str(args[idx + 1])
    elif len(args) >= 2:
        prompt = str(args[-1])

    return {
        "cron": cron,
        "timezone": tz or "Asia/Shanghai",
        "reuseConversation": reuse,
        "model": model,
        "prompt": prompt,
    }


def _build_args(cron: str, timezone: str, reuse: bool, model: str, prompt: str) -> list[str]:
    clean_cron = " ".join(cron.strip().split())
    clean_tz = timezone.strip() or "Asia/Shanghai"
    schedule_str = clean_cron if clean_cron.startswith(("CRON_TZ=", "TZ=")) else f"CRON_TZ={clean_tz} {clean_cron}"
    args = [schedule_str]
    if reuse:
        args.append("--reuse-conversation")
    args.extend(["agentapi", "new-conversation"])
    clean_model = model.strip()
    if clean_model and clean_model != "flash":
        args.append(f"--model={clean_model}")
    args.extend(["--", prompt.strip()])
    return args


def _slugify(name: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")[:40]
    suffix = uuid.uuid4().hex[:6]
    return f"{slug}-{suffix}" if slug else f"auto-{suffix}"


def list_automations() -> dict[str, Any]:
    _ensure_dirs()
    state = _read_state()
    ls_resp = _call_ls_rpc("GetSidecars", {})
    ls_connected = ls_resp is not None
    ls_map: dict[str, dict[str, Any]] = {}
    if isinstance(ls_resp, dict):
        for entry in ls_resp.get("sidecars") or []:
            if isinstance(entry, dict) and entry.get("sidecarId"):
                ls_map[str(entry["sidecarId"])] = entry

    items: list[dict[str, Any]] = []
    seen: set[str] = set()
    for child in sorted(SIDECARS_DIR.iterdir()) if SIDECARS_DIR.exists() else []:
        if not child.is_dir():
            continue
        cfg_file = child / "sidecar.json"
        if not cfg_file.is_file():
            continue
        try:
            cfg = json.loads(cfg_file.read_text(encoding="utf-8"))
        except Exception:
            continue
        if cfg.get("builtin") != "schedule":
            continue
        sid = child.name
        seen.add(sid)
        parsed = _parse_args(cfg.get("args") or [])
        ls_entry = ls_map.get(sid) or {}
        user_cfg = ls_entry.get("userConfig") if isinstance(ls_entry.get("userConfig"), dict) else {}
        local_meta = state.get(sid) if isinstance(state.get(sid), dict) else {}
        enabled = bool(user_cfg.get("enabled")) if "enabled" in user_cfg else bool(local_meta.get("enabled", False))
        perms = cfg.get("agent_permissions") if isinstance(cfg.get("agent_permissions"), dict) else {}
        uris = perms.get("workspace_uris") if isinstance(perms.get("workspace_uris"), list) else []
        items.append({
            "id": sid,
            "engine": "pc",
            "displayName": str(cfg.get("display_name") or sid),
            "description": str(cfg.get("description") or ""),
            "cron": parsed["cron"],
            "timezone": parsed["timezone"],
            "model": parsed["model"],
            "reuseConversation": parsed["reuseConversation"],
            "prompt": parsed["prompt"],
            "workspaceUri": str(uris[0]) if uris else "",
            "enabled": enabled,
            "status": str(ls_entry.get("status") or ("enabled" if enabled else "disabled")),
            "lastError": str(ls_entry.get("lastError") or local_meta.get("lastError") or ""),
            "lastRunAt": int(ls_entry.get("startTimeMs") or local_meta.get("lastRunAt") or 0),
            "readOnly": False,
        })

    # Include plugin-provided scheduled sidecars discovered by LS.
    for sid, ls_entry in ls_map.items():
        if sid in seen:
            continue
        user_cfg = ls_entry.get("userConfig") if isinstance(ls_entry.get("userConfig"), dict) else {}
        items.append({
            "id": sid,
            "engine": "pc",
            "displayName": str(ls_entry.get("displayName") or sid),
            "description": str(ls_entry.get("description") or ""),
            "cron": "",
            "timezone": "Asia/Shanghai",
            "model": "flash",
            "reuseConversation": False,
            "prompt": "",
            "workspaceUri": "",
            "enabled": bool(user_cfg.get("enabled", False)),
            "status": str(ls_entry.get("status") or "disabled"),
            "lastError": str(ls_entry.get("lastError") or ""),
            "lastRunAt": int(ls_entry.get("startTimeMs") or 0),
            "readOnly": bool(ls_entry.get("pluginPath")),
        })

    return {"ok": True, "lsConnected": ls_connected, "items": items}


def create_automation(body: dict[str, Any]) -> dict[str, Any]:
    _ensure_dirs()
    display_name = str(body.get("displayName") or "").strip()
    prompt = str(body.get("prompt") or "").strip()
    cron = " ".join(str(body.get("cron") or "0 9 * * *").strip().split())
    timezone = str(body.get("timezone") or "Asia/Shanghai").strip() or "Asia/Shanghai"
    model = str(body.get("model") or "flash").strip() or "flash"
    reuse = bool(body.get("reuseConversation", False))
    description = str(body.get("description") or "").strip()
    workspace_uri = str(body.get("workspaceUri") or "").strip()
    enabled = bool(body.get("enabled", False))

    if not display_name:
        return {"ok": False, "error": "display_name_required"}
    if not prompt:
        return {"ok": False, "error": "prompt_required"}
    bare_cron = cron.split(None, 1)[1] if cron.startswith(("CRON_TZ=", "TZ=")) and " " in cron else cron
    if not CRON_5_RE.match(bare_cron):
        return {"ok": False, "error": "invalid_cron"}

    sid = _slugify(display_name)
    target_dir = SIDECARS_DIR / sid
    target_dir.mkdir(parents=True, exist_ok=True)
    cfg: dict[str, Any] = {
        "builtin": "schedule",
        "args": _build_args(cron, timezone, reuse, model, prompt),
        "restart_policy": "always",
        "display_name": display_name,
        "description": description or f"{cron} ({timezone})",
    }
    if workspace_uri:
        cfg["agent_permissions"] = {"workspace_uris": [workspace_uri]}
    tmp = target_dir / "sidecar.json.tmp"
    tmp.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(target_dir / "sidecar.json")

    with _STORE_LOCK:
        state = _read_state()
        state[sid] = {"enabled": enabled, "createdAt": int(time.time() * 1000), "lastRunAt": 0, "lastError": ""}
        _write_state(state)
    return {"ok": True, "id": sid}


def update_automation(body: dict[str, Any]) -> dict[str, Any]:
    sid = str(body.get("id") or "").strip()
    if not VALID_ID_RE.match(sid):
        return {"ok": False, "error": "invalid_id"}
    cfg_file = SIDECARS_DIR / sid / "sidecar.json"
    if not cfg_file.is_file():
        return {"ok": False, "error": "not_found"}

    display_name = str(body.get("displayName") or "").strip()
    prompt = str(body.get("prompt") or "").strip()
    cron = " ".join(str(body.get("cron") or "0 9 * * *").strip().split())
    timezone = str(body.get("timezone") or "Asia/Shanghai").strip() or "Asia/Shanghai"
    model = str(body.get("model") or "flash").strip() or "flash"
    reuse = bool(body.get("reuseConversation", False))
    description = str(body.get("description") or "").strip()
    workspace_uri = str(body.get("workspaceUri") or "").strip()

    if not display_name:
        return {"ok": False, "error": "display_name_required"}
    if not prompt:
        return {"ok": False, "error": "prompt_required"}
    bare_cron = cron.split(None, 1)[1] if cron.startswith(("CRON_TZ=", "TZ=")) and " " in cron else cron
    if not CRON_5_RE.match(bare_cron):
        return {"ok": False, "error": "invalid_cron"}

    with _STORE_LOCK:
        existing = json.loads(cfg_file.read_text(encoding="utf-8"))
        existing["builtin"] = "schedule"
        existing["restart_policy"] = "always"
        existing["display_name"] = display_name
        existing["description"] = description or f"{cron} ({timezone})"
        existing["args"] = _build_args(cron, timezone, reuse, model, prompt)
        if workspace_uri:
            perms = existing.get("agent_permissions") if isinstance(existing.get("agent_permissions"), dict) else {}
            perms["workspace_uris"] = [workspace_uri]
            existing["agent_permissions"] = perms
        tmp = cfg_file.with_suffix(f".{uuid.uuid4().hex[:6]}.tmp")
        tmp.write_text(json.dumps(existing, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(cfg_file)
    return {"ok": True, "id": sid}


def toggle_automation(body: dict[str, Any]) -> dict[str, Any]:
    sid = str(body.get("id") or "").strip()
    if not VALID_ID_RE.match(sid):
        return {"ok": False, "error": "invalid_id"}
    enabled = bool(body.get("enabled", False))
    with _STORE_LOCK:
        state = _read_state()
        entry = state.get(sid) if isinstance(state.get(sid), dict) else {}
        entry["enabled"] = enabled
        state[sid] = entry
        _write_state(state)
    _call_ls_rpc("SetSidecarEnabled", {"sidecarId": sid, "enabled": enabled}, timeout=1.5)
    return {"ok": True, "id": sid, "enabled": enabled}


def _notify_automation_started(sid: str, label: str = "") -> None:
    def _worker() -> None:
        try:
            import fcm_push
            fcm_push.push(
                title="Automation started",
                body=(f"Started: {label}" if label else f"Automation {sid} started"),
                using_pc=False,
                deep_link="",
                session_id=sid,
                event_type="automation_start",
            )
        except Exception:
            pass
    try:
        threading.Thread(target=_worker, name="auto-start-notify", daemon=True).start()
    except Exception:
        pass


def run_automation_now(body: dict[str, Any]) -> dict[str, Any]:
    sid = str(body.get("id") or "").strip()
    if not VALID_ID_RE.match(sid):
        return {"ok": False, "error": "invalid_id"}
    cfg_file = SIDECARS_DIR / sid / "sidecar.json"
    if not cfg_file.is_file():
        return {"ok": False, "error": "not_found"}

    try:
        _cfg_preview = json.loads(cfg_file.read_text(encoding="utf-8"))
        _auto_label = str(_cfg_preview.get("name") or _cfg_preview.get("displayName") or sid)
    except Exception:
        _auto_label = sid
    _notify_automation_started(sid, _auto_label)

    now_ms = int(time.time() * 1000)
    log_dir = LOGS_ROOT / sid / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_file = log_dir / "remote_runs.log"

    ls_run = _call_ls_rpc("RunSidecar", {"sidecarId": sid}, timeout=2.5)
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    if ls_run is not None:
        with log_file.open("a", encoding="utf-8") as fh:
            fh.write(f"[{stamp}] Triggered via Language Server RunSidecar\n")
        state = _read_state()
        entry = state.get(sid) if isinstance(state.get(sid), dict) else {}
        entry["lastRunAt"] = now_ms
        entry["lastError"] = ""
        state[sid] = entry
        _write_state(state)
        return {"ok": True, "id": sid, "triggeredBy": "ls", "lastRunAt": now_ms}

    # Fallback: record manual run trigger & attempt agy CLI if available on PATH.
    cfg = json.loads(cfg_file.read_text(encoding="utf-8"))
    parsed = _parse_args(cfg.get("args") or [])
    agy_bin = shutil.which("agy")
    note = "Language Server offline; queued log entry"
    if agy_bin and parsed["prompt"]:
        try:
            subprocess.Popen(
                [agy_bin, "chat", "--prompt", parsed["prompt"]],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            note = "Triggered via local agy CLI"
        except Exception as exc:
            note = f"agy CLI launch failed: {exc.__class__.__name__}"
    with log_file.open("a", encoding="utf-8") as fh:
        fh.write(f"[{stamp}] {note}\n")
    state = _read_state()
    entry = state.get(sid) if isinstance(state.get(sid), dict) else {}
    entry["lastRunAt"] = now_ms
    state[sid] = entry
    _write_state(state)
    return {"ok": True, "id": sid, "triggeredBy": "cli" if agy_bin else "recorded", "note": note, "lastRunAt": now_ms}


def get_automation_logs(sidecar_id: str) -> dict[str, Any]:
    sid = sidecar_id.strip()
    if not VALID_ID_RE.match(sid):
        return {"ok": False, "error": "invalid_id"}
    lines: list[str] = []
    ls_logs = _call_ls_rpc("GetSidecarLogs", {"sidecarId": sid, "tailLines": 80}, timeout=2.0)
    if isinstance(ls_logs, dict):
        raw = ls_logs.get("logs") or ls_logs.get("content") or ""
        if isinstance(raw, str) and raw.strip():
            lines.extend(raw.splitlines()[-80:])
    log_file = LOGS_ROOT / sid / "logs" / "remote_runs.log"
    if log_file.is_file():
        try:
            lines.extend(log_file.read_text(encoding="utf-8", errors="replace").splitlines()[-40:])
        except Exception:
            pass
    return {"ok": True, "id": sid, "logs": "\n".join(lines[-100:])}


def delete_automation(body: dict[str, Any]) -> dict[str, Any]:
    sid = str(body.get("id") or "").strip()
    if not VALID_ID_RE.match(sid):
        return {"ok": False, "error": "invalid_id"}
    target_dir = (SIDECARS_DIR / sid).resolve()
    if target_dir.parent != SIDECARS_DIR.resolve() or not target_dir.is_dir():
        return {"ok": False, "error": "not_found"}
    shutil.rmtree(target_dir, ignore_errors=True)
    state = _read_state()
    if sid in state:
        del state[sid]
        _write_state(state)
    return {"ok": True, "id": sid}
