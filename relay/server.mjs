#!/usr/bin/env node
/**
 * Antigravity Remote Relay — zero-dependency Cloud Run / Antigravity Apps reverse-tunnel relay.
 *
 * How it works:
 *   1. PC connects outbound via WebSocket to wss://<this-app>.cloud.run/_relay/tunnel
 *      with header `X-Relay-Token: <RELAY_TOKEN>`.
 *   2. Phone sends normal HTTPS requests (REST, SSE /terminal/stream, /ui-plugin/*, etc.)
 *      to https://<this-app>.cloud.run/<path>.
 *   3. Relay multiplexes each HTTP request over the WebSocket to PC's local bridge_server.py
 *      (127.0.0.1:8765) and streams headers + body chunks back to the phone.
 *
 * Env vars:
 *   PORT                 HTTP listen port (Cloud Run sets this automatically; default 8080)
 *   RELAY_TOKEN          Required shared secret matching PC's bridge-token.txt or relay-token.txt
 *   BOOTSTRAP_KEY        Secret for X-Bootstrap-Auth HMAC (defaults to RELAY_TOKEN)
 *   RELAY_REQUIRE_TOKEN  If "1", also enforce X-Bridge-Token on phone HTTP requests (except /pair/exchange & /_relay/status)
 *   RELAY_ENDPOINT_CACHE Local JSON cache path (default /tmp/ag-relay-endpoint.json)
 *   FIRESTORE_ENABLED    Set to "0" to disable Firestore REST persistence
 *   FIRESTORE_PROJECT_ID Optional GCP project ID (else env / GCP metadata server)
 *   MAX_REQ_BODY_BYTES   Max incoming HTTP request body size (default 16 MiB)
 *   REQ_TIMEOUT_MS       Initial response header timeout in ms (default 30000)
 */

import http from "node:http";
import crypto from "node:crypto";
import fs from "node:fs";

const PORT = parseInt(process.env.PORT || "8080", 10) || 8080;
const RELAY_TOKEN = (process.env.RELAY_TOKEN || "").trim();
const BOOTSTRAP_KEY = (process.env.BOOTSTRAP_KEY || RELAY_TOKEN || "").trim();
const RELAY_REQUIRE_TOKEN = (process.env.RELAY_REQUIRE_TOKEN || "0").trim() === "1";
const FIRESTORE_ENABLED = (process.env.FIRESTORE_ENABLED || "1").trim() !== "0";
const MAX_REQ_BODY_BYTES = parseInt(process.env.MAX_REQ_BODY_BYTES || String(16 * 1024 * 1024), 10);
const REQ_TIMEOUT_MS = parseInt(process.env.REQ_TIMEOUT_MS || "30000", 10);
const VERSION = "1.1.0";
const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

const HOP_BY_HOP = new Set([
  "connection",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
  "host",
]);

function timingSafeEqualStr(a, b) {
  const ab = Buffer.from(String(a || ""), "utf8");
  const bb = Buffer.from(String(b || ""), "utf8");
  if (ab.length === 0 || ab.length !== bb.length) return false;
  return crypto.timingSafeEqual(ab, bb);
}

/**
 * Minimal RFC 6455 server-side WebSocket wrapper (zero external dependencies).
 */
class MiniWebSocket {
  constructor(socket, head) {
    this.socket = socket;
    this.closed = false;
    this.buf = head && head.length ? Buffer.from(head) : Buffer.alloc(0);
    this.fragOpcode = 0;
    this.fragChunks = [];
    this.onMessage = null;
    this.onClose = null;

    socket.setNoDelay(true);
    socket.on("data", (chunk) => this._onData(chunk));
    socket.on("error", () => this._cleanup());
    socket.on("close", () => this._cleanup());
    socket.on("end", () => this._cleanup());
    if (this.buf.length > 0) {
      queueMicrotask(() => this._drainFrames());
    }
  }

  sendText(text) {
    if (this.closed) return false;
    const payload = Buffer.from(text, "utf8");
    return this._sendFrame(0x1, payload);
  }

  sendPing(payload = Buffer.alloc(0)) {
    if (this.closed) return false;
    return this._sendFrame(0x9, payload);
  }

  sendPong(payload = Buffer.alloc(0)) {
    if (this.closed) return false;
    return this._sendFrame(0xa, payload);
  }

