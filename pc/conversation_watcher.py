#!/usr/bin/env python3
"""Lightweight PC-side watcher that pushes FCM notifications when any
Antigravity conversation finishes a turn or waits for user choice.

Pure stdlib; uses mtime/size stat polling on brain/<cid>/.system_generated/logs/transcript.jsonl.
Gracefully no-ops if FCM credentials (pc/fcm-service-account.json) are not configured yet.
"""

from __future__ import annotations

import json
import os
import threading
import time
from pathlib import Path
from typing import Any

POLL_SECONDS = 3.0
IDLE_SETTLE_SECONDS = 5.0
TAIL_READ_BYTES = 16_384
MAX_BODY_CHARS = 140

_state_lock = threading.Lock()
_started = False
_stop_event = threading.Event()


def _extract_event_from_tail(transcript_path: Path) -> tuple[str, str]:
    """Return (event_type, snippet) from the tail of transcript.jsonl."""
    try:
        size = transcript_path.stat().st_size
        offset = max(0, size - TAIL_READ_BYTES)
        with transcript_path.open("rb") as fh:
            fh.seek(offset)
            raw = fh.read().decode("utf-8", errors="ignore")
    except Exception:
        return "done", ""

    lines = [ln.strip() for ln in raw.splitlines() if ln.strip()]
    event_type = "done"
    snippet = ""
    for line in reversed(lines):
        if not line.startswith("{"):
            continue
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if not isinstance(obj, dict):
            continue
        # Check planner tool calls for ask_question / user choice waits.
        tcs = obj.get("tool_calls") or obj.get("toolCalls") or []
        if isinstance(tcs, list):
            for tc in tcs:
                if not isinstance(tc, dict):
                    continue
                name = str(tc.get("name") or "").lower()
                if "ask_question" in name or "confirm" in name or "approval" in name:
                    event_type = "choice"
                    break
        content = obj.get("content") or obj.get("text") or obj.get("message") or ""
        if isinstance(content, str):
            text = " ".join(content.strip().split())
            if text and not snippet:
                snippet = text[:MAX_BODY_CHARS]
        if snippet or event_type == "choice":
            break
    return event_type, snippet


def _push_event(cid: str, event_type: str, snippet: str) -> None:
    title = "Antigravity needs your input" if event_type == "choice" else "Antigravity finished task"
    body = snippet or (
        "Agent is waiting for your choice or approval."
        if event_type == "choice"
        else "A conversation finished running on your PC."
    )
    deep_link = f"https://antigravity.google.com/c/{cid}"
    try:
        import fcm_push
        fcm_push.push(
            title=title,
            body=body,
            using_pc=False,
            deep_link=deep_link,
            session_id=cid,
            event_type=event_type,
        )
    except Exception:
        # Silently ignore when FCM service account / device token is not configured yet.
        pass


def _scan_transcripts(brain_dir: Path) -> dict[str, tuple[float, int, Path]]:
    found: dict[str, tuple[float, int, Path]] = {}
    if not brain_dir.is_dir():
        return found
    try:
        for entry in os.scandir(brain_dir):
            if not entry.is_dir():
                continue
            cid = entry.name.strip()
            if len(cid) < 8 or cid.startswith("."):
                continue
            tp = Path(entry.path) / ".system_generated" / "logs" / "transcript.jsonl"
            try:
                st = tp.stat()
            except OSError:
                continue
            found[cid] = (st.st_mtime, st.st_size, tp)
    except OSError:
        pass
    return found


def _watch_loop(data_dir: Path) -> None:
    brain_dir = data_dir / "brain"
    seen: dict[str, tuple[float, int]] = {}
    active: dict[str, tuple[float, int, float, Path]] = {}
    pushed_size: dict[str, int] = {}

    # Initial silent seed so restarting the bridge never spams old conversations.
    for cid, (mtime, size, _tp) in _scan_transcripts(brain_dir).items():
        seen[cid] = (mtime, size)
        pushed_size[cid] = size

    while not _stop_event.wait(POLL_SECONDS):
        now = time.time()
        current = _scan_transcripts(brain_dir)
        for cid, (mtime, size, tp) in current.items():
            prev = seen.get(cid)
            if prev is None or (mtime != prev[0] or size != prev[1]):
                seen[cid] = (mtime, size)
                active[cid] = (mtime, size, now, tp)
                continue
            act = active.get(cid)
            if act is None:
                continue
            _amtime, asize, last_change_at, atp = act
            if (now - last_change_at) >= IDLE_SETTLE_SECONDS:
                active.pop(cid, None)
                if pushed_size.get(cid) != asize and asize > 0:
                    pushed_size[cid] = asize
                    event_type, snippet = _extract_event_from_tail(atp)
                    threading.Thread(
                        target=_push_event,
                        args=(cid, event_type, snippet),
                        name=f"fcm-conv-{cid[:8]}",
                        daemon=True,
                    ).start()


def start_watcher(data_dir: Path) -> bool:
    """Start the background conversation watcher thread (idempotent)."""
    global _started
    with _state_lock:
        if _started:
            return False
        _started = True
        _stop_event.clear()
    t = threading.Thread(
        target=_watch_loop,
        args=(Path(data_dir),),
        name="conversation-fcm-watcher",
        daemon=True,
    )
    t.start()
    return True


def stop_watcher() -> None:
    _stop_event.set()
