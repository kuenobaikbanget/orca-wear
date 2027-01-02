<div align="center">
  <img src="assets/logo/orca-wear-symbol-amoled.svg" alt="Orca Wear — Dorsal Echo" width="120" height="120" />
  <h1>Orca Wear</h1>
  <p>
    <strong>Minimalist pure-black AMOLED voice-first chat app for Wear OS</strong><br />
    Talk to your Orca agents or custom webhook bots directly from your wrist — no custom backend required.
  </p>
  <p>
    <a href="https://github.com/kuenobaikbanget/orca-wear/releases/latest">
      <img src="https://img.shields.io/github/v/release/kuenobaikbanget/orca-wear?style=flat-square&color=38BDF8&label=release" alt="Latest Release" />
    </a>
    <img src="https://img.shields.io/badge/Wear%20OS-API%2030--35-000000?style=flat-square&logo=wearos&logoColor=FFFFFF" alt="Wear OS API 30-35" />
    <img src="https://img.shields.io/badge/Kotlin-Compose%20for%20Wear%20OS-7F52FF?style=flat-square&logo=kotlin&logoColor=FFFFFF" alt="Kotlin + Jetpack Compose" />
    <img src="https://img.shields.io/badge/Bridge-Python%203%20stdlib-3776AB?style=flat-square&logo=python&logoColor=FFFFFF" alt="Python 3 stdlib" />
  </p>
  <p>
    <a href="#features">Features</a> ·
    <a href="#architecture">Architecture</a> ·
    <a href="#installation">Installation</a> ·
    <a href="#configuration">Configuration</a> ·
    <a href="#self-hosting-ntfy">Self-Hosting ntfy</a> ·
    <a href="#bridge-server">Bridge Server</a>
  </p>
</div>

---

## Features

### Watch Experience
- **Pure-Black AMOLED UI** — Designed for round AMOLED watches (`466×466`) with curved Wear OS `TimeText`, rotary-crown scrolling, native swipe-back (`SwipeToDismissBox`), and a compact top bot-switcher pill with unread badges.
- **Voice-First + Keyboard Fallback** — High-contrast **`Bicara`** pill launches native Wear OS speech recognition (`Auto` / `Indonesia` / `English`), paired with quick-reply chips (`Status?`, `Cek PR`, `Lanjut`) and system keyboard input (`RemoteInput`).
- **Wear OS Tile** — Quick-launch AMOLED pills with circular bot avatars (`OrcaWearTileService`) that open straight into a bot thread and immediately trigger voice input.
- **Rich Replies & Attachments** — Lightweight depth-capped (`MAX_INLINE_DEPTH = 8`) markdown renderer (`**bold**`, `*italic*`, `` `code` ``, fenced blocks, bullets), memory-safe `ntfy` image previews with fullscreen viewer, awaiting-reply indicator (`90s` timeout), and tap-to-retry error states.

### Messaging & Background Sync
- **2-Way Messaging (Webhook + `ntfy`)** — Sends `POST` JSON `{"bot":"<id>","source":"orca-wear","via":"voice|keyboard","text":"<msg>"}` with optional per-bot Bearer auth (`webhookToken`), and streams replies from `<ntfyBaseUrl>/<ntfyTopic>/json` with cursor resume and ID deduplication.
- **Smart Background Modes** — Switchable in the bot picker between **`Smart 15m`** (listens 15 minutes after each message sent), **`Always-On`**, and **`Mati`** (off). A single-stream foreground service (`NtfyListenerService`) delivers high-importance notifications with Wear OS **Direct Reply**.
- **Per-Bot Threads & Custom Avatars** — Persists the last 50 messages per bot locally in `filesDir` and loads custom `128×128` PNG avatars from `<externalFilesDir>/avatars/<botId>.png` (with accent-colored initial fallback).

### Security & Bridge
- **Backup & Token Hardening** — Excludes `bots.local.json` and local chat history from Android cloud backup and device-to-device transfer (`dataExtractionRules` / `fullBackupContent`), and only attaches the `ntfy` Bearer token when an image attachment matches `ntfyBaseUrl`.
- **Zero-Dependency Python Bridge (`bridge/`)** — Optional stdlib-only HTTP server supporting `orca_agent` and arbitrary `command` runners, markdown pipe-table conversion, ordered `[1/N]` reply chunking, constant-time Bearer auth, `30s` pre-auth read timeout, and bounded worker concurrency.
- **Zero-ADB Setup & OTA Config** — Pull config with **Sinkronkan Config**, push it with authenticated `PUT /client-config`, or pair a fresh watch using a one-time six-digit code, RemoteInput phone paste, or the on-watch numpad.

---

## Architecture