  close(code = 1000, reason = "") {
    if (this.closed) return;
    const reasonBuf = Buffer.from(reason, "utf8");
    const payload = Buffer.allocUnsafe(2 + reasonBuf.length);
    payload.writeUInt16BE(code, 0);
    reasonBuf.copy(payload, 2);
    try {
      this._sendFrame(0x8, payload);
    } catch {}
    try {
      this.socket.end();
    } catch {}
    this._cleanup();
  }

  _sendFrame(opcode, payload) {
    if (this.closed || this.socket.destroyed) return false;
    const len = payload.length;
    let header;
    if (len < 126) {
      header = Buffer.allocUnsafe(2);
      header[0] = 0x80 | (opcode & 0x0f);
      header[1] = len;
    } else if (len < 65536) {
      header = Buffer.allocUnsafe(4);
      header[0] = 0x80 | (opcode & 0x0f);
      header[1] = 126;
      header.writeUInt16BE(len, 2);
    } else {
      header = Buffer.allocUnsafe(10);
      header[0] = 0x80 | (opcode & 0x0f);
      header[1] = 127;
      header.writeBigUInt64BE(BigInt(len), 2);
    }
    try {
      this.socket.write(Buffer.concat([header, payload]));
      return true;
    } catch {
      this._cleanup();
      return false;
    }
  }

  _onData(chunk) {
    if (this.closed) return;
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    this._drainFrames();
  }

  _drainFrames() {
    while (!this.closed && this.buf.length >= 2) {
      const b0 = this.buf[0];
      const b1 = this.buf[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (this.buf.length < 4) return;
        payloadLen = this.buf.readUInt16BE(2);
        offset = 4;
      } else if (payloadLen === 127) {
        if (this.buf.length < 10) return;
        const bigLen = this.buf.readBigUInt64BE(2);
        if (bigLen > BigInt(32 * 1024 * 1024)) {
          this.close(1009, "frame too large");
          return;
        }
        payloadLen = Number(bigLen);
        offset = 10;
      }

      const maskLen = masked ? 4 : 0;
      if (this.buf.length < offset + maskLen + payloadLen) return;

      let maskKey = null;
      if (masked) {
        maskKey = this.buf.subarray(offset, offset + 4);
        offset += 4;
      }
      const payload = Buffer.from(this.buf.subarray(offset, offset + payloadLen));
      this.buf = this.buf.subarray(offset + payloadLen);

      if (masked && maskKey) {
        for (let i = 0; i < payload.length; i++) {
          payload[i] ^= maskKey[i & 3];
        }
      }

      if (opcode === 0x8) {
        this.close(1000, "");
        return;
      }
      if (opcode === 0x9) {
        this.sendPong(payload);
        continue;
      }
      if (opcode === 0xa) {
        continue;
      }

      if (opcode === 0x0) {
        this.fragChunks.push(payload);
        if (fin) {
          const full = Buffer.concat(this.fragChunks);
          const op = this.fragOpcode;
          this.fragChunks = [];
          this.fragOpcode = 0;
          if (op === 0x1 && this.onMessage) {
            this.onMessage(full.toString("utf8"));
          }
        }
      } else if (opcode === 0x1) {
        if (fin) {
          if (this.onMessage) this.onMessage(payload.toString("utf8"));
        } else {
          this.fragOpcode = 0x1;
          this.fragChunks = [payload];
        }
      }
    }
  }

  _cleanup() {
    if (this.closed) return;
    this.closed = true;
    try {
      this.socket.destroy();
    } catch {}
    if (this.onClose) {
      const cb = this.onClose;
      this.onClose = null;
      cb();
    }
  }
}

let activePcSocket = null;
let pcConnectedAt = 0;
let pcHost = "";
const pending = new Map(); // reqId -> { res, started, timer }
const ENDPOINT_CACHE_FILE = process.env.RELAY_ENDPOINT_CACHE || "/tmp/ag-relay-endpoint.json";

function loadEndpointState() {
  try {
    const raw = fs.readFileSync(ENDPOINT_CACHE_FILE, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object") {
      return {
        cf_url: typeof parsed.cf_url === "string" ? parsed.cf_url : "",
        cf_healthy: Boolean(parsed.cf_healthy),
        fallback_active: Boolean(parsed.fallback_active),
        pc_host: typeof parsed.pc_host === "string" ? parsed.pc_host : "",
        updated_at: Number(parsed.updated_at) || 0,
      };
    }
  } catch {}
  return { cf_url: "", cf_healthy: false, fallback_active: false, pc_host: "", updated_at: 0 };
}

