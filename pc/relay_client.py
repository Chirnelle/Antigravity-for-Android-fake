#!/usr/bin/env python3
"""Stdlib-only WebSocket reverse-tunnel client for Antigravity Remote Relay (Linux & Windows).

Connects outbound from the PC to a Cloud Run / Antigravity Apps relay
(`wss://<your-app>.cloud.run/_relay/tunnel`) and forwards incoming HTTP / SSE requests
to the local `pc/bridge_server.py` (`127.0.0.1:8765`).

Zero third-party dependencies — works identically on Linux, Windows, and macOS.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import os
import signal
import socket
import ssl
import struct
import sys
import threading
import time
from pathlib import Path
from urllib.parse import urlparse

SCRIPT_DIR = Path(__file__).resolve().parent
TOKEN_FILE = SCRIPT_DIR / "bridge-token.txt"
RELAY_TOKEN_FILE = SCRIPT_DIR / "relay-token.txt"
RELAY_URL_FILE = SCRIPT_DIR / "relay-url.txt"
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

HOP_BY_HOP = {
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
}


def _read_text(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="ignore").strip()
    except OSError:
        return ""


def _resolve_relay_url(cli_url: str = "") -> str:
    url = (cli_url or os.environ.get("AG_RELAY_URL", "") or _read_text(RELAY_URL_FILE)).strip()
    return url.rstrip("/")


def _resolve_relay_token(cli_token: str = "") -> str:
    return (
        cli_token
        or os.environ.get("AG_RELAY_TOKEN", "")
        or _read_text(RELAY_TOKEN_FILE)
        or _read_text(TOKEN_FILE)
    ).strip()


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    chunks: list[bytes] = []
    remaining = n
    while remaining > 0:
        data = sock.recv(remaining)
        if not data:
            raise EOFError("socket closed")
        chunks.append(data)
        remaining -= len(data)
    return b"".join(chunks)


class MiniWsClient:
    """Minimal RFC 6455 client-side WebSocket (stdlib only, thread-safe send)."""

    def __init__(self, url: str, headers: dict[str, str], timeout: float = 15.0):
        parsed = urlparse(url)
        scheme = (parsed.scheme or "https").lower()
        use_tls = scheme in ("wss", "https")
        host = parsed.hostname or ""
        if not host:
            raise ValueError(f"Invalid relay URL: {url}")
        port = parsed.port or (443 if use_tls else 80)
        path = parsed.path or "/"
        if parsed.query:
            path = f"{path}?{parsed.query}"

        raw_sock = socket.create_connection((host, port), timeout=timeout)
        raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        if use_tls:
            ctx = ssl.create_default_context()
            sock: socket.socket = ctx.wrap_socket(raw_sock, server_hostname=host)
        else:
            sock = raw_sock

        ws_key = base64.b64encode(os.urandom(16)).decode("ascii")
        host_hdr = f"{host}:{port}" if port not in (80, 443) else host
        req_lines = [
            f"GET {path} HTTP/1.1",
            f"Host: {host_hdr}",
            "Upgrade: websocket",
            "Connection: Upgrade",
            f"Sec-WebSocket-Key: {ws_key}",
            "Sec-WebSocket-Version: 13",
        ]
        for k, v in headers.items():
            req_lines.append(f"{k}: {v}")
        req_lines.append("")
        req_lines.append("")
        sock.sendall("\r\n".join(req_lines).encode("utf-8"))

        # Read HTTP upgrade response headers
        resp_buf = bytearray()
        while b"\r\n\r\n" not in resp_buf:
            chunk = sock.recv(4096)
            if not chunk:
                sock.close()
                raise ConnectionError("Relay closed during WebSocket handshake")
            resp_buf.extend(chunk)
            if len(resp_buf) > 65536:
                sock.close()
                raise ConnectionError("Handshake header too large")

        header_end = resp_buf.index(b"\r\n\r\n")
        header_text = resp_buf[:header_end].decode("utf-8", errors="replace")
        self._leftover = bytes(resp_buf[header_end + 4:])
        status_line = header_text.splitlines()[0] if header_text else ""
        if " 101 " not in status_line:
            sock.close()
            raise ConnectionError(f"Relay handshake rejected: {status_line}")

        expected_accept = base64.b64encode(
            hashlib.sha1((ws_key + WS_GUID).encode("ascii")).digest()
        ).decode("ascii")
        if expected_accept not in header_text:
            sock.close()
            raise ConnectionError("Invalid Sec-WebSocket-Accept from relay")

        sock.settimeout(None)
        self.sock = sock
        self._send_lock = threading.Lock()
        self.closed = False

    def _read_bytes(self, n: int) -> bytes:
        if self._leftover:
            if len(self._leftover) >= n:
                out = self._leftover[:n]
                self._leftover = self._leftover[n:]
                return out
            prefix = self._leftover
            self._leftover = b""
            return prefix + _recv_exact(self.sock, n - len(prefix))
        return _recv_exact(self.sock, n)

    def _send_frame(self, opcode: int, payload: bytes) -> None:
        if self.closed:
            raise ConnectionError("WebSocket closed")
        mask = os.urandom(4)
        length = len(payload)
        header = bytearray()
        header.append(0x80 | (opcode & 0x0F))
        if length < 126:
            header.append(0x80 | length)
        elif length < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack("!H", length))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack("!Q", length))
        header.extend(mask)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        with self._send_lock:
            self.sock.sendall(bytes(header) + masked)

    def send_text(self, text: str) -> None:
        self._send_frame(0x1, text.encode("utf-8"))

    def send_json(self, obj: dict) -> None:
        self.send_text(json.dumps(obj, ensure_ascii=False, separators=(",", ":")))

    def send_pong(self, payload: bytes = b"") -> None:
        self._send_frame(0xA, payload)

    def send_ping(self, payload: bytes = b"") -> None:
        self._send_frame(0x9, payload)

    def recv_text(self) -> str | None:
        frag_chunks: list[bytes] = []
        frag_opcode = 0
        while not self.closed:
            b0, b1 = self._read_bytes(2)
            fin = (b0 & 0x80) != 0
            opcode = b0 & 0x0F
            masked = (b1 & 0x80) != 0
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._read_bytes(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_bytes(8))[0]
            mask = self._read_bytes(4) if masked else b""
            payload = self._read_bytes(length) if length else b""
            if masked:
                payload = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))

            if opcode == 0x8:  # close
                self.close()
                return None
            if opcode == 0x9:  # ping
                try:
                    self.send_pong(payload)
                except Exception:
                    pass
                continue
            if opcode == 0xA:  # pong
                continue
            if opcode == 0x0:  # continuation
                frag_chunks.append(payload)
                if fin:
                    full = b"".join(frag_chunks)
                    frag_chunks = []
                    if frag_opcode == 0x1:
                        return full.decode("utf-8", errors="replace")
            elif opcode == 0x1:  # text
                if fin:
                    return payload.decode("utf-8", errors="replace")
                frag_opcode = 0x1
                frag_chunks = [payload]
        return None

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass
        try:
            self.sock.close()
        except Exception:
            pass


import argparse
import base64
import hashlib
import http.client
import json
import os
import signal
import socket
import sys
import threading
import time
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent

# ... existing code ...
class RelayBridgeClient:
    def __init__(self, relay_url: str, relay_token: str, local_host: str = "127.0.0.1", local_port: int = 8765, idle_timeout: int = 0):
        self.relay_url = relay_url.rstrip("/")
        self.relay_token = relay_token
        self.local_host = local_host
        self.local_port = local_port
        self.idle_timeout = max(0, int(idle_timeout))
        self._last_activity = time.monotonic()
        self._idle_exited = False
        self._stop = threading.Event()
        self._active_conns: dict[str, http.client.HTTPConnection] = {}
        self._conns_lock = threading.Lock()
        self._ws: MiniWsClient | None = None

    def stop(self) -> None:
        self._stop.set()
        ws = self._ws
        if ws is not None:
            ws.close()
        self._close_all_local()

    def _close_all_local(self) -> None:
        with self._conns_lock:
            conns = list(self._active_conns.values())
            self._active_conns.clear()
        for conn in conns:
            try:
                conn.close()
            except Exception:
                pass

    def _tunnel_ws_url(self) -> str:
        if self.relay_url.startswith("https://"):
            base = "wss://" + self.relay_url[len("https://"):]
        elif self.relay_url.startswith("http://"):
            base = "ws://" + self.relay_url[len("http://"):]
        else:
            base = self.relay_url
        return f"{base}/_relay/tunnel"

    def _forward_request(self, ws: MiniWsClient, msg: dict) -> None:
        req_id = str(msg.get("id") or "")
        method = str(msg.get("method") or "GET").upper()
        path = str(msg.get("path") or "/")
        in_headers = msg.get("headers") if isinstance(msg.get("headers"), dict) else {}
        body_b64 = msg.get("body_b64") or ""
        body = base64.b64decode(body_b64) if body_b64 else b""

        fwd_headers = {}
        for k, v in in_headers.items():
            if k.lower() in HOP_BY_HOP:
                continue
            fwd_headers[str(k)] = str(v)

        conn = http.client.HTTPConnection(self.local_host, self.local_port, timeout=None)
        with self._conns_lock:
            self._active_conns[req_id] = conn
        try:
            conn.request(method, path, body=body if body else None, headers=fwd_headers)
            resp = conn.getresponse()
            resp_headers = {
                k: v for k, v in resp.getheaders() if k.lower() not in HOP_BY_HOP
            }
            ws.send_json({
                "t": "res_start",
                "id": req_id,
                "status": resp.status,
                "headers": resp_headers,
            })

            is_sse = "text/event-stream" in resp_headers.get("Content-Type", "").lower()
            while not self._stop.is_set() and not ws.closed:
                if is_sse:
                    line = resp.readline()
                    if not line:
                        break
                    chunk = line
                else:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                ws.send_json({
                    "t": "res_chunk",
                    "id": req_id,
                    "b64": base64.b64encode(chunk).decode("ascii"),
                })

            ws.send_json({"t": "res_end", "id": req_id})
        except Exception as exc:
            try:
                ws.send_json({
                    "t": "res_err",
                    "id": req_id,
                    "status": 502,
                    "message": f"local_bridge_error: {type(exc).__name__}",
                })
            except Exception:
                pass
        finally:
            with self._conns_lock:
                self._active_conns.pop(req_id, None)
            try:
                conn.close()
            except Exception:
                pass

    def _run_once(self) -> None:
        self._last_activity = time.monotonic()
        if self.idle_timeout > 0:
            def _watchdog():
                while not self._stop.is_set() and self._ws == ws:
                    time.sleep(5)
                    with self._conns_lock:
                        if not self._active_conns and (time.monotonic() - self._last_activity >= self.idle_timeout):
                            print(f"[relay-client] idle for {self.idle_timeout}s; disconnecting to let Cloud Run scale to zero", flush=True)
                            self._idle_exited = True
                            self.stop()
                            break
            threading.Thread(target=_watchdog, daemon=True).start()

        ws_url = self._tunnel_ws_url()
        host_name = socket.gethostname()
        ws = MiniWsClient(
            ws_url,
            headers={
                "X-Relay-Token": self.relay_token,
                "X-PC-Host": host_name,
            },
        )
        self._ws = ws
        print(f"[relay-client] connected to {self.relay_url} -> http://{self.local_host}:{self.local_port}", flush=True)
        ws.send_json({"t": "hello", "host": host_name})

        try:
            while not self._stop.is_set():
                raw = ws.recv_text()
                if raw is None:
                    break
                try:
                    msg = json.loads(raw)
                except Exception:
                    continue
                t = msg.get("t")
                if t == "req":
                    self._last_activity = time.monotonic()
                    threading.Thread(
                        target=self._forward_request,
                        args=(ws, msg),
                        daemon=True,
                    ).start()
                elif t == "reconnect":
                    with open(SCRIPT_DIR / "bridge-reconnect.request", "w") as f:
                        f.write(f"ws:{msg.get('nonce', '')}\n")
                    break
                elif t == "abort":
                    rid = str(msg.get("id") or "")
                    with self._conns_lock:
                        c = self._active_conns.pop(rid, None)
                    if c is not None:
                        try:
                            c.close()
                        except Exception:
                            pass
                elif t == "ping":
                    ws.send_json({"t": "pong", "ts": msg.get("ts", 0)})
        finally:
            ws.close()
            self._ws = None
            self._close_all_local()

    def run_forever(self) -> int:
        backoff = 0.5
        while not self._stop.is_set():
            started = time.monotonic()
            try:
                self._run_once()
            except Exception as exc:
                print(f"[relay-client] disconnected ({exc}); reconnecting in {backoff:.1f}s", file=sys.stderr, flush=True)
            if self._idle_exited:
                return 0
            if time.monotonic() - started > 15.0:
                backoff = 0.5
            else:
                backoff = min(backoff * 2.0, 10.0)
            self._stop.wait(backoff)
        return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Antigravity Remote Relay reverse-tunnel client")
    parser.add_argument("--relay-url", default="", help="Relay base URL (e.g. https://xxx.cloud.run)")
    parser.add_argument("--token", default="", help="Relay token (defaults to pc/relay-token.txt or pc/bridge-token.txt)")
    parser.add_argument("--local-host", default="127.0.0.1")
    parser.add_argument("--local-port", type=int, default=0,
                        help="Local bridge port (0 = auto-read pc/bridge-port.txt or default 19876)")
    parser.add_argument("--idle-timeout", type=int, default=0, help="Idle timeout in seconds (0=disabled)")
    args = parser.parse_args(argv)

    local_port = args.local_port
    if local_port <= 0:
        port_txt = _read_text(SCRIPT_DIR / "bridge-port.txt")
        local_port = int(port_txt) if port_txt.isdigit() else 19876

    relay_url = _resolve_relay_url(args.relay_url)
    relay_token = _resolve_relay_token(args.token)
    if not relay_url:
        print("error: missing relay URL (pass --relay-url, AG_RELAY_URL, or create pc/relay-url.txt)", file=sys.stderr)
        return 2
    if not relay_token:
        print("error: missing relay token (pass --token, AG_RELAY_TOKEN, or create pc/bridge-token.txt)", file=sys.stderr)
        return 2

    client = RelayBridgeClient(relay_url, relay_token, args.local_host, local_port, idle_timeout=args.idle_timeout)

    def _handle_sig(_signum, _frame):
        client.stop()

    signal.signal(signal.SIGINT, _handle_sig)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _handle_sig)

    return client.run_forever()


if __name__ == "__main__":
    sys.exit(main())
