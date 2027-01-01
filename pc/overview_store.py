"""Load a compact Antigravity conversation overview for bridge_server.

Parses the ACTUAL ``transcript.jsonl`` schema used by Antigravity brains:
each line is JSON with ``type`` (``USER_INPUT``, ``PLANNER_RESPONSE``,
``GENERIC``, ``SYSTEM_MESSAGE``), ``status``, ``created_at``, and optional
``content`` / ``exit_code`` / ``tool_calls``.
"""

from __future__ import annotations

import json
import os
import re
import time
from datetime import datetime
from typing import Any, Callable

ANTIGRAVITY_DIR = os.path.join(os.path.expanduser("~"), ".gemini", "antigravity")

_OVERVIEW_CACHE: dict[str, tuple[float, int, dict]] = {}

_BG_TASK_RE = re.compile(r'Task id "([^"]+)"')
_BG_DONE_RE = re.compile(r'Task id "([^"]+)"\s+(?:finished|canceled|killed|failed)')


def _parse_iso_ts(val: str) -> float:
    try:
        return datetime.fromisoformat(val.replace("Z", "+00:00")).timestamp()
    except Exception:
        return 0.0


def _friendly_tool_label(name: str, args: dict) -> str:
    if name in ("read_file", "edit_file", "write_file") and args.get("Path"):
        return os.path.basename(str(args["Path"]))
    if args.get("toolSummary"):
        return str(args["toolSummary"]).strip()[:56]
    if name == "run_command" and args.get("CommandLine"):
        return str(args["CommandLine"]).strip().splitlines()[0][:52]
    if name.startswith("mcp_"):
        return name.split("_", 2)[-1]
    return name


def _default_payload() -> dict:
    return {
        "ok": True,
        "cid": "",
        "agentState": "idle",
        "steps": [],
        "doneSteps": 0,
        "totalSteps": 0,
        "progress": 0.0,
        "toolCalls": [],
        "backgroundTasks": [],
        "artifacts": [],
        "focus": "",
        "elapsedSec": 0.0,
        "turnStartedAtMs": 0,
    }


def _parse_steps_from_tc(args: dict) -> list[dict]:
    raw = args.get("steps")
    if raw is None:
        return []
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except Exception:
            return []
    if not isinstance(raw, list):
        return []
    return [
        {"title": str(s.get("title", "")), "status": str(s.get("status", "pending"))}
        for s in raw
        if isinstance(s, dict)
    ]


def _scan_artifacts_from_brain(brain_dir: str) -> list[dict]:
    """Collect .md files directly under brain/<cid>/ as artifacts."""
    out: list[dict] = []
    seen: set[str] = set()
    try:
        names = os.listdir(brain_dir)
    except OSError:
        return out
    for name in sorted(names):
        if not name.endswith(".md"):
            continue
        full = os.path.join(brain_dir, name)
        if not os.path.isfile(full):
            continue
        key = os.path.basename(full)
        if key in seen:
            continue
        seen.add(key)
        try:
            mtime = os.path.getmtime(full)
        except OSError:
            mtime = 0.0
        out.append({"path": key, "fullPath": full, "modifiedAt": mtime})
    return out