let endpointState = loadEndpointState();
let _fsProjectIdCache = "";
let _fsTokenCache = { token: "", expires: 0 };

function verifyBootstrapAuth(req) {
  const provided = req.headers["x-relay-token"] || req.headers["x-bridge-token"] || "";
  if (RELAY_TOKEN && timingSafeEqualStr(provided, RELAY_TOKEN)) return true;
  if (!BOOTSTRAP_KEY) return false;
  const auth = req.headers["x-bootstrap-auth"];
  if (typeof auth !== "string") return false;
  const [tsStr, hex] = auth.split(".");
  if (!tsStr || !hex) return false;
  const ts = Number(tsStr);
  const now = Math.floor(Date.now() / 1000);
  if (Math.abs(now - ts) > 300) return false;
  const expected = crypto.createHmac("sha256", BOOTSTRAP_KEY).update("ag-bootstrap-auth:" + tsStr).digest("hex");
  return timingSafeEqualStr(hex.toLowerCase(), expected);
}

async function getFsProjectId() {
  if (_fsProjectIdCache) return _fsProjectIdCache;
  const envId = process.env.FIRESTORE_PROJECT_ID || process.env.GOOGLE_CLOUD_PROJECT || process.env.GCLOUD_PROJECT;
  if (envId) return (_fsProjectIdCache = envId);
  try {
    const res = await fetch("http://metadata.google.internal/computeMetadata/v1/project/project-id", { headers: { "Metadata-Flavor": "Google" }, signal: AbortSignal.timeout(1500) });
    if (res.ok) _fsProjectIdCache = await res.text();
  } catch {}
  return _fsProjectIdCache;
}

async function getFsToken() {
  if (_fsTokenCache.token && Date.now() < _fsTokenCache.expires - 60000) return _fsTokenCache.token;
  try {
    const res = await fetch("http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token", { headers: { "Metadata-Flavor": "Google" }, signal: AbortSignal.timeout(1500) });
    if (!res.ok) return null;
    const data = await res.json();
    _fsTokenCache = { token: data.access_token, expires: Date.now() + (data.expires_in * 1000) };
    return _fsTokenCache.token;
  } catch { return null; }
}

let hydrated = false;
async function hydrateStateOnce() {
  if (hydrated || process.env.FIRESTORE_ENABLED === "0") return;
  hydrated = true;
  try {
    const pid = await getFsProjectId();
    if (!pid) return;
    const token = await getFsToken();
    if (!token) return;
    const res = await fetch(`https://firestore.googleapis.com/v1/projects/${pid}/databases/(default)/documents/ag_relay/state`, { headers: { "Authorization": `Bearer ${token}` }, signal: AbortSignal.timeout(2500) });
    if (!res.ok) return;
    const data = await res.json();
    const stateJson = data.fields?.state_json?.stringValue;
    if (stateJson) {
      const parsed = JSON.parse(stateJson);
      if (parsed.updated_at > (endpointState.updated_at || 0)) {
        saveEndpointState(parsed);
      }
    }
  } catch {}
}

async function persistState(next) {
  endpointState = { ...next };
  try { fs.writeFileSync(ENDPOINT_CACHE_FILE, JSON.stringify(endpointState), "utf8"); } catch {}
  if (process.env.FIRESTORE_ENABLED === "0") return;
  try {
    const pid = await getFsProjectId();
    const token = await getFsToken();
    if (!pid || !token) return;
    await fetch(`https://firestore.googleapis.com/v1/projects/${pid}/databases/(default)/documents/ag_relay/state`, {
      method: "PATCH",
      headers: { "Authorization": `Bearer ${token}`, "Content-Type": "application/json" },
      body: JSON.stringify({ fields: { state_json: { stringValue: JSON.stringify(endpointState) }, updated_at: { integerValue: String(endpointState.updated_at || Math.floor(Date.now() / 1000)) } } }),
      signal: AbortSignal.timeout(2500)
    });
  } catch {}
}


function readJsonBody(req, maxBytes = 16384) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on("data", (chunk) => {
      total += chunk.length;
      if (total > maxBytes) {
        req.destroy();
        reject(new Error("body_too_large"));
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      try {
        const text = Buffer.concat(chunks).toString("utf8").trim();
        resolve(text ? JSON.parse(text) : {});
      } catch {
        reject(new Error("invalid_json"));
      }
    });
    req.on("error", reject);
  });
}

