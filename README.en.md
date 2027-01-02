> Disclaimer: This project was developed in only two days, and many features are not yet fully polished.

# Antigravity Remote App (Android Headless WebView Remote Control Shell)

**English** | [简体中文](README.md)

An Android native shell + **Linux / Windows cross-platform** host bridge toolkit for `https://antigravity.google.com` (Antigravity Remote Control). It does not modify the official frontend or call undocumented APIs. Instead, it runs the **official page inside a headless WebView engine** while using a native shell, **Cloudflare Tunnel primary transport + FCM / Cloud Run dual-insurance delivery and seamless fallback**, self-hosted FCM push, PC Bridge, and a remote terminal to connect the phone to the local model proxy and host environment.

> This is an unofficial experimental project, not affiliated with Google / Antigravity. Use it only with your own accounts and devices, and comply with applicable terms of service.

---

## 1. Feature Overview

- **Model selection within conversations**: a model selector in the conversation top bar lets you switch the model used by the current conversation.
- **Official 3-section conversation list & PC pin sync**: groups conversations into `Pinned` (synced from PC via `GET /pins`) → `Running` (active unpinned) → `Idle` (unpinned sorted newest-first).
- **Mandatory initial sign-in with device Google account picker**: prompts with the device's signed-in Google account list when unauthenticated and hides placeholder `Primary Account` entries.
- **Cross-platform remote terminal (Linux & Windows)**: after biometric verification, operate PowerShell / CMD (Windows) or bash / zsh / sh (Linux) terminals directly from the phone.
- **Start new conversations on the PC**: create a new conversation on the PC through the New chat entry and continue operating it from the phone.

### 1.1 Android App

- **Headless WebView engine**
  - The main WebView is subclassed as `HeadlessWebView`: all draw paths (`draw` / `onDraw` / `dispatchDraw` / `willNotDraw`) are disabled, `alpha = 0`, and touch, focus, keyboard, keyboard navigation, accessibility, and Autofill are blocked; it remains `VISIBLE` with normal `MATCH_PARENT` dimensions so Blink does not throttle JavaScript, WebSocket, SSE, or `fetch`.
  - The main WebView sits at the bottom layer of `headlessEngineHost` and is covered by opaque native UI, so its pixels never reach the screen or recent-app thumbnails.
  - **Images, video, audio, and fonts are all blocked**: `loadsImagesAutomatically = false`, `blockNetworkImage = true`, `mediaPlaybackRequiresUserGesture = true`; `shouldInterceptRequest` intercepts image, media, and font resources at the URL/request-header layer; `WebChromeClient.onShowCustomView` rejects full-screen media; document-start injection of `headless_guard.js` disables `HTMLMediaElement`, `Audio`, `MediaSource`, `FontFace`, and other loading entry points.
  - Keeps the OAuth child WebView (`openOAuthPopup`) as a visible popup solely for Google sign-in, so the login flow is not broken.
- **Official page keep-alive and login state preservation**
  - The singleton WebView stays resident and never calls `destroy()` / `onPause()` / `pauseTimers()`; it only rebuilds when the renderer process is reclaimed by the system and restores the latest official conversation URL.
  - Preserves cookies / third-party cookies, persists them via `CookieManager.flush()`, supports multiple windows, and strips the WebView `; wv` token from the user agent.
  - `keepalive_inject.js` spoofs page visibility in resident mode, resists background suspension, and provides timeout reconnection with a native reload fallback.
  - `KeepAliveService` foreground service, `BootReceiver` start-on-boot, `NetworkMonitor` debounced reload (3 s) on network recovery, and Android 15+ `specialUse` foreground service compatibility.
- **Native UI shell**
  - Native Conversations / Profile / Settings / Notifications / Connection screens with bottom navigation; swipe conversation cards to go back.
  - Draggable, collapsible translucent floating capsule menu: refresh page, clear cache & reconnect, jump to bottom, scan-to-connect, remote terminal, PC bridge & push settings, connection diagnostics, PC status overview, notification quiet hours, switch lightweight keep-alive, cold-start recent-message preview, clear snapshot cache, switch desktop/mobile UA, keep-alive permission settings.
  - Notification quiet hours (supports crossing midnight), per-conversation mute for 15 minutes, notification collapsing/cooldown, official-domain deep-link validation, and quick actions.