def _walk_all_entries(entries: list[dict]) -> tuple[list[dict], str, dict[str, dict]]:
    """Walk ALL entries and return (steps, focus, bg_cmds).

    - steps: last update_steps snapshot as [{"title","status"}]
    - focus: last update_focus value
    - bg_cmds: {tid: {...}} tracked from GENERIC/SYSTEM_MESSAGE entries
    """
    steps: list[dict] = []
    focus = ""
    bg_cmds: dict[str, dict] = {}
    last_run_label = ""

    for e in entries:
        etype = e.get("type") or ""
        content = e.get("content") or ""

        if etype == "PLANNER_RESPONSE":
            for tc in e.get("tool_calls") or []:
                tc_name = tc.get("name") or ""
                tc_args = tc.get("args") or {}
                if not isinstance(tc_args, dict):
                    tc_args = {}
                if tc_name == "update_steps":
                    new_steps = _parse_steps_from_tc(tc_args)
                    if new_steps:
                        steps = new_steps
                elif tc_name == "update_focus":
                    focus = str(tc_args.get("focus") or "").strip()
                elif tc_name == "run_command":
                    # Remember the label for matching bg task start
                    cmd = str(tc_args.get("CommandLine") or "").strip()
                    last_run_label = cmd.splitlines()[0][:80] if cmd else tc_name

        elif etype == "GENERIC":
            # Background task start: Task id "..."
            m = _BG_TASK_RE.search(content)
            if m:
                tid = m.group(1)
                bg_cmds[tid] = {
                    "id": tid,
                    "title": last_run_label or tid,
                    "kind": "command",
                    "status": "running",
                    "stoppable": False,
                }

        elif etype == "SYSTEM_MESSAGE":
            # Background task completion
            m = _BG_DONE_RE.search(content)
            if m:
                tid = m.group(1)
                if tid in bg_cmds:
                    bg_cmds[tid]["status"] = "done"

    return steps, focus, bg_cmds


def _build_tool_calls_for_turn(turn_entries: list[dict]) -> list[dict]:
    """Build tool-call list for the current turn.

    Maintains a FIFO queue of pending tool calls from PLANNER_RESPONSE entries
    (skipping update_steps/update_focus), paired with subsequent GENERIC
    entries that represent tool results.
    """
    calls: list[dict] = []
    # FIFO queue: (name, label, call_ts)
    pending: list[tuple[str, str, float]] = []

    for e in turn_entries:
        etype = e.get("type") or ""
        ts = _parse_iso_ts(e.get("created_at") or "")
        ts_ms = int(ts * 1000) if ts else 0

        if etype == "PLANNER_RESPONSE":
            for tc in e.get("tool_calls") or []:
                tc_name = tc.get("name") or ""
                tc_args = tc.get("args") or {}
                if not isinstance(tc_args, dict):
                    tc_args = {}
                if tc_name in ("update_steps", "update_focus"):
                    continue
                label = _friendly_tool_label(tc_name, tc_args)
                pending.append((tc_name, label, ts))

        elif etype == "GENERIC":
            content = e.get("content") or ""
            # A GENERIC entry that is NOT a bg-task-start is a tool result.
            if _BG_TASK_RE.search(content):
                continue
            # Also skip system-like noise
            if pending:
                name, label, call_ts = pending.pop(0)
                call_ms = int(call_ts * 1000) if call_ts else 0
                dur = round((ts - call_ts), 2) if call_ts and ts else 0.0
                status = str(e.get("status") or "done").lower()
                if status == "running":
                    status = "running"
                elif status in ("error",):
                    status = "error"
                else:
                    status = "done"
                calls.append({
                    "name": name,
                    "label": label,
                    "status": status,
                    "durationSec": max(0.0, dur),
                    "callTs": call_ms,
                    "resultTs": ts_ms,
                })

    # Remaining pending calls are still running
    now_ms = int(time.time() * 1000)
    for name, label, call_ts in pending:
        call_ms = int(call_ts * 1000) if call_ts else 0
        dur = round((time.time() - call_ts), 2) if call_ts else 0.0
        calls.append({
            "name": name,
            "label": label,
            "status": "running",
            "durationSec": max(0.0, dur),
            "callTs": call_ms,
            "resultTs": 0,
        })

    return calls


def _find_current_turn(entries: list[dict]) -> list[dict]:
    """Return entries from the last USER_INPUT to end, or last 40 if none."""
    last_user_idx = -1
    for i in range(len(entries) - 1, -1, -1):
        if (entries[i].get("type") or "") == "USER_INPUT":
            last_user_idx = i
            break
    if last_user_idx >= 0:
        return entries[last_user_idx:]
    return entries[-40:]