function abortAllPending(status, code) {
  for (const [id, entry] of pending.entries()) {
    clearTimeout(entry.timer);
    pending.delete(id);
    if (!entry.started && !entry.res.writableEnded) {
      entry.res.writeHead(status, { "Content-Type": "application/json" });
      entry.res.end(JSON.stringify({ ok: false, error: code }));
    } else if (!entry.res.writableEnded) {
      entry.res.end();
    }
  }
}

function handlePcMessage(raw) {
  let msg;
  try {
    msg = JSON.parse(raw);
  } catch {
    return;
  }
  const t = msg.t;
  if (t === "pong" || t === "hello") {
    if (t === "hello" && typeof msg.host === "string") {
      pcHost = msg.host.slice(0, 80);
    }
    return;
  }
  if (t === "ping") {
    if (activePcSocket) {
      activePcSocket.sendText(JSON.stringify({ t: "pong", ts: msg.ts || Date.now() }));
    }
    return;
  }

  const id = msg.id;
  const entry = pending.get(id);
  if (!entry) return;

  if (t === "res_start") {
    clearTimeout(entry.timer);
    entry.started = true;
    const status = Number(msg.status) || 200;
    const outHeaders = {};
    if (msg.headers && typeof msg.headers === "object") {
      for (const [k, v] of Object.entries(msg.headers)) {
        const lk = k.toLowerCase();
        if (HOP_BY_HOP.has(lk)) continue;
        outHeaders[k] = v;
      }
    }
    if (!entry.res.headersSent) {
      entry.res.writeHead(status, outHeaders);
    }
  } else if (t === "res_chunk") {
    if (!entry.res.writableEnded && typeof msg.b64 === "string" && msg.b64.length > 0) {
      entry.res.write(Buffer.from(msg.b64, "base64"));
    }
  } else if (t === "res_end") {
    clearTimeout(entry.timer);
    pending.delete(id);
    if (!entry.res.writableEnded) {
      entry.res.end();
    }
  } else if (t === "res_err") {
    clearTimeout(entry.timer);
    pending.delete(id);
    if (!entry.started && !entry.res.writableEnded) {
      entry.res.writeHead(Number(msg.status) || 502, { "Content-Type": "application/json" });
      entry.res.end(JSON.stringify({ ok: false, error: String(msg.message || "bridge_unreachable") }));
    } else if (!entry.res.writableEnded) {
      entry.res.end();
    }
  }
}