- **Offline QR scanning and pairing**
  - Uses `zxing-android-embedded` for offline scanning of official QR codes or PC bridge pairing QR codes.
  - `QrPayloadParser` only accepts official HTTPS domains and rejects userinfo, non-standard ports, control characters, and third-party domains.
- **Cold start and recent-message snapshot**
  - `snapshot_extract.js` exports recent message snapshots to the app-private directory; `SnapshotOverlayView` provides a read-only preview on cold start or when offline; the theme background is set before cold start to avoid a white flash.
- **Remote terminal**
  - Requires `BiometricPrompt` / device lock-screen credential verification before entry; `TerminalActivity` supports SSE live output, polling fallback, ANSI coloring, shortcut keys, and resuming multiple sessions.
- **Conversation context usage**
  - `context_usage.js` binds context-usage pills to conversation ID + model name, supports official response detection and PC Bridge estimation fallback, and avoids cross-conversation value leakage.

### 1.2 PC Side (Linux & Windows)

- **PC Bridge service** (`pc/bridge_server.py`)
  - Pure Python stdlib HTTP/SSE service providing token auth, zero-leak HMAC identity challenge (`/identity/challenge`), health check, PC pin sync (`/pins`), context usage, recent conversations, PC status, notifications, FCM registration, pairing codes, plugins/automations management, and cross-platform remote terminal endpoints.
  - Default primary port `19876` with automatic backup port `19877` (writes active port to `pc/bridge-port.txt`); optional `--no-terminal` disables terminal endpoints.
- **Cloudflare + Cloud Run / FCM Dual-Insurance Supervisor** (`pc/bridge_autostart.py` + `pc/relay_client.py` + `relay/`)
  - **Strict login gate**: verifies both Antigravity process and local `language_server` sign-in state; stops all tunnels immediately when not logged in (never retries in background).
  - **Cloudflare primary**: carries all normal remote traffic for free with zero hourly quota limits.
  - **FCM + Cloud Run dual delivery**: whenever Cloudflare becomes ready, publishes the URL via both FCM push and a ~50 ms `POST /_relay/endpoint` call to Cloud Run (zero persistent WebSocket during normal operation so Cloud Run scales to 0).
  - **Seamless fallback & auto-recovery**: if Cloudflare fails to connect or drops, PC temporarily launches `pc/relay_client.py` to tunnel through Cloud Run while retrying Cloudflare with exponential backoff (`15s → 300s`). Once Cloudflare recovers, PC dual-delivers the new URL, waits a 15 s handoff grace period, and closes the Cloud Run WebSocket.
  - **Auto-start and real-time supervision with Antigravity**: the bundled plugin MCP server starts `pc/bridge_autostart.py` when Antigravity opens and continuously supervises it, restarting crashed subprocesses automatically; when Antigravity closes (or the MCP is killed), an owner-PID watchdog shuts the bridge down cleanly. No systemd/login boot startup is registered.
- **One-click self-hosted Firebase setup** (`pc/setup_firebase.py` / `pc/setup_firebase.cmd` / `pc/setup_firebase.sh`)
  - Creates a dedicated Firebase project and Android app under each user's own Google account, plus a sanitized client config and least-privilege FCM sender service account.
- **Self-hosted FCM push & presence** (`pc/fcm_push.py` / `pc/presence.py`)
  - Sends data-only high-priority unicast messages via Firebase HTTP v1 API.
  - `pc/presence.py` supports both Windows (Win32 idle/lock/fullscreen) and Linux (`loginctl` lock + `xprintidle`/`gdbus` idle detection).
- **Cross-platform remote terminal**
  - Runs PowerShell / CMD on Windows and `bash`/`zsh`/`sh` on Linux (automatically mapping legacy `"powershell"` requests and cleaning up process groups on close).

---

## 1.3 Advantages over the Official Android Remote Control

