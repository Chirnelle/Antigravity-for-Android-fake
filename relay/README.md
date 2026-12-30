# Antigravity Remote Relay (Google Cloud: Antigravity Apps / Cloud Run)

A zero-dependency dual-insurance coordinator & fallback relay for `pc/bridge_server.py`:

- **Normal operation (~0 Cloud Run quota)**: All normal data traffic goes over **Cloudflare Tunnel** (`cloudflared`). When Antigravity logs in on PC, `pc/bridge_autostart.py` publishes the verified Cloudflare URL via **both FCM and a 50ms `POST /_relay/endpoint`** to Cloud Run — keeping **zero persistent WebSockets** so Cloud Run scales right back to 0.
- **Seamless failover**: If Cloudflare fails to connect or drops while Antigravity is logged in, PC immediately opens a temporary WebSocket to `wss://<your-app>.cloud.run/_relay/tunnel` so the phone stays connected without interruption while PC retries Cloudflare in the background. Once Cloudflare recovers, PC dual-delivers the new URL (FCM + `/_relay/endpoint`), waits a 15s handoff grace period, and closes the WebSocket so Cloud Run scales back to 0.
- **Strict login gate**: PC stops all Cloudflare / Cloud Run retries whenever Antigravity is not running or not logged in on the computer.

## 1. Deploy to Cloud Run / Antigravity Apps

Set environment variable:
- `RELAY_TOKEN`: exact token from your PC's `pc/bridge-token.txt` (or dedicated `pc/relay-token.txt`).
- Recommended Cloud Run settings: `--max-instances=1`, `--timeout=3600` (or default 300s — PC auto-reconnects seamlessly during temporary fallback).

Example `gcloud` deploy:
```bash
gcloud run deploy antigravity-remote-relay \
  --source ./relay \
  --region us-central1 \
  --allow-unauthenticated \
  --max-instances 1 \
  --timeout 3600 \
  --set-env-vars "RELAY_TOKEN=$(cat pc/bridge-token.txt)"
```

Verify in browser: `https://<your-app>.cloud.run/_relay/status`.

## 2. Configure PC (Linux & Windows)

Create `pc/relay-url.txt` containing your fixed Cloud Run URL:
```text
https://<your-app>.cloud.run
```

Run `python3 pc/bridge_autostart.py` (Windows: `python pc/bridge_autostart.py`).
- If `cloudflared` is installed: Cloudflare carries all normal traffic, Cloud Run serves as dual-insurance URL directory + automatic fallback tunnel.
- If `cloudflared` is not installed yet: Cloud Run seamlessly carries traffic while Antigravity is logged in, and disconnects the moment Antigravity exits or logs out.