const server = http.createServer(async (req, res) => {
  const urlPath = req.url || "/";

  if (urlPath === "/_relay/status" || urlPath === "/_relay/health") {
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({
      ok: true,
      service: "antigravity-remote-relay",
      version: VERSION,
      configured: Boolean(RELAY_TOKEN),
      pc_connected: Boolean(activePcSocket && !activePcSocket.closed),
      pc_host: (activePcSocket && !activePcSocket.closed ? pcHost : endpointState.pc_host) || "",
      connected_at: activePcSocket && !activePcSocket.closed ? pcConnectedAt : 0,
      cf_healthy: Boolean(endpointState.cf_healthy && endpointState.cf_url),
      fallback_active: Boolean(endpointState.fallback_active && activePcSocket && !activePcSocket.closed),
      endpoint_updated_at: endpointState.updated_at || 0,
      in_flight: pending.size,
    }));
    return;
  }

  if (urlPath === "/_relay/endpoint" || urlPath.startsWith("/_relay/endpoint?")) {
    await hydrateStateOnce();
    if (!RELAY_TOKEN) {
      res.writeHead(503, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "relay_token_not_configured" }));
      return;
    }
    const provided = req.headers["x-relay-token"] || req.headers["x-bridge-token"] || "";
    if (!timingSafeEqualStr(provided, RELAY_TOKEN)) {
      res.writeHead(401, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "unauthorized" }));
      return;
    }
    if (req.method === "GET") {
      res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(JSON.stringify({
        ok: true,
        cf_url: endpointState.cf_url || "",
        cf_healthy: Boolean(endpointState.cf_healthy && endpointState.cf_url),
        fallback_active: Boolean(endpointState.fallback_active && activePcSocket && !activePcSocket.closed),
        pc_connected: Boolean(activePcSocket && !activePcSocket.closed),
        pc_host: endpointState.pc_host || pcHost || "",
        reconnect_requested_at: endpointState.reconnect_requested_at || 0,
        updated_at: endpointState.updated_at || 0,
      }));
      return;
    }
    if (req.method === "POST") {
      readJsonBody(req, 16384).then(async (body) => {
        const cfRaw = typeof body.cf_url === "string" ? body.cf_url.trim().replace(/\/+$/, "") : "";
        if (cfRaw && !cfRaw.startsWith("https://")) {
          res.writeHead(400, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ ok: false, error: "invalid_cf_url" }));
          return;
        }
        const updatedAt = Number(body.updated_at) || Math.floor(Date.now() / 1000);
        if (updatedAt >= (endpointState.updated_at || 0)) {
          await persistState({
            ...endpointState,
            cf_url: cfRaw,
            cf_healthy: Boolean(body.cf_healthy && cfRaw),
            fallback_active: Boolean(body.fallback_active),
            pc_host: typeof body.pc_host === "string" ? body.pc_host.slice(0, 80) : (endpointState.pc_host || pcHost || ""),
            updated_at: updatedAt,
          });
        }
        res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
        res.end(JSON.stringify({ ok: true, ...endpointState }));
      }).catch((err) => {
        res.writeHead(400, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ ok: false, error: String(err?.message || "bad_request") }));
      });
      return;
    }
    res.writeHead(405, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: false, error: "method_not_allowed" }));
    return;
  }

  if (urlPath === "/_relay/bootstrap" || urlPath === "/_relay/reconnect" || urlPath === "/_relay/reconnect-state") {
    await hydrateStateOnce();
    if (!verifyBootstrapAuth(req)) {
      res.writeHead(401, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "unauthorized" }));
      return;
    }
    if (urlPath === "/_relay/bootstrap") {
      if (req.method === "GET") {
        if (!endpointState.bootstrap_envelope) {
          res.writeHead(404, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ ok: false, error: "bootstrap_not_ready" }));
        } else {
          res.writeHead(200, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ ok: true, envelope: endpointState.bootstrap_envelope, cf_url: endpointState.cf_url || "", cf_healthy: Boolean(endpointState.cf_healthy && endpointState.cf_url), updated_at: endpointState.updated_at || 0 }));
        }
      } else if (req.method === "POST") {
        try {
          const body = await readJsonBody(req, 32768);
          if (typeof body.iv === "string" && body.iv && typeof body.ct === "string" && body.ct) {
            const updatedAt = Number(body.updated_at) || Math.floor(Date.now() / 1000);
            await persistState({ ...endpointState, bootstrap_envelope: { v: Number(body.v) || 1, iv: body.iv, ct: body.ct, updated_at: updatedAt }, updated_at: updatedAt });
            res.writeHead(200, { "Content-Type": "application/json" });
            res.end(JSON.stringify({ ok: true, updated_at: updatedAt }));
          } else {
            throw new Error("invalid_body");
          }
        } catch (e) { res.writeHead(400, { "Content-Type": "application/json" }); res.end(JSON.stringify({ ok: false, error: String(e.message) })); }
      } else { res.writeHead(405); res.end(); }
      return;
    }
    if (urlPath === "/_relay/reconnect" && req.method === "POST") {
      const nonce = crypto.randomBytes(12).toString("hex");
      const ts = Math.floor(Date.now() / 1000);
      await persistState({ ...endpointState, reconnect_nonce: nonce, reconnect_requested_at: ts });
      let wsNotified = false;
      if (activePcSocket && !activePcSocket.closed) {
        activePcSocket.sendText(JSON.stringify({ t: "reconnect", nonce, ts }));
        wsNotified = true;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, queued: true, ws_notified: wsNotified, reconnect_nonce: nonce, reconnect_requested_at: ts }));
      return;
    }
    if (urlPath === "/_relay/reconnect-state" && req.method === "GET") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, reconnect_nonce: endpointState.reconnect_nonce || "", reconnect_requested_at: endpointState.reconnect_requested_at || 0, pc_connected: Boolean(activePcSocket && !activePcSocket.closed) }));
      return;
    }
  }

  if (!RELAY_TOKEN) {
    res.writeHead(503, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: false, error: "relay_token_not_configured" }));
    return;
  }

  if (RELAY_REQUIRE_TOKEN && !urlPath.startsWith("/pair/exchange")) {
    const hdrTok = req.headers["x-bridge-token"] || req.headers["x-relay-token"] || "";
    const u = new URL(urlPath, "http://localhost");
    const qTok = u.searchParams.get("token") || "";
    if (!timingSafeEqualStr(hdrTok, RELAY_TOKEN) && !timingSafeEqualStr(qTok, RELAY_TOKEN)) {
      res.writeHead(401, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "unauthorized" }));
      return;
    }
  }

  if (!activePcSocket || activePcSocket.closed) {
    res.writeHead(503, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: false, error: "pc_offline" }));
    return;
  }

  const chunks = [];
  let totalBytes = 0;
  let tooLarge = false;

  req.on("data", (chunk) => {
    totalBytes += chunk.length;
    if (totalBytes > MAX_REQ_BODY_BYTES) {
      tooLarge = true;
      req.destroy();
      return;
    }
    chunks.push(chunk);
  });

  req.on("end", () => {
    if (tooLarge) {
      if (!res.headersSent) {
        res.writeHead(413, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ ok: false, error: "payload_too_large" }));
      }
      return;
    }
    if (!activePcSocket || activePcSocket.closed) {
      res.writeHead(503, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "pc_offline" }));
      return;
    }

    const reqId = crypto.randomBytes(8).toString("hex");
    const fwdHeaders = {};
    for (const [k, v] of Object.entries(req.headers)) {
      const lk = k.toLowerCase();
      if (HOP_BY_HOP.has(lk)) continue;
      fwdHeaders[k] = Array.isArray(v) ? v.join(", ") : String(v);
    }

    const bodyBuf = chunks.length ? Buffer.concat(chunks) : Buffer.alloc(0);
    const timer = setTimeout(() => {
      const entry = pending.get(reqId);
      if (entry && !entry.started) {
        pending.delete(reqId);
        if (!res.writableEnded) {
          res.writeHead(504, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ ok: false, error: "pc_timeout" }));
        }
        if (activePcSocket && !activePcSocket.closed) {
          activePcSocket.sendText(JSON.stringify({ t: "abort", id: reqId }));
        }
      }
    }, REQ_TIMEOUT_MS);

    pending.set(reqId, { res, started: false, timer });

    res.on("close", () => {
      if (pending.has(reqId)) {
        clearTimeout(timer);
        pending.delete(reqId);
        if (activePcSocket && !activePcSocket.closed) {
          activePcSocket.sendText(JSON.stringify({ t: "abort", id: reqId }));
        }
      }
    });

    const sent = activePcSocket.sendText(JSON.stringify({
      t: "req",
      id: reqId,
      method: req.method || "GET",
      path: urlPath,
      headers: fwdHeaders,
      body_b64: bodyBuf.length ? bodyBuf.toString("base64") : "",
    }));

    if (!sent) {
      clearTimeout(timer);
      pending.delete(reqId);
      res.writeHead(503, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "pc_send_failed" }));
    }
  });
});