The official Antigravity Mobile app (Google Play) pairs with the desktop over WebRTC and offers a task dashboard, approvals, and push notifications. This project is a personalized companion with these main advantages:

- **Far better aesthetics**: a fully redesigned native UI — rounded cards, soft gradients, Gemini Sans typography, and a floating capsule bottom navigation, consistent across conversations, automations, plugins and terminal, clearly more polished than the official plain dashboard.
- **A cat you can pet**: a pixel-art electronic cat (Meow) lives in the bottom navigation. It sleeps, reacts to touch, and supports petting with haptic feedback, so remote control feels less like a cold tool.
- **Multi-account, seamless switching**: the profile page lists the Google accounts already signed in on the device (with online markers and Pro badges); tap to switch, or "Add another account" at any time, with no repeated sign-out/sign-in.
- **Context indicator under the input box**: a persistent context-usage percentage inside the composer, updated live, so you always know how much context is left instead of noticing only when the model slows down or truncates.

The official app has clear strengths too: Google-managed cloud remote agents, the official account/security model, browser-subagent streaming, and Play Store distribution with auto-updates. The two can coexist.

## 2. Architecture and Network Connection Implementation

### 2.1 Overall Topology

```text
┌──────────────────────────── Android Phone ─────────────────────────────┐
│  MainActivity + native shell (Conversations / Profile / Settings / ...) │
│    ├─ HeadlessWebView (no draw/input; runs official page JS/WS bridge)  │
│    ├─ AndroidBridge / WebViewCompat agShellPort bidirectional bridge    │
│    ├─ PushService ← Firebase Cloud Messaging (optional, runtime config) │
│    ├─ TerminalActivity ← SSE / HTTP polling → PC Bridge                 │
│    └─ BridgeClient (HTTPS or LAN HTTP + X-Bridge-Token)                 │
└───────────────┬───────────────────────────────┬─────────────────────────┘
                │ HTTPS (primary: Remote Control) │ HTTPS (bridge) or LAN
                ▼                               ▼
     antigravity.google.com            Cloudflare Tunnel (HTTPS)
     (Google cloud relay / OAuth)      https://<random>.trycloudflare.com
                │                               │
                ▼                               ▼
     Windows host Antigravity            127.0.0.1:8765 / 51002
     agy remote-control                  pc/bridge_server.py (Token auth)
                │                               ├─ context / conversation
                ▼                               ├─ terminal (SSE)
      Local model proxy 127.0.0.1:50999         ├─ presence / status
      Custom model API                          ├─ pair / fcm/register
                                                └─ notify / fcm_push.py
                                                        │
                                                        ▼
                                              Firebase FCM HTTP v1
                                                        │
                                                        ▼
                                                Android PushService
```

The two main links are independent yet work together:

1. **Official control-plane link**: phone WebView ↔ `https://antigravity.google.com` ↔ Windows `agy remote-control` ↔ local model proxy `127.0.0.1:50999`. Used for sign-in, conversations, streaming messages, and model selection.
2. **Self-hosted data-plane link**: phone `BridgeClient` ↔ Cloudflare Tunnel / LAN ↔ `pc/bridge_server.py`. Used for context usage, recent messages, remote terminal, PC status, pairing, and FCM registration.
3. **Push link**: `pc/fcm_push.py` ↔ Firebase FCM HTTP v1 ↔ phone `PushService`. Used for notifications, tunnel URL change sync, and more.

### 2.2 Android Network Connection Implementation

- **Main WebView connects directly to the official domain**
  - The `WebViewHolder` singleton uses `MutableContextWrapper`; `MainActivity` switches it to the Activity context when attached, and on destroy only calls `removeView` and switches back to the Application context.
  - `WebSettings` enables JavaScript, DOM Storage, Database, multiple windows, and third-party cookies; `cacheMode = LOAD_DEFAULT`; only HTTPS is allowed for main documents, with no cleartext main-document traffic.
  - `WebViewClient` handles `onPageStarted` / `onPageCommitVisible` / `onPageFinished`, updates the official URL snapshot, injects CSS/JS, and syncs theme and shell state; intercepts main-document 404s and restores the start page.
  - `onCreateWindow` opens the OAuth child WebView modal layer; after Google sign-in returns to `antigravity.google.com`, it closes automatically and refreshes the main page.
