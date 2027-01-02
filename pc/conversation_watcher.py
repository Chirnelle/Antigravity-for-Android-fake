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


def _current_email_hash() -> str:
    """Active Antigravity account hash on this PC, or "" when closed/signed out/unknown."""
    try:
        import trust_store
        acct = trust_store.read_pc_active_account()
    except Exception:
        return ""
    if not acct.get("ag_running") or not acct.get("signed_in"):
        return ""
    return str(acct.get("email_hash") or "")


def _allowed_fcm_tokens() -> list[tuple[str, dict]]:
    """FCM tokens trusted for the currently signed-in PC account.

    Returns [] whenever Antigravity PC is closed or signed out: we must NEVER
    push while there is no active, authenticated account on this machine.
    """
    try:
        import fcm_push
        import trust_store
    except Exception:
        return []
    try:
        acct = trust_store.read_pc_active_account()
    except Exception:
        return []
    if not acct.get("ag_running") or not acct.get("signed_in") or not acct.get("email_hash"):
        return []
    email_hash = str(acct.get("email_hash") or "")
    session_id = str(acct.get("ag_session_id") or "")
    try:
        store = trust_store.TrustedDeviceStore(
            Path(__file__).resolve().parent / "trusted-devices.json"
        )
    except Exception:
        return []
    allowed: list[tuple[str, dict]] = []
    for tok in fcm_push.registered_tokens():
        try:
            ok = store.is_fcm_token_allowed(
                tok,
                email_hash,
                ag_running=True,
                current_ag_session_id=session_id,
            )
        except Exception:
            ok = False
        if ok:
            allowed.append((tok, {"email_hash": email_hash, "ag_session_id": session_id}))
    return allowed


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
    except Exception:
        return
    tokens = _allowed_fcm_tokens()
    if not tokens:
        return
    for tok, _meta in tokens:
        try:
            fcm_push.push(
                title=title,
                body=body,
                using_pc=False,
                deep_link=deep_link,
                session_id=cid,
                event_type=event_type,
                device_token=tok,
            )
        except Exception:
            # Silently ignore per-device failures (bad token, FCM not configured).
            continue


def _push_start(cid: str) -> None:
    """Silent data-only FCM message: the app refreshes list/status in the background, no notification."""
    try:
        import fcm_push
    except Exception:
        return
    tokens = _allowed_fcm_tokens()
    if not tokens:
        return
    for tok, _meta in tokens:
        try:
            fcm_push.push(
                title="",
                body="",
                using_pc=True,
                deep_link="",
                session_id=cid,
                event_type="task_start",
                device_token=tok,
            )
        except Exception:
            continue


def _push_account_changed(email_hash: str) -> None:
    """Silent data-only FCM message: the PC switched to a different signed-in account."""
    value = str(email_hash or "").strip()
    if not value:
        return
    try:
        import fcm_push
    except Exception:
        return
    tokens = _allowed_fcm_tokens()
    if not tokens:
        return
    for tok, _meta in tokens:
        try:
            fcm_push.push(
                title="",
                body="",
                using_pc=True,
                deep_link="",
                session_id="",
                event_type="account_changed",
                extra_data={"active_account_hash": value},
                device_token=tok,
            )
        except Exception:
            continue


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

    # Seed the active account so restarting the bridge never re-announces the current one.
    last_email_hash = _current_email_hash()

    while not _stop_event.wait(POLL_SECONDS):
        now = time.time()
        current = _scan_transcripts(brain_dir)
        for cid, (mtime, size, tp) in current.items():
            prev = seen.get(cid)
            if prev is None or (mtime != prev[0] or size != prev[1]):
                seen[cid] = (mtime, size)
                if cid not in active:
                    threading.Thread(
                        target=_push_start, args=(cid,), name=f"fcm-start-{cid[:8]}", daemon=True
                    ).start()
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

        # Announce account switches to allowed trusted devices (silent, data-only).
        cur_email_hash = _current_email_hash()
        if cur_email_hash and cur_email_hash != last_email_hash:
            last_email_hash = cur_email_hash
            threading.Thread(
                target=_push_account_changed,
                args=(cur_email_hash,),
                name="fcm-account-changed",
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