server.on("upgrade", (req, socket, head) => {
  const u = new URL(req.url || "/", "http://localhost");
  if (u.pathname !== "/_relay/tunnel") {
    socket.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }

  if (!RELAY_TOKEN) {
    socket.write("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }

  const provided = req.headers["x-relay-token"] || req.headers["x-bridge-token"] || "";
  if (!timingSafeEqualStr(provided, RELAY_TOKEN)) {
    socket.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }

  const wsKey = req.headers["sec-websocket-key"];
  if (!wsKey || typeof wsKey !== "string") {
    socket.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }

  const accept = crypto.createHash("sha1").update(wsKey + WS_GUID).digest("base64");
  socket.write(
    "HTTP/1.1 101 Switching Protocols\r\n" +
    "Upgrade: websocket\r\n" +
    "Connection: Upgrade\r\n" +
    `Sec-WebSocket-Accept: ${accept}\r\n\r\n`
  );

  const prev = activePcSocket;
  const ws = new MiniWebSocket(socket, head);
  activePcSocket = ws;
  pcConnectedAt = Date.now();
  pcHost = String(req.headers["x-pc-host"] || "").slice(0, 80);

  if (prev && prev !== ws) {
    prev.onClose = null;
    prev.close(4000, "replaced");
  }

  ws.onMessage = handlePcMessage;
  ws.onClose = () => {
    if (activePcSocket === ws) {
      activePcSocket = null;
      pcConnectedAt = 0;
      pcHost = "";
      abortAllPending(503, "pc_disconnected");
    }
  };
});

setInterval(() => {
  if (activePcSocket && !activePcSocket.closed) {
    activePcSocket.sendPing();
  }
}, 25000).unref();

server.listen(PORT, "0.0.0.0", () => {
  console.log(`[antigravity-remote-relay] listening on :${PORT} (token_configured=${Boolean(RELAY_TOKEN)})`);
});