- **Headless engine without freezing the network**
  - `HeadlessWebView` stays `VISIBLE` and full-size, blocking only drawing and input; meanwhile `setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)` keeps the renderer and WebSocket from being throttled during foreground/background switches.
  - In lightweight mode, going to the background starts a Warm Hold foreground window for up to 10 minutes; after timeout it downgrades to `RENDERER_PRIORITY_BOUND` and stops the service.
- **Network recovery and self-healing**
  - `NetworkMonitor` listens for `NET_CAPABILITY_INTERNET + NET_CAPABILITY_VALIDATED` and triggers a debounced reload (3 s) when the network recovers.
  - `keepalive_inject.js` maintains visibility events and watchdog heartbeats, prefers the page's own reconnect button, and falls back to a native reload of the current URL.
- **Resource blocking (prevents media/font consumption and page leakage)**
  - Settings layer: `loadsImagesAutomatically = false`, `blockNetworkImage = true`, `mediaPlaybackRequiresUserGesture = true`.
  - Request layer: `shouldInterceptRequest` returns 204 for image, video, audio, and font extensions (`png/jpg/webp/svg/avif/ico`, `mp4/webm/m3u8/mpd/mp3/ogg/wav`, `woff/woff2/ttf/otf/eot`, etc.), `Sec-Fetch-Dest`, `Accept`, and `fonts.googleapis.com` / `fonts.gstatic.com` / `videoplayback`.
  - JS layer: document-start injection of `headless_guard.js` disables media loading/playback and interfaces such as `FontFace` / `MediaSource`.
- **PC Bridge client**
  - `BridgeClient` handles URL normalization, token injection (`X-Bridge-Token`), timeouts, response-size limits, caching, and SSE stream reading.
  - `SecretStore` encrypts the bridge token with Android Keystore; legacy plaintext is migrated and cleared automatically.
  - Only HTTPS, or HTTP to private networks / loopback / CGNAT / Tailscale, is allowed; public-IP cleartext is rejected.
- **FCM receive and tunnel switching**
  - The app initializes Firebase at runtime in order: `assets/fcm-config.json` → app-private cache → authenticated `GET /fcm/client-config` from the paired PC bridge (no Gradle plugin, no hardcoded keys).
  - The bridge only returns public client fields, which are format-validated and cached in app-private storage; the service-account private key never reaches the phone.
  - `FcmConfig` obtains the device token and reports it via `POST /fcm/register`; `PushService` receives data-only messages.
  - On receiving `event_type=bridge_url_update`, it validates the new URL and updates the local bridge address automatically, enabling seamless switching after the Cloudflare Quick Tunnel domain changes.

### 2.3 PC Bridge and Cloudflare Tunnel Implementation

#### Startup order (`pc/bridge_autostart.py`)

1. Check every 6 seconds whether the Antigravity process is running.
2. Generate or read a random bridge token (`pc/bridge-token.txt`, permission-protected and never committed).
3. Start `bridge_server.py --host 0.0.0.0 --port 8765 --token <token> --lan-auto-pair`.
4. Find and start `cloudflared`:
   - **Quick Tunnel (default)**: `cloudflared tunnel --protocol http2 --url http://127.0.0.1:8765 --no-autoupdate`; parses `https://<random>.trycloudflare.com` from stderr and writes it to `pc/bridge-tunnel-url.txt`.
   - **Named Tunnel (permanent domain)**: when `CLOUDFLARE_TUNNEL_TOKEN` / `pc/cloudflared-token.txt` exists, runs `cloudflared tunnel --protocol http2 run --token ...` and reads the fixed public URL from `pc/bridge-public-url.txt`.
5. When the tunnel URL changes, calls `pc/fcm_push.py` to push `bridge_url_update` to all paired devices' FCM tokens (no shared Topic).
6. When Antigravity exits, stops Bridge and `cloudflared` automatically and cleans up the URL file.