```text
Wear OS Watch (app/)
  ├── Outbound: POST <webhookUrl>  (Authorization: Bearer <webhookToken>)
  │     └──▶ Bridge (bridge/orca_wear_bridge.py) on PC / VPS
  │            ├── runs bot (orca_agent or command)
  │            └── POST <ntfyBaseUrl>/<ntfyTopic>  (Authorization: Bearer <bridge-wo-token>)
  └── Inbound:  GET  <ntfyBaseUrl>/<ntfyTopic>/json  (Authorization: Bearer <watch-ro-token>)
                ▲
                └── Self-hosted ntfy (recommended) or hosted ntfy.sh
```

---

## Installation

### Option 1: Download Prebuilt APK (Fastest)

Grab the latest release APK (`~2.6 MB`, R8-minified) from [**GitHub Releases**](https://github.com/kuenobaikbanget/orca-wear/releases/latest), then sideload it over ADB (steps below).

### Option 2: Build from Source

> Requires Android SDK configured in `local.properties` (`sdk.dir=/path/to/Android/Sdk`) and JDK 17–25 (e.g. Android Studio's JBR at `/opt/android-studio/jbr`).

```bash
# Run unit tests + build debug APK
JAVA_HOME=/opt/android-studio/jbr ./gradlew testDebugUnitTest assembleDebug

# Build minified release APK (R8 + resource shrinking, ~2.6 MB)
JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleRelease
```

Outputs:
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release-unsigned.apk`

### Sideload to Wear OS (ADB over Wi-Fi)

1. On your watch, enable **Developer options** (**Settings → System → About → Versions** → tap **Build number** 7 times).
2. Enable **ADB debugging** and **Wireless debugging** under **Settings → Developer options**.
3. Ensure your watch and PC are on the same Wi-Fi network, then pair once and connect:
   ```bash
   adb pair <WATCH_IP>:<PAIRING_PORT>      # first time only
   adb connect <WATCH_IP>:<DEBUG_PORT>
   adb devices
   ```
4. Install the APK (`-r` preserves chat history and permissions):
   ```bash
   adb -s <WATCH_IP>:<DEBUG_PORT> install -r orca-wear-v1.1.0-release-signed.apk
   ```

<details>
<summary>Signing an unsigned release APK yourself</summary>

```bash
APKSIGNER=$(find ~/Android/Sdk/build-tools -name apksigner | sort -V | tail -n 1)
"$APKSIGNER" sign \
  --ks ~/.android/debug.keystore \
  --ks-key-alias androiddebugkey \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out /tmp/orca-wear-release-signed.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk

adb -s <WATCH_IP>:<DEBUG_PORT> install -r /tmp/orca-wear-release-signed.apk
rm -f /tmp/orca-wear-release-signed.apk
```
*(Swap in your own release keystore if you sign builds with a dedicated key.)*

</details>

---

## Configuration

1. Copy the example config (`bots.local.json` is gitignored so tokens and URLs never get committed):
   ```bash
   cp bots.example.json bots.local.json
   chmod 600 bots.local.json
   ```
2. Edit `bots.local.json` with your `ntfyBaseUrl`, `ntfyTopic`, read-only `ntfyToken`, and per-bot `webhookUrl` + `webhookToken`:
   ```json
   {
     "ntfyBaseUrl": "https://<your-vps-hostname>",
     "ntfyTopic": "orca-wear-your-private-topic",
     "ntfyToken": "tk_your_watch_readonly_token",
     "bots": [
       { "id": "assistant", "name": "Assistant", "host": "Local PC", "accentHex": "#38BDF8", "webhookUrl": "https://<host-1>:10000/webhook", "webhookToken": "your-bot-1-token" },
       { "id": "ops", "name": "Ops Bot", "host": "Server 1", "accentHex": "#FBBF24", "webhookUrl": "https://<host-2>:10000/webhook", "webhookToken": "your-bot-2-token" },
       { "id": "dev", "name": "Dev Bot", "host": "Server 2", "accentHex": "#34D399", "webhookUrl": "https://<host-3>:10000/webhook", "webhookToken": "your-bot-3-token" }
     ]
   }
   ```
3. *(Optional)* Place custom `128×128` PNG avatars in `./avatars/<botId>.png` (e.g. `avatars/assistant.png`).
4. Push config & avatars to the watch (validates JSON syntax first):
   ```bash
   ./scripts/push-config.sh
   # With multiple ADB devices connected:
   ADB_SERIAL=<WATCH_IP>:<DEBUG_PORT> ./scripts/push-config.sh
   ```

5. *(Optional — no ADB)* Create a one-time code on the bridge host, then open **Hubungkan / Pair Jam → Tempel Link / Kode** on the watch and paste the shown `https://bridge.example.com#482917` link. Watches with an existing bridge URL can type the six digits directly on the numpad:
   ```bash
   curl -X POST http://127.0.0.1:8788/pair/create \
     -H "Authorization: Bearer $WEBHOOK_TOKEN" \
     -H "Content-Type: application/json" -d '{}'
   ```

| Priority | Location | Notes |
| :---: | :--- | :--- |
| **1** | `/sdcard/Android/data/dev.kueno.orcawear/files/bots.local.json` | Runtime override pushed via ADB, OTA sync, or pairing |
| **2** | `app/src/main/assets/bots.local.json` | Optional local build-time override (gitignored) |
| **3** | `app/src/main/assets/bots.example.json` | Bundled demo mode fallback |

---

## Self-Hosting `ntfy`

> **Recommended:** Public `https://ntfy.sh` topics without a paid reservation are world-readable and world-writable to anyone who knows the topic name. Self-hosting `ntfy` on an always-on VPS (~25 MB RAM) gives you `auth-default-access: deny-all` and least-privilege Bearer tokens for free.

<details>
<summary>Step-by-step Docker + least-privilege token + Tailscale Funnel guide</summary>

1. Create `~/orca-ntfy/etc/server.yml` on your VPS:
   ```yaml
   base-url: "https://<your-vps-hostname>"
   listen-http: ":80"
   cache-file: "/var/cache/ntfy/cache.db"
   cache-duration: "48h"
   attachment-cache-dir: "/var/cache/ntfy/attachments"
   attachment-total-size-limit: "100M"
   attachment-file-size-limit: "15M"
   attachment-expiry-duration: "24h"
   auth-file: "/var/lib/ntfy/user.db"
   auth-default-access: "deny-all"
   behind-proxy: true
   enable-login: true
   ```
2. Start `ntfy` bound to localhost:
   ```bash
   mkdir -p ~/orca-ntfy/{etc,cache,lib}
   docker run -d --name orca-ntfy --restart unless-stopped \
     -p 127.0.0.1:2586:80 \
     -v ~/orca-ntfy/etc:/etc/ntfy \
     -v ~/orca-ntfy/cache:/var/cache/ntfy \
     -v ~/orca-ntfy/lib:/var/lib/ntfy \
     binwiederhier/ntfy serve
   ```
3. Create separate least-privilege users & tokens (**read-only** for the watch, **write-only** for bridges):
   ```bash
   TOPIC="orca-wear-$(openssl rand -hex 12)"
   docker exec -e NTFY_PASSWORD="$(openssl rand -hex 24)" orca-ntfy ntfy user add --role=user orca-watch
   docker exec -e NTFY_PASSWORD="$(openssl rand -hex 24)" orca-ntfy ntfy user add --role=user orca-bridge
   docker exec orca-ntfy ntfy access orca-watch "$TOPIC" ro
   docker exec orca-ntfy ntfy access orca-bridge "$TOPIC" wo
   docker exec orca-ntfy ntfy token add --label="watch-ro" orca-watch
   docker exec orca-ntfy ntfy token add --label="bridge-wo" orca-bridge
   ```
4. Expose over public HTTPS (the watch does **not** need Tailscale VPN):
   ```bash
   # Via Tailscale Funnel (automatic TLS):
   sudo tailscale funnel --bg --https=443 http://127.0.0.1:2586
   ```
   *(Or reverse-proxy `127.0.0.1:2586` via Caddy/Nginx at root path `/`.)*
5. Verify the auth matrix:
   - Unauthenticated `GET`/`POST` to `https://<your-vps-hostname>/$TOPIC` → **`403`**
   - `orca-watch` token: `GET` → **`200`**, `POST` → **`403`**
   - `orca-bridge` token: `POST` → **`200`**, `GET` → **`403`**

</details>

---

## Bridge Server

Optional zero-dependency Python 3 server (`bridge/`) that receives watch webhooks, executes bots (`orca_agent` or any `command`), cleans & splits replies for small watch screens, and publishes them to `ntfy`. It also provides authenticated OTA config push (`PUT /client-config`) and one-time watch pairing (`POST /pair/create`, public `POST /pair/claim`). OTA updates hot-reload and persist to a mode-`0600` sidecar; pairing codes are memory-only and single-use.

```bash
cd bridge
cp bridge.config.example.json bridge.config.json   # set tokens, ntfy_base_url, ntfy_topic, ntfy_token, bots
chmod 600 bridge.config.json
python3 orca_wear_bridge.py                        # listens on http://127.0.0.1:8788
python3 -m unittest discover -s bridge -v          # run unit tests
```

> **Note:** Runner config loads once at startup; restart after code, runner-config, or token changes. `PUT /client-config` is the exception: watch config hot-reloads immediately and is overlaid from `client_config.override.json` on subsequent starts.

See [`bridge/README.md`](bridge/README.md) for systemd, Tailscale Funnel, Caddy, and Cloudflare Tunnel setup guides.

---

## Project Layout & Docs

- [`app/`](app/) — Wear OS Kotlin + Jetpack Compose application
- [`bridge/`](bridge/) — Zero-dependency Python 3 webhook-to-ntfy bridge ([docs](bridge/README.md))
- [`assets/logo/`](assets/logo/) — Dorsal Echo vector brand marks (AMOLED badge, monochrome white & black)
- [`scripts/push-config.sh`](scripts/push-config.sh) — JSON validator + ADB config/avatar push helper
- [`AGENTS.md`](AGENTS.md) — Operational guide, verification commands, and security invariants
