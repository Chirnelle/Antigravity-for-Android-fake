"""PC-side Antigravity Plugins, Skills & Rules manager for bridge_server."""

from __future__ import annotations

import json
import os
import re
import shutil
import threading
import time
import urllib.request
import uuid
from pathlib import Path
from typing import Any

GEMINI_HOME = (Path.home() / ".gemini").resolve()
CONFIG_DIR = (GEMINI_HOME / "config").resolve()
PLUGINS_DIR = (CONFIG_DIR / "plugins").resolve()
SKILLS_DIR = (CONFIG_DIR / "skills").resolve()
RULES_DIR = (CONFIG_DIR / "rules").resolve()
CONFIG_JSON = CONFIG_DIR / "config.json"
STATE_FILE = CONFIG_DIR / ".remote_plugins_state.json"

SLUG_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")
SECRET_NAME_RE = re.compile(r"(secret|token|key|cred|password|\.env|auth)", re.IGNORECASE)
MAX_EDIT_BYTES = 128 * 1024
_LOCK = threading.RLock()
_LS_PLUGINS_CACHE: dict[str, Any] = {"at": 0.0, "data": None}
_LS_SIDECARS_CACHE: dict[str, Any] = {"at": 0.0, "data": None}
_LS_ENDPOINT_CACHE: dict[str, Any] = {"at": 0.0, "addr": "", "csrf": ""}
ASSET_EXTS = {".svg", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico"}
ASSET_MIME = {
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".webp": "image/webp",
    ".gif": "image/gif",
    ".ico": "image/x-icon",
}


def _probe_ls_candidate(opener: urllib.request.OpenerDirector, addr: str, csrf: str) -> bool:
    if not addr:
        return False
    req = urllib.request.Request(
        f"http://{addr}/exa.language_server_pb.LanguageServerService/GetSidecars",
        data=b"{}",
        headers={"Content-Type": "application/json", **({"x-codeium-csrf-token": csrf} if csrf else {})},
        method="POST",
    )
    try:
        with opener.open(req, timeout=0.5) as r:
            return r.status == 200
    except Exception:
        return False


def _discover_ls_endpoint(force: bool = False) -> tuple[str, str]:
    now = time.monotonic()
    if not force and now - _LS_ENDPOINT_CACHE["at"] < 20.0 and _LS_ENDPOINT_CACHE["addr"]:
        return _LS_ENDPOINT_CACHE["addr"], _LS_ENDPOINT_CACHE["csrf"]
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    env_addr = os.environ.get("ANTIGRAVITY_LS_ADDRESS", "").strip()
    env_csrf = os.environ.get("ANTIGRAVITY_CSRF_TOKEN", "").strip()
    if env_addr and env_csrf and _probe_ls_candidate(opener, env_addr, env_csrf):
        _LS_ENDPOINT_CACHE["at"] = now
        _LS_ENDPOINT_CACHE["addr"] = env_addr
        _LS_ENDPOINT_CACHE["csrf"] = env_csrf
        return env_addr, env_csrf
    addr, csrf = env_addr or "localhost:5387", env_csrf
    daemon_dir = GEMINI_HOME / "antigravity" / "daemon"
    if daemon_dir.is_dir():
        try:
            hubs = sorted(daemon_dir.glob("hub_*.json"), key=lambda p: p.stat().st_mtime, reverse=True)[:12]
            for hf in hubs:
                try:
                    info = json.loads(hf.read_text(encoding="utf-8"))
                    port = info.get("httpPort") or info.get("port")
                    tok = str(info.get("csrfToken") or "").strip()
                    if not port or not tok:
                        continue
                    cand_addr = f"127.0.0.1:{int(port)}"
                    if _probe_ls_candidate(opener, cand_addr, tok):
                        addr, csrf = cand_addr, tok
                        break
                except Exception:
                    continue
        except Exception:
            pass
    _LS_ENDPOINT_CACHE["at"] = now
    _LS_ENDPOINT_CACHE["addr"] = addr
    _LS_ENDPOINT_CACHE["csrf"] = csrf
    return addr, csrf


def _call_ls_rpc(method: str, payload: dict[str, Any] | None = None, timeout: float = 0.8) -> dict[str, Any] | None:
    cache = _LS_PLUGINS_CACHE if method == "GetAllPlugins" else (_LS_SIDECARS_CACHE if method == "GetSidecars" else None)
    if cache is not None:
        now = time.monotonic()
        if now - cache["at"] < 5.0 and cache["data"] is not None:
            return cache["data"]
    body = json.dumps(payload or {}).encode("utf-8")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    res = None
    for attempt in range(2):
        addr, csrf = _discover_ls_endpoint(force=(attempt > 0))
        url = f"http://{addr}/exa.language_server_pb.LanguageServerService/{method}"
        headers = {"Content-Type": "application/json"}
        if csrf:
            headers["x-codeium-csrf-token"] = csrf
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with opener.open(req, timeout=timeout) as resp:
                if resp.status == 200:
                    res = json.loads(resp.read().decode("utf-8") or "{}")
                    break
        except Exception:
            res = None
            _LS_ENDPOINT_CACHE["at"] = 0.0
    if cache is not None:
        cache["at"] = time.monotonic()
        cache["data"] = res
    return res


def _read_state() -> dict[str, Any]:
    with _LOCK:
        try:
            if STATE_FILE.is_file():
                data = json.loads(STATE_FILE.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return data
        except Exception:
            pass
        return {}


def _write_state(state: dict[str, Any]) -> None:
    with _LOCK:
        CONFIG_DIR.mkdir(parents=True, exist_ok=True)
        tmp = STATE_FILE.with_suffix(f".{uuid.uuid4().hex[:6]}.tmp")
        tmp.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(STATE_FILE)


def _read_config_json() -> dict[str, Any]:
    return _read_json(CONFIG_JSON)


def _write_config_json(cfg: dict[str, Any]) -> None:
    with _LOCK:
        CONFIG_DIR.mkdir(parents=True, exist_ok=True)
        tmp = CONFIG_JSON.with_suffix(f".{uuid.uuid4().hex[:6]}.tmp")
        tmp.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        tmp.replace(CONFIG_JSON)


def _is_safe_gemini_path(p: Path) -> bool:
    try:
        rp = p.resolve()
    except Exception:
        return False
    if rp == GEMINI_HOME or GEMINI_HOME not in rp.parents:
        return False
    if SECRET_NAME_RE.search(rp.name):
        return False
    return True


def _resolve_rel_path(rel_path: str) -> Path | None:
    raw = str(rel_path or "").strip().replace("\\", "/")
    if not raw or raw.startswith("/") or ".." in raw.split("/"):
        return None
    target = (GEMINI_HOME / raw).resolve()
    if not _is_safe_gemini_path(target):
        return None
    return target


def _rel_str(p: Path) -> str:
    return p.resolve().relative_to(GEMINI_HOME).as_posix()


def _parse_frontmatter(text: str) -> dict[str, str]:
    meta: dict[str, str] = {}
    if not text.startswith("---"):
        return meta
    parts = text.split("---", 2)
    if len(parts) < 3:
        return meta
    for line in parts[1].splitlines():
        if ":" in line:
            k, v = line.split(":", 1)
            meta[k.strip().lower()] = v.strip().strip('"').strip("'")
    return meta


def _read_text(p: Path, limit: int = MAX_EDIT_BYTES) -> str:
    try:
        data = p.read_bytes()[:limit]
        return data.decode("utf-8", errors="replace")
    except Exception:
        return ""


def _read_json(p: Path) -> dict[str, Any]:
    try:
        if p.is_file():
            obj = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(obj, dict):
                return obj
    except Exception:
        pass
    return {}


def _est_tokens(text: str) -> int:
    if not text:
        return 0
    return max(1, (len(text.encode("utf-8")) + 3) // 4)


def _extract_mcp_servers(entry: Path, ls_info: dict[str, Any]) -> list[dict[str, Any]]:
    servers: list[dict[str, Any]] = []
    seen: set[str] = set()
    for ms in (ls_info.get("mcpServers") or []):
        if not isinstance(ms, dict):
            continue
        orig = str(ms.get("originalServerName") or ms.get("serverName") or "").strip()
        if not orig or orig in seen:
            continue
        seen.add(orig)
        tc = ms.get("toolConfig") if isinstance(ms.get("toolConfig"), dict) else {}
        tools = sorted(str(k) for k in tc.keys())
        servers.append({
            "name": orig,
            "serverName": str(ms.get("serverName") or orig),
            "connected": True,
            "toolCount": len(tools),
            "tools": tools,
        })
    mcp_file = entry / "mcp_config.json"
    if mcp_file.is_file():
        cfg = _read_json(mcp_file)
        mcp_map = cfg.get("mcpServers") if isinstance(cfg.get("mcpServers"), dict) else {}
        for s_name, s_def in mcp_map.items():
            if not isinstance(s_def, dict):
                continue
            tools_dict = s_def.get("tools") if isinstance(s_def.get("tools"), dict) else {}
            tools_from_cfg = sorted(str(k) for k in tools_dict.keys())
            existing = next((s for s in servers if s["name"] == s_name), None)
            if existing is not None:
                if not existing["tools"] and tools_from_cfg:
                    existing["tools"] = tools_from_cfg
                    existing["toolCount"] = len(tools_from_cfg)
            else:
                servers.append({
                    "name": str(s_name),
                    "serverName": str(s_name),
                    "connected": False,
                    "toolCount": len(tools_from_cfg),
                    "tools": tools_from_cfg,
                })
    return servers


def list_inventory(force: bool = False) -> dict[str, Any]:
    if force:
        _LS_PLUGINS_CACHE["at"] = 0.0
        _LS_SIDECARS_CACHE["at"] = 0.0
    ls_resp = _call_ls_rpc("GetAllPlugins", {})
    sc_resp = _call_ls_rpc("GetSidecars", {})
    ls_by_dir: dict[str, dict[str, Any]] = {}
    if isinstance(ls_resp, dict):
        for entry in ls_resp.get("plugins") or []:
            if not isinstance(entry, dict):
                continue
            p_str = str(entry.get("path") or "").replace("\\", "/").rstrip("/")
            dir_name = p_str.rsplit("/", 1)[-1] if p_str else str(entry.get("name") or "")
            if dir_name:
                ls_by_dir[dir_name] = entry

    sidecars_by_plugin: dict[str, list[dict[str, Any]]] = {}
    top_ui_plugins: list[dict[str, Any]] = []
    seen_ui_ids: set[str] = set()
    if isinstance(sc_resp, dict):
        for sc in sc_resp.get("sidecars") or []:
            if not isinstance(sc, dict):
                continue
            cfg = sc.get("config") if isinstance(sc.get("config"), dict) else {}
            if not (cfg.get("hasWebUi") or cfg.get("uiConfig")):
                continue
            sid = str(sc.get("sidecarId") or "").strip()
            if not sid or sid in seen_ui_ids:
                continue
            seen_ui_ids.add(sid)
            p_path = str(sc.get("pluginPath") or "").replace("\\", "/").rstrip("/")
            p_dir = p_path.rsplit("/", 1)[-1] if p_path else (sid.split("/", 1)[0] if "/" in sid else "")
            ui_cfg = cfg.get("uiConfig") if isinstance(cfg.get("uiConfig"), dict) else {}
            views = ui_cfg.get("views") if isinstance(ui_cfg.get("views"), list) else []
            v_title = str(views[0].get("title") or "") if views and isinstance(views[0], dict) else ""
            v_path = str(views[0].get("path") or "/") if views and isinstance(views[0], dict) else "/"
            title = v_title or str(ui_cfg.get("displayName") or cfg.get("displayName") or sid)
            status = str(sc.get("status") or "")
            running = status == "SIDECAR_STATUS_RUNNING" and bool(sc.get("baseUrl"))
            proxy_path = "/ui-plugin/agy-powertools/dashboard/" if sid == "agy-powertools/inspector" else f"/ui-plugin/{sid}/"
            ui_item = {
                "id": sid,
                "sidecarId": sid,
                "pluginId": p_dir,
                "title": title,
                "description": str(cfg.get("description") or ""),
                "status": status,
                "running": running,
                "viewPath": v_path,
                "proxyPath": proxy_path,
                "logoAssetPath": "",
                "logoUrl": "",
            }
            if p_dir:
                sidecars_by_plugin.setdefault(p_dir, []).append(ui_item)
            if running:
                top_ui_plugins.append(ui_item)

    state = _read_state()
    cfg_plugins = _read_config_json().get("plugins")
    if not isinstance(cfg_plugins, dict):
        cfg_plugins = {}
    plugins_out: list[dict[str, Any]] = []
    skills_out: list[dict[str, Any]] = []
    rules_out: list[dict[str, Any]] = []

    # 1. Plugins under ~/.gemini/config/plugins/*
    if PLUGINS_DIR.is_dir():
        for entry in sorted(PLUGINS_DIR.iterdir(), key=lambda x: x.name.lower()):
            if not entry.is_dir() or entry.name.startswith("."):
                continue
            dir_name = entry.name
            pj = entry / "plugin.json"
            meta = _read_json(pj)
            ls_info = ls_by_dir.get(dir_name) or {}
            cfg_entry = cfg_plugins.get(dir_name) if isinstance(cfg_plugins.get(dir_name), dict) else {}
            if "enabled" in cfg_entry:
                disabled = not bool(cfg_entry.get("enabled"))
            elif "disabled" in ls_info:
                disabled = bool(ls_info.get("disabled"))
            else:
                disabled = bool(state.get(f"disabled:{dir_name}", False))
            is_builtin = bool(ls_info.get("isBuiltin", False))

            # Resolve logo (local asset vs remote URL)
            raw_logo = str(meta.get("logo") or ls_info.get("logo") or "").strip()
            logo_asset_path = ""
            logo_url = ""
            if raw_logo.startswith(("http://", "https://")):
                logo_url = raw_logo
            elif raw_logo:
                lp = (entry / raw_logo).resolve()
                if lp.is_file() and _is_safe_gemini_path(lp) and lp.suffix.lower() in ASSET_EXTS:
                    logo_asset_path = _rel_str(lp)

            # Attach plugin logo to its UI plugins
            p_ui_plugins = sidecars_by_plugin.get(dir_name, [])
            for u in p_ui_plugins:
                u["logoAssetPath"] = logo_asset_path
                u["logoUrl"] = logo_url

            # README discovery
            readme_rel = ""
            readme_variants: list[dict[str, str]] = []
            for cand_name in ("README.md", "readme.md", "README.zh-CN.md", "README_EN.md"):
                cand = entry / cand_name
                if cand.is_file() and _is_safe_gemini_path(cand):
                    rel = _rel_str(cand)
                    if not readme_rel:
                        readme_rel = rel
                    readme_variants.append({"name": cand.name, "relPath": rel})

            suggested = meta.get("suggestedPrompts") or ls_info.get("suggestedPrompts") or []
            if not isinstance(suggested, list):
                suggested = []
            suggested_clean = [str(x).strip() for x in suggested if str(x).strip()][:5]

            p_skills: list[dict[str, Any]] = []
            skills_tokens = 0
            breakdown: list[dict[str, Any]] = []
            s_dir = entry / "skills"
            if s_dir.is_dir():
                for sk in sorted(s_dir.iterdir(), key=lambda x: x.name.lower()):
                    if sk.is_dir():
                        sm = sk / "SKILL.md"
                        if not sm.is_file():
                            sm = sk / "skill.md"
                        if sm.is_file() and _is_safe_gemini_path(sm):
                            fm = _parse_frontmatter(_read_text(sm, 4096))
                            s_name = fm.get("name") or sk.name
                            s_desc = fm.get("description") or ""
                            tok = _est_tokens(f"{s_name}: {s_desc}")
                            skills_tokens += tok
                            breakdown.append({"kind": "skill", "name": s_name, "tokens": tok})
                            item = {
                                "id": f"{dir_name}/{sk.name}",
                                "name": s_name,
                                "description": s_desc,
                                "plugin": dir_name,
                                "scope": dir_name,
                                "relPath": _rel_str(sm),
                                "editable": True,
                            }
                            p_skills.append(item)
                            skills_out.append(item)

            p_rules: list[dict[str, Any]] = []
            rules_tokens = 0
            r_dir = entry / "rules"
            if r_dir.is_dir():
                for rf in sorted(r_dir.glob("*.md"), key=lambda x: x.name.lower()):
                    if rf.is_file() and _is_safe_gemini_path(rf):
                        tok = _est_tokens(_read_text(rf, 65536))
                        rules_tokens += tok
                        breakdown.append({"kind": "rule", "name": rf.name, "tokens": tok})
                        item = {
                            "id": f"{dir_name}/rules/{rf.name}",
                            "name": f"{dir_name} · {rf.name}",
                            "plugin": dir_name,
                            "scope": dir_name,
                            "relPath": _rel_str(rf),
                            "bytes": rf.stat().st_size,
                            "editable": True,
                        }
                        p_rules.append(item)
                        rules_out.append(item)

            mcp_servers = _extract_mcp_servers(entry, ls_info)
            mcp_tokens = 0
            for ms in mcp_servers:
                t_cnt = int(ms.get("toolCount") or 0)
                if t_cnt > 0:
                    tok = t_cnt * 65
                    mcp_tokens += tok
                    breakdown.append({"kind": "mcp", "name": f"{ms['name']} ({t_cnt} tools)", "tokens": tok})

            total_tokens = skills_tokens + rules_tokens + mcp_tokens
            budget = 20000
            pct = round((total_tokens / budget) * 100.0, 1) if budget > 0 else 0.0

            has_mcp = (entry / "mcp_config.json").is_file() or bool(mcp_servers)
            has_hooks = (entry / "hooks.json").is_file()
            disp_name = str(meta.get("displayName") or ls_info.get("displayName") or meta.get("name") or dir_name)
            plugins_out.append({
                "id": dir_name,
                "name": disp_name,
                "rawName": str(meta.get("name") or dir_name),
                "description": str(meta.get("description") or ls_info.get("description") or ""),
                "version": str(meta.get("version") or ls_info.get("version") or ""),
                "enabled": not disabled,
                "isBuiltin": is_builtin,
                "builtin": is_builtin,
                "logoAssetPath": logo_asset_path,
                "logoUrl": logo_url,
                "readmeRelPath": readme_rel,
                "readmeVariants": readme_variants,
                "suggestedPrompts": suggested_clean,
                "pluginJsonRelPath": _rel_str(pj) if pj.is_file() else "",
                "manifestRelPath": _rel_str(pj) if pj.is_file() else "",
                "mcpRelPath": _rel_str(entry / "mcp_config.json") if (entry / "mcp_config.json").is_file() else "",
                "hooksRelPath": _rel_str(entry / "hooks.json") if has_hooks else "",
                "skillCount": len(p_skills),
                "ruleCount": len(p_rules),
                "hasMcp": has_mcp,
                "hasHooks": has_hooks,
                "skills": p_skills,
                "rules": p_rules,
                "uiPlugins": p_ui_plugins,
                "mcpServers": mcp_servers,
                "contextUsage": {
                    "tokens": total_tokens,
                    "budget": budget,
                    "percent": pct,
                    "skillsTokens": skills_tokens,
                    "rulesTokens": rules_tokens,
                    "mcpTokens": mcp_tokens,
                    "breakdown": breakdown,
                },
            })

    # 2. Standalone Skills under ~/.gemini/config/skills/*
    if SKILLS_DIR.is_dir():
        for sk in sorted(SKILLS_DIR.iterdir(), key=lambda x: x.name.lower()):
            if not sk.is_dir() or sk.name.startswith("."):
                continue
            sm = sk / "SKILL.md"
            if not sm.is_file():
                sm = sk / "skill.md"
            if sm.is_file() and _is_safe_gemini_path(sm):
                fm = _parse_frontmatter(_read_text(sm, 4096))
                skills_out.insert(0, {
                    "id": sk.name,
                    "name": fm.get("name") or sk.name,
                    "description": fm.get("description") or "",
                    "plugin": "",
                    "scope": "global",
                    "relPath": _rel_str(sm),
                    "editable": True,
                })

    # 3. Global Rules (~/.gemini/GEMINI.md, ~/.gemini/config/AGENTS.md, ~/.gemini/config/rules/*.md)
    global_candidates = [
        GEMINI_HOME / "GEMINI.md",
        CONFIG_DIR / "GEMINI.md",
        CONFIG_DIR / "AGENTS.md",
    ]
    if RULES_DIR.is_dir():
        global_candidates.extend(sorted(RULES_DIR.glob("*.md"), key=lambda x: x.name.lower()))
    seen_rules: set[str] = set()
    for rf in global_candidates:
        if rf.is_file() and _is_safe_gemini_path(rf):
            rel = _rel_str(rf)
            if rel in seen_rules:
                continue
            seen_rules.add(rel)
            is_protected = rf.name.lower() in ("gemini.md", "agents.md") and rf.parent in (GEMINI_HOME, CONFIG_DIR)
            rules_out.insert(0, {
                "id": rel,
                "name": rf.name if rf.parent != RULES_DIR else f"rules/{rf.name}",
                "plugin": "",
                "scope": "global",
                "protected": is_protected,
                "relPath": rel,
                "bytes": rf.stat().st_size,
                "editable": True,
            })

    return {
        "ok": True,
        "lsConnected": ls_resp is not None,
        "plugins": plugins_out,
        "skills": skills_out,
        "rules": rules_out,
        "uiPlugins": top_ui_plugins,
    }


def read_asset_bytes(rel_path: str) -> tuple[bytes, str] | None:
    target = _resolve_rel_path(rel_path)
    if target is None or not target.is_file():
        return None
    ext = target.suffix.lower()
    if ext not in ASSET_EXTS:
        return None
    if target.stat().st_size > 2 * 1024 * 1024:
        return None
    return target.read_bytes(), ASSET_MIME.get(ext, "application/octet-stream")


def resolve_ui_plugin_base_url(sidecar_id: str) -> str | None:
    sid = str(sidecar_id or "").strip().strip("/")
    if not sid:
        return None
    sc_resp = _call_ls_rpc("GetSidecars", {})
    if not isinstance(sc_resp, dict):
        return None
    for sc in sc_resp.get("sidecars") or []:
        if not isinstance(sc, dict):
            continue
        if str(sc.get("sidecarId") or "").strip() == sid:
            base = str(sc.get("baseUrl") or "").strip()
            if base.startswith(("http://127.0.0.1:", "http://localhost:")):
                return base
    return None


def read_item_file(rel_path: str) -> dict[str, Any]:
    target = _resolve_rel_path(rel_path)
    if target is None or not target.is_file():
        return {"ok": False, "error": "not_found"}
    read_only = target.name.lower() in ("mcp_config.json", "hooks.json")
    return {
        "ok": True,
        "relPath": _rel_str(target),
        "name": target.name,
        "bytes": target.stat().st_size,
        "readOnly": read_only,
        "content": _read_text(target, MAX_EDIT_BYTES),
    }


def save_item_file(body: dict[str, Any]) -> dict[str, Any]:
    rel_path = str(body.get("relPath") or "").strip()
    content = str(body.get("content") or "")
    target = _resolve_rel_path(rel_path)
    if target is None:
        return {"ok": False, "error": "invalid_path"}
    if target.name.lower() in ("mcp_config.json", "hooks.json"):
        return {"ok": False, "error": "read_only_config"}
    if len(content.encode("utf-8")) > MAX_EDIT_BYTES:
        return {"ok": False, "error": "file_too_large"}
    if target.suffix.lower() == ".json":
        try:
            json.loads(content)
        except Exception:
            return {"ok": False, "error": "invalid_json"}
    with _LOCK:
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.is_file():
            try:
                shutil.copy2(target, target.with_suffix(target.suffix + ".bak"))
            except Exception:
                pass
        tmp = target.with_suffix(f".{uuid.uuid4().hex[:6]}.tmp")
        tmp.write_text(content, encoding="utf-8")
        tmp.replace(target)
    return {"ok": True, "relPath": _rel_str(target), "bytes": target.stat().st_size}


def create_item(body: dict[str, Any]) -> dict[str, Any]:
    kind = str(body.get("kind") or "").strip().lower()
    name = str(body.get("name") or "").strip()
    description = str(body.get("description") or "").strip()
    content = str(body.get("content") or "")
    slug = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")[:48]
    if not slug or not SLUG_RE.match(slug):
        return {"ok": False, "error": "invalid_name"}

    with _LOCK:
        if kind == "skill":
            target_dir = SKILLS_DIR / slug
            target_dir.mkdir(parents=True, exist_ok=True)
            sm = target_dir / "SKILL.md"
            if not content.strip():
                content = f"---\nname: {slug}\ndescription: {description or name}\n---\n\n# {name}\n\n"
            sm.write_text(content, encoding="utf-8")
            return {"ok": True, "kind": "skill", "id": slug, "relPath": _rel_str(sm)}

        if kind == "rule":
            RULES_DIR.mkdir(parents=True, exist_ok=True)
            rf = RULES_DIR / f"{slug}.md"
            if not content.strip():
                content = f"# {name}\n\n{description}\n"
            rf.write_text(content, encoding="utf-8")
            return {"ok": True, "kind": "rule", "id": _rel_str(rf), "relPath": _rel_str(rf)}

        if kind == "plugin":
            target_dir = PLUGINS_DIR / slug
            target_dir.mkdir(parents=True, exist_ok=True)
            (target_dir / "skills").mkdir(exist_ok=True)
            (target_dir / "rules").mkdir(exist_ok=True)
            pj = target_dir / "plugin.json"
            pj.write_text(
                json.dumps(
                    {
                        "name": name,
                        "version": "0.1.0",
                        "description": description or f"Local plugin {name}",
                    },
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
            return {"ok": True, "kind": "plugin", "id": slug, "relPath": _rel_str(pj)}

    return {"ok": False, "error": "invalid_kind"}


def toggle_plugin(body: dict[str, Any]) -> dict[str, Any]:
    pid = str(body.get("id") or "").strip()
    if not SLUG_RE.match(pid):
        return {"ok": False, "error": "invalid_id"}
    enabled = bool(body.get("enabled", True))
    with _LOCK:
        cfg = _read_config_json()
        plugins_map = cfg.get("plugins")
        if not isinstance(plugins_map, dict):
            plugins_map = {}
            cfg["plugins"] = plugins_map
        entry = plugins_map.get(pid)
        if not isinstance(entry, dict):
            entry = {}
            plugins_map[pid] = entry
        entry["enabled"] = enabled
        _write_config_json(cfg)
        state = _read_state()
        state[f"disabled:{pid}"] = not enabled
        _write_state(state)
        _LS_PLUGINS_CACHE["at"] = 0.0
    return {"ok": True, "id": pid, "enabled": enabled}


def delete_item(body: dict[str, Any]) -> dict[str, Any]:
    kind = str(body.get("kind") or "").strip().lower()
    rel_path = str(body.get("relPath") or "").strip()
    item_id = str(body.get("id") or "").strip()

    with _LOCK:
        if kind == "plugin":
            if not SLUG_RE.match(item_id):
                return {"ok": False, "error": "invalid_id"}
            target_dir = (PLUGINS_DIR / item_id).resolve()
            if target_dir.parent != PLUGINS_DIR or not target_dir.is_dir():
                return {"ok": False, "error": "not_found"}
            shutil.rmtree(target_dir, ignore_errors=True)
            return {"ok": True, "id": item_id}

        target = _resolve_rel_path(rel_path)
        if target is None or not target.exists():
            return {"ok": False, "error": "not_found"}
        if target.name.lower() in ("gemini.md", "agents.md") and target.parent in (GEMINI_HOME, CONFIG_DIR):
            return {"ok": False, "error": "cannot_delete_global_root_rule"}
        if kind == "skill" and target.parent.parent == SKILLS_DIR:
            shutil.rmtree(target.parent, ignore_errors=True)
        else:
            target.unlink(missing_ok=True)
        return {"ok": True, "relPath": rel_path}