Helper commands:

```powershell
python pc\bridge_autostart.py                  # Run the supervisor loop in foreground (auto-started by plugin MCP when Antigravity opens)
python pc\bridge_autostart.py --install-startup # Clean up legacy boot/login entries (now auto-started with Antigravity via plugin MCP)
python pc\bridge_autostart.py --status          # Show tunnel mode and current URL
python pc\bridge_autostart.py --no-tunnel       # Run LAN-only Bridge without a tunnel
```

#### Authentication and security

- All HTTP endpoints (including `/health`) verify `X-Bridge-Token`; only `POST /pair/exchange` is an unauthenticated endpoint for one-time pairing-code exchange.
- Tokens are long random values stored encrypted with AES/Keystore on the phone; they are never written to logs or distributed with the repository.
- Pairing codes are valid for 60 seconds by default, single-use, destroyed immediately after 3 failed attempts, and globally rate-limited per source; `/pair/rotate` rotates the QR code.
- LAN auto-pairing uses UDP 45876 broadcast discovery + one-time pairing-code exchange; you can also scan the `ag_bridge_pair` JSON QR code.
- Release Android `network_security_config` disallows global cleartext and allows only localhost loopback; the debug variant allows private-LAN HTTP for local integration testing.
- The audit log `pc/bridge-audit.log` records only actions and metadata, never tokens, keys, or terminal input contents.

#### Main endpoints

| Method | Path | Description |
| :--- | :--- | :--- |
| `GET` | `/health` | Service health, version, protocol capabilities, FCM configuration, and online terminal count |
| `POST` | `/pair/create` | Generate a one-time pairing code after auth (or CLI `--pair`) |
| `POST` | `/pair/exchange` | Unauthenticated pairing-code exchange; returns a one-time token |
| `POST` | `/pair/rotate` | Rotate the pairing code / QR code |
| `POST` | `/fcm/register` | Register/update a device FCM token (up to 8 devices) |
| `GET` | `/fcm/client-config` | Authenticated sanitized public Firebase client config (never the service-account private key) |
| `GET` | `/context?conversationId=&modelName=` | Estimate context usage and model limit per conversation |
| `GET` | `/conversation/recent?conversationId=&limit=30` | Read recent conversation summary (cold-start snapshot fallback) |
| `GET` | `/presence` | Whether the PC is in use and the reason |
| `GET` | `/status` | Aggregated Bridge, presence, and keep-alive heartbeat status |
| `POST` | `/notify` | Send a notification (title, body, deep link, event type) |
| `GET` | `/terminal/list` | List PC terminal sessions |
| `POST` | `/terminal/new` | Create a PowerShell/CMD session |
| `POST` | `/terminal/input` | Send input to a session |
| `GET` | `/terminal/output?session_id=&since=` | Incrementally read output |
| `GET` | `/terminal/stream?session_id=&since=` | SSE live output stream (up to 4 concurrent streams) |
| `POST` | `/terminal/close` | Close a terminal session |

### 2.4 FCM Push Implementation

The recommended path is the one-click script, which gives every user a dedicated Firebase project (nothing shared, and no real credentials in the repository):

1. On Windows, double-click `pc\setup_firebase.cmd` or run `python pc\setup_firebase.py`. The script signs in to Google with an isolated local `gcloud` config, creates a dedicated project (or reuses one via `--project-id`), enables Firebase/FCM APIs, and registers the Android app `com.antigravity.remoteapp`; if `gcloud` is missing, Windows can download the official portable build into local app data.
2. The script writes the sanitized client config locally to `app/src/main/assets/fcm-config.json` and to `fcm-client-config.json` in the runtime config directory, then creates a service account with only `roles/firebasecloudmessaging.admin` and saves its private key to `pc/fcm-service-account.json` (kept local only; never committed or bundled in the APK).
3. Restart the PC Bridge (`python pc\bridge_autostart.py`). Pairing still uses the existing QR code / pairing-code flow.
4. After pairing with the bridge, the app automatically fetches the public client config via authenticated `GET /fcm/client-config`, initializes Firebase, and reports its token through `POST /fcm/register`; the PC stores it in `fcm_devices.json` in the config directory. No APK rebuild is required per phone.
5. The service account is only used by `pc/fcm_push.py` on the PC (requires `python -m pip install google-auth`); override default paths with `FCM_SERVICE_ACCOUNT` or `FCM_CLIENT_CONFIG`. `--dry-run` only prints the plan without network calls or file changes.
6. For manual setup, you can still create an Android app in the Firebase console, download `google-services.json`, run `python pc/make_fcm_config.py <path-to-google-services.json>` to generate local `app/src/main/assets/fcm-config.json`, and place the service-account JSON at `pc/fcm-service-account.json`.
7. Push examples:

```powershell
python pc\setup_firebase.py --dry-run
python pc\setup_firebase.py
python pc\fcm_push.py --title "Build finished" --body "Task completed" --deep-link "https://antigravity.google.com/c/<uuid>"
python pc\fcm_push.py --title "Status" --body "PC is in use" --using-pc auto
```

- When `using_pc=true`, the silent channel `alert_silent_channel` is used; when `using_pc=false`, the ring/vibrate channel `alert_loud_channel` is used.
- `presence.py` determines PC activity from Windows last-input time, lock/session state, fullscreen processes, and meeting processes.
- Deep links only accept official HTTPS domains; non-official URLs are rejected and logged.

### 2.5 Context Usage and Remote Terminal

- **Context usage**: the PC reads `~/.gemini/antigravity/brain/<conversationId>/.system_generated/logs/transcript.jsonl`, counts `content/thinking/tool_calls` by JS character length, resets on `CHECKPOINT/SYSTEM` and marks compaction; the token estimate is `ceil(chars / 4)`; the model context window comes from `custom_models.json`. Phone-side `context_usage.js` binds strictly to conversation ID and model name to avoid values leaking across conversations.
- **Remote terminal**: after biometric verification on the phone, a 60-second one-time `TerminalGate` is issued and `TerminalActivity` opens; the PC runs PowerShell/CMD through persistent child-process pipes, supports 4 concurrent sessions, and reclaims sessions after 30 minutes idle; if SSE is unavailable it automatically falls back to `/terminal/output?since=` polling; `AnsiSpanParser` renders ANSI colors and styles.

---

## 3. Directory Structure

```text
.
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── keepalive_inject.js     # anti-sleep, visibility spoofing, reconnect watchdog
│       │   ├── context_usage.js        # per-conversation context usage pill
│       │   ├── snapshot_extract.js     # cold-start recent-message snapshot extraction
│       │   ├── shell_ui.js             # dual-frame SPA native shell bridge
│       │   ├── headless_guard.js       # early blocking of media/fonts in headless mode
│       │   ├── mobile_patch.css        # hot-editable style injection
│       │   └── fonts/gemini_sans.ttf
│       ├── res/
│       └── java/com/antigravity/remoteapp/
│           ├── MainActivity.kt         # native shell, layout, OAuth, overlay, diagnostics
│           ├── HeadlessWebView.kt      # no-draw/no-input WebView
│           ├── WebViewHolder.kt        # singleton WebView, WebSettings, DocumentStart injection
│           ├── KeepAliveService.kt / BootReceiver.kt / NetworkMonitor.kt
│           ├── AndroidBridge.kt        # JS ↔ native bridge
│           ├── BridgeClient.kt / BridgeAutoDiscovery.kt / BridgePairParser.kt
│           ├── FcmConfig.kt / PushService.kt / AlertNotificationManager.kt
│           ├── SecretStore.kt / AppPrefs.kt / OutboxStore.kt
│           ├── TerminalActivity.kt / AnsiSpanParser.kt
│           ├── ConversationsView.kt / ProfileView.kt / Settings*.kt
│           ├── SnapshotOverlayView.kt / ChatSnapshotStore.kt / ShellCache.kt
│           └── QrPayloadParser.kt / QrScannerActivity.kt
├── pc/
│   ├── bridge_server.py                # PC Bridge HTTP/SSE service
│   ├── bridge_autostart.py             # Antigravity + Bridge + Cloudflare Tunnel supervisor
│   ├── fcm_push.py                     # FCM HTTP v1 push script
│   ├── presence.py                     # PC activity detection
│   ├── make_fcm_config.py              # google-services.json -> fcm-config.json
│   ├── setup_firebase.py               # one-click dedicated Firebase project and local config
│   ├── setup_firebase.cmd              # Windows double-click launcher
│   └── keep_remote_alive.ps1           # host keep-alive check/recovery script
├── templates/
│   ├── fcm-config.template.json        # sanitized client config template (placeholders)
│   └── fcm-service-account.template.json # service-account JSON shape template (placeholders)
├── gradle/wrapper/ / gradlew / gradlew.bat / settings.gradle.kts / build.gradle.kts
├── .gitattributes
├── release-whitelist.txt               # release file allowlist (no secrets/temp/personal data)
├── README.en.md
└── README.md
```