def _determine_state(turn_calls: list[dict], bg_cmds: dict[str, dict],
                     turn_entries: list[dict], total: int, done: int) -> str:
    if any(tc.get("status") == "running" for tc in turn_calls):
        return "running"
    if any(t.get("status") == "running" for t in bg_cmds.values()):
        return "running"
    if turn_entries:
        last = turn_entries[-1]
        last_type = last.get("type") or ""
        last_status = str(last.get("status") or "").lower()
        if last_type == "USER_INPUT" and last_status != "done":
            return "thinking"
        if last_status == "running":
            return "running"
        if last_type == "PLANNER_RESPONSE" and last_status == "running":
            return "thinking"
    if total > 0 and done == total:
        return "done"
    return "idle"


def load_conversation_overview(cid: str, load_subagents_fn: Callable[[str, int], list] | None = None) -> dict:
    clean_cid = (cid or "").split("~")[-1].strip()
    if not clean_cid:
        return _default_payload()

    brain_dir = os.path.join(ANTIGRAVITY_DIR, "brain", clean_cid)
    transcript_path = os.path.join(brain_dir, ".system_generated", "logs", "transcript.jsonl")

    try:
        st = os.stat(transcript_path)
        mtime, size = st.st_mtime, st.st_size
    except OSError:
        if clean_cid in _OVERVIEW_CACHE:
            return _OVERVIEW_CACHE[clean_cid][2]
        return _default_payload()

    cached = _OVERVIEW_CACHE.get(clean_cid)
    if cached and cached[0] == mtime and cached[1] == size:
        result = dict(cached[2])
        if result.get("agentState") in ("running", "thinking") and result.get("turnStartedAtMs", 0) > 0:
            result["elapsedSec"] = round((time.time() * 1000 - result["turnStartedAtMs"]) / 1000.0, 2)
        if load_subagents_fn:
            try:
                result["backgroundTasks"] = load_subagents_fn(clean_cid, 20)
            except Exception:
                pass
        return result

    entries: list[dict] = []
    try:
        with open(transcript_path, "r", encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                except Exception:
                    continue
                if isinstance(obj, dict):
                    entries.append(obj)
    except OSError:
        entries = []

    # Walk ALL entries for steps, focus, background commands
    steps, focus, bg_cmds = _walk_all_entries(entries)

    # Count done steps (status == completed/done)
    done_steps = sum(
        1 for s in steps
        if s.get("status", "").lower() in ("completed", "done")
    )
    total_steps = len(steps)

    # Current turn
    turn_entries = _find_current_turn(entries)
    turn_started_ms = 0
    for e in turn_entries:
        ts = _parse_iso_ts(e.get("created_at") or "")
        if ts:
            turn_started_ms = int(ts * 1000)
            break

    # Tool calls for current turn
    tool_calls = _build_tool_calls_for_turn(turn_entries)

    # Background tasks: merge bg_cmds with subagents from DB
    bg_list: list[dict] = list(bg_cmds.values())
    if load_subagents_fn:
        try:
            subagents = load_subagents_fn(clean_cid, 20) or []
            bg_list.extend(subagents)
        except Exception:
            pass

    # Artifacts from brain/*.md
    artifacts = _scan_artifacts_from_brain(brain_dir)

    agent_state = _determine_state(tool_calls, bg_cmds, turn_entries, total_steps, done_steps)
    elapsed = round((time.time() * 1000 - turn_started_ms) / 1000.0, 2) if turn_started_ms else 0.0

    payload = {
        "ok": True,
        "cid": clean_cid,
        "agentState": agent_state,
        "steps": steps,
        "doneSteps": done_steps,
        "totalSteps": total_steps,
        "progress": (done_steps / total_steps) if total_steps > 0 else 0.0,
        "toolCalls": tool_calls,
        "backgroundTasks": bg_list,
        "artifacts": artifacts,
        "focus": focus,
        "elapsedSec": elapsed,
        "turnStartedAtMs": turn_started_ms,
    }

    _OVERVIEW_CACHE[clean_cid] = (mtime, size, dict(payload))
    return payload