---

## 4. Requirements and Build

- JDK 17
- Android SDK Platform 35 / Build-Tools
- Gradle Wrapper 8.9 (included in the project)
- Python 3.10+ (to run PC Bridge / FCM scripts; `google-auth` is required to send FCM pushes)
- Windows host (for Antigravity Remote Control and the optional local model proxy)
- Google Cloud CLI (optional, used by the one-click Firebase setup script; Windows can download a portable build into local app data if missing)
- `cloudflared` (optional; required when enabling the public tunnel)

### 4.1 Build the Android APK

```powershell
# Configure local JDK and Android SDK (adjust paths for your machine)
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"

# Debug APK
.\gradlew.bat --no-daemon assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk

# Release APK (configure signing first; see below)
.\gradlew.bat --no-daemon assembleRelease
```

### 4.2 Optional Release Signing

Copy `keystore.properties.example` to `keystore.properties` (keep it local; do not commit it), or provide `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` via environment variables. Upgrading in place requires the same signing key; otherwise Android refuses to overwrite and WebView login state is lost.

### 4.3 Install on the Phone

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -W -n com.antigravity.remoteapp/.MainActivity
```

### 4.4 Network Connectivity Setup Guide (Linux & Windows)

#### Step 1: LAN & Firewall Setup (Works on Same Wi-Fi)

- **Linux (allow LAN ports if `ufw` is active)**:
  ```bash
  sudo ufw allow from 192.168.0.0/16 to any port 19876:19877 proto tcp
  sudo ufw allow from 192.168.0.0/16 to any port 45877 proto udp
  # Optional: if also using Tailscale
  sudo ufw allow in on tailscale0 to any port 19876:19877 proto tcp
  ```
- **Install the PC Bridge plugin (recommended)**: the PC Bridge is bundled inside the `antigravity-remote-bridge` plugin, so it runs without keeping the source repository around.
  ```bash
  python3 pc/install_plugin.py            # first install: copies the plugin and bundles pc/, relay/, templates/
  python3 pc/install_plugin.py --update   # update: overwrites code, preserves token, port, FCM/relay state
  ```
  The installer migrates existing state files (`bridge-token.txt`, `bridge-port.txt`, ...) from the repo `pc/` into the plugin only if the plugin has none, so the phone does not need to be re-paired. Restart Antigravity afterwards and the plugin starts the Bridge from its own bundled `pc/`.
- **Start PC Bridge supervisor and pair once**:
  ```bash
  # Linux (use `python` on Windows)
  python3 pc/bridge_autostart.py --install-startup   # Optional: clean up legacy boot/login entries (auto-starts when Antigravity opens)
  python3 pc/bridge_autostart.py                     # Manual foreground start (normally unnecessary when opened via Antigravity)
  python3 pc/open_pair_window.py                     # In a second terminal: opens 120s LAN pair window
  ```
  Open the Android app on the same Wi-Fi within 120 seconds; it automatically discovers `http://<PC-LAN-IP>:19876` and exchanges the one-time pairing code for an encrypted token.

#### Step 2: Primary Remote Path (Cloudflare Tunnel)

Install `cloudflared` on `PATH` (Linux: `/usr/bin/cloudflared` or `~/.local/bin/cloudflared`; Windows: standard install path):
- **Quick Tunnel (zero config)**: restart `bridge_autostart.py` to publish `https://*.trycloudflare.com` automatically.
- **Named Tunnel (fixed domain, optional)**: place the tunnel token in `pc/cloudflared-token.txt` and fixed URL in `pc/bridge-public-url.txt`.

#### Step 3: Cloud Run Dual-Insurance Relay (Google Cloud: Antigravity Apps, Optional)

1. Deploy the zero-dependency `relay/` directory to **Google Cloud: Antigravity Apps / Cloud Run**:
   ```bash
   gcloud run deploy antigravity-remote-relay \
     --source ./relay \
     --region us-central1 \
     --allow-unauthenticated \
     --max-instances 1 \
     --timeout 3600 \
     --set-env-vars "RELAY_TOKEN=$(cat pc/bridge-token.txt)"
   ```
   Verify `https://<your-app>.cloud.run/_relay/status` returns `"configured": true`.
2. Create `pc/relay-url.txt` containing `https://<your-app>.cloud.run`.
3. Restart `bridge_autostart.py`:
   - Normal traffic stays on Cloudflare; Cloud Run only receives a ~50 ms `POST /_relay/endpoint` update and scales back to 0 (near-zero free-tier usage).
   - If Cloudflare fails or drops while Antigravity is logged in, PC opens `pc/relay_client.py` to keep the phone seamlessly connected via Cloud Run until Cloudflare recovers.

#### Step 4: Self-Hosted FCM Push (Optional, for Notifications & Dual URL Delivery)

- Windows: double-click `pc\setup_firebase.cmd` or run `python pc\setup_firebase.py`
- Linux: run `./pc/setup_firebase.sh` or `python3 pc/setup_firebase.py`
- Restart `bridge_autostart.py`; paired phones automatically fetch the public client config and register their FCM token.

### 4.5 Local Proxy and Model Link

Ensure the local model proxy `http://127.0.0.1:50999` and `agy remote-control` on the host are ready after boot before delayed services start; point `CLOUD_CODE_URL` to the local proxy, and select the local Remote Control instance and custom model on the phone. Remote terminal and bridge share the same token authentication.

---

## 5. Security and Privacy Conventions

Please note when using and distributing:

- Do not expose the bridge service directly over plaintext HTTP on the public internet; for public access, use Cloudflare Tunnel HTTPS or a TLS-terminating reverse proxy.
- Use a long random value for the bridge token; if it leaks, rotate it immediately and pair again.
- FCM does not use a shared Topic, avoiding arbitrary subscriptions to pushes; devices must join via a one-time pairing QR code.
- Each user runs the one-click script to create their own Firebase project; the APK and repository contain no real Firebase credentials. The PC Bridge only serves validated public client fields to authenticated devices; the service-account private key stays on the PC and is never logged.
- The main WebView renders no page pixels and blocks image, audio, video, and font resources; the only visible WebView is the OAuth popup used for Google sign-in.
- The remote terminal is gated by biometric verification and a 60-second one-time token; the PC side can add `--no-terminal` to disable terminal capability.

---

## 6. Known Boundaries

- The main WebView is now a headless engine and no longer outputs pixels; conversation-card UI that relied on WebView rendering needs to be gradually replaced by native chat UI. Currently the native shell mainly hosts Conversations / Profile / Settings / Notifications / Terminal / Diagnostics / floating menu screens.
- The OAuth child WebView must remain visible to complete Google sign-in; it is the only WebView that retains rendering.
- The PC terminal is implemented with child-process pipes; `Ctrl+C` is simulated by terminating and recreating the current shell session and is not fully equivalent to a real ConPTY interrupt.
- The repository contains no real Firebase credentials; each user creates their own Firebase project, client config, and service account via the one-click script in Section 2.4.
- Long-term background keep-alive on real devices, OEM battery policies, real QR pairing, and long-running terminal network switching still require verification on actual devices.
