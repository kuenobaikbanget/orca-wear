# Orca Wear (`orca-wear`)

Standalone Wear OS 5 voice-first minimalist chat app (Grok-style pure-black AMOLED UI) built for **Xiaomi Watch 2 Pro** (46mm round AMOLED 466×466, rotary crown) to chat with your Orca bots (**Cola**, **Betmen**, **Cimol**) without a custom backend.

## Features

- **Pure-black AMOLED Grok-style UI**: curved Wear OS `TimeText`, compact clickable top bot switcher pill, rotary-crown scrollable chat thread, crisp dark/zinc bubbles, and sending/thinking/retry states.
- **Voice-First + Secondary Keyboard**:
  - Dominant high-contrast white **`Bicara`** pill launching native Wear OS speech recognition (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`, supports Indonesian & English).
  - Secondary dark keyboard icon button opening quick-reply chips (`Status?`, `Cek PR`, `Lanjut`) + native Wear OS system keyboard / Gboard via `RemoteInputIntentHelper`.
- **Per-Bot Threads & Local Persistence**: separate chat histories (last 50 messages per bot) and settings (`Voice Auto-Send`, active bot) persisted locally in app `filesDir`.
- **2-Way Messaging (Webhook + ntfy)**:
  - **Outbound**: `POST` JSON `{"bot":"<id>","source":"orca-wear","via":"voice|keyboard","text":"<msg>"}` to each bot's `webhookUrl` (gracefully runs in demo mode if blank). Optional per-bot **`webhookToken`** is sent as `Authorization: Bearer <token>` for webhook auth.
  - **Inbound**: NDJSON stream from `<ntfyBaseUrl>/<ntfyTopic>/json?since=24h` (optional Bearer token), routing replies by `title` to the matching bot and deduplicating by `id`. Reconnects resume from the last received event time instead of re-fetching 24h.
- **Smart Background Notifications**: choose per-app mode in the bot switcher sheet — **`Smart 15m`** (listens for 15 minutes after each message you send), **`Always-On`**, or **`Mati`** (off). While the app is backgrounded, a foreground service (`NtfyListenerService`) keeps the single ntfy stream alive and posts high-importance reply notifications with a Wear OS **Direct Reply** action; tapping a notification opens that bot's thread. Unread badges appear on the switcher pill and bot rows.
- **Voice Language Toggle**: `Auto` / `Indonesia` (`id-ID`) / `English` (`en-US`) sets the speech recognizer language explicitly.
- **Awaiting-Reply Indicator**: after a successful send with ntfy configured, a "bot lagi mikir" thinking bubble shows until the reply arrives (90s auto-timeout). Failed sends show the concise reason, e.g. `Gagal (401) • Ketuk coba lagi`.
- **Zero-Dependency Python Bridge (`bridge/`)**: optional stdlib-only server that receives the watch webhooks, runs your bots (Orca agent session or any command), formats & splits long replies into ordered chunks for the watch, and publishes them to ntfy. Hardened with 30s pre-auth read timeout and bounded worker concurrency. See [`bridge/README.md`](bridge/README.md).
- **Rich Markdown & Image Attachments**: lightweight depth-capped (`MAX_INLINE_DEPTH = 8`) markdown renderer for bot bubbles (`**bold**`, `*italic*`, `` `code` ``, fenced code blocks, bullets) plus memory-safe ntfy image attachment previews with fullscreen viewer.
- **Real Bot Avatars + Runtime Overrides**: bundled 128×128 `avatar_cola.png`, crisp initial badges for `betmen` (`#FBBF24`) & `cimol` (`#34D399`), plus runtime PNG overrides loaded from `<externalFilesDir>/avatars/<botId>.png`.
- **Wear OS Tile (`OrcaWearTileService`)**: quick-launch AMOLED pills with circular bot avatars that open directly into that bot's thread and immediately start voice input.
- **Backup Hardening**: Android `dataExtractionRules` (API 31+) and `fullBackupContent` (API 30) exclude `bots.local.json` and local chat history (`filesDir`) from cloud backup and device-to-device transfer.

## Building

> Note: Ensure `local.properties` points to your Android SDK (`sdk.dir=/path/to/Android/Sdk`) and use JDK 17–25 (e.g. Android Studio's JBR at `/opt/android-studio/jbr`).

```bash
# Run unit tests + build debug APK
JAVA_HOME=/opt/android-studio/jbr ./gradlew testDebugUnitTest assembleDebug

# Build minified release APK (R8 + resource shrinking, ~2.6 MB)
JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleRelease
```

APK outputs:
```text
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release-unsigned.apk
```

## Sideloading to Xiaomi Watch 2 Pro (ADB over Wi-Fi)

1. On the watch, enable **Developer options**:
   - **Settings → System → About → Versions** → tap **Build number** 7 times.
2. Enable **ADB debugging** and **Wireless debugging**:
   - **Settings → Developer options → ADB debugging** (ON)
   - **Settings → Developer options → Wireless debugging** (ON)
3. Connect the watch and your PC to the same Wi-Fi network.
4. Pair once (using the pairing IP:port and 6-digit code shown on the watch):
   ```bash
   adb pair <WATCH_IP>:<PAIRING_PORT>
   ```
5. Connect to the watch's debugging IP:port (shown on the Wireless debugging screen):
   ```bash
   adb connect <WATCH_IP>:<DEBUG_PORT>
   adb devices
   ```
6. Install the APK (recommended: signed release build for smaller size and better performance):
   ```bash
   # Sign release APK (replace keystore with your own release keystore if you use one)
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
   *(Or install the debug build directly with `adb -s <WATCH_IP>:<DEBUG_PORT> install -r app/build/outputs/apk/debug/app-debug.apk`.)*

## Self-Hosting `ntfy` (Recommended)

Public `https://ntfy.sh` topics without a paid reservation are world-readable and world-writable to anyone who knows the topic name. Self-hosting `ntfy` on an always-on Linux VPS gives you `auth-default-access: deny-all` and least-privilege Bearer tokens for free (RAM ~25 MB).

1. On your VPS, create `/home/<user>/orca-ntfy/etc/server.yml`:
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
2. Start the container bound to localhost:
   ```bash
   mkdir -p ~/orca-ntfy/{etc,cache,lib}
   docker run -d --name orca-ntfy --restart unless-stopped \
     -p 127.0.0.1:2586:80 \
     -v ~/orca-ntfy/etc:/etc/ntfy \
     -v ~/orca-ntfy/cache:/var/cache/ntfy \
     -v ~/orca-ntfy/lib:/var/lib/ntfy \
     binwiederhier/ntfy serve
   ```
3. Create least-privilege users & tokens — **read-only** for the watch, **write-only** for your bridges:
   ```bash
   TOPIC="orca-wear-$(openssl rand -hex 12)"
   docker exec -e NTFY_PASSWORD="$(openssl rand -hex 24)" orca-ntfy ntfy user add --role=user orca-watch
   docker exec -e NTFY_PASSWORD="$(openssl rand -hex 24)" orca-ntfy ntfy user add --role=user orca-bridge
   docker exec orca-ntfy ntfy access orca-watch "$TOPIC" ro
   docker exec orca-ntfy ntfy access orca-bridge "$TOPIC" wo
   docker exec orca-ntfy ntfy token add --label="watch-ro" orca-watch
   docker exec orca-ntfy ntfy token add --label="bridge-wo" orca-bridge
   ```
4. Expose over public HTTPS (no Tailscale VPN needed on the watch):
   - **Tailscale Funnel** (automatic HTTPS TLS):
     ```bash
     sudo tailscale funnel --bg --https=443 http://127.0.0.1:2586
     ```
   - Or point Caddy / Nginx at `127.0.0.1:2586` on a domain you own (root path `/`).
5. Verify before switching clients:
   - Unauthenticated `GET`/`POST` to `https://<your-vps-hostname>/$TOPIC` returns **`403`**.
   - `orca-watch` token can `GET` (`200`) and gets `403` on `POST`.
   - `orca-bridge` token can `POST` (`200`) and gets `403` on `GET`.

## Pushing Webhook Config & Custom Avatars

1. Copy the example config (`bots.local.json` is gitignored so tokens/URLs stay local):
   ```bash
   cp bots.example.json bots.local.json
   chmod 600 bots.local.json
   ```
2. Edit `bots.local.json` with your `ntfyBaseUrl`, `ntfyTopic`, read-only `ntfyToken`, and each bot's `webhookUrl` + `webhookToken`:
   ```json
   {
     "ntfyBaseUrl": "https://<your-vps-hostname>",
     "ntfyTopic": "orca-wear-your-private-topic",
     "ntfyToken": "tk_your_watch_readonly_token",
     "bots": [
       { "id": "cola", "name": "Cola", "host": "Local PC", "accentHex": "#38BDF8", "webhookUrl": "https://<pc-host>:10000/webhook", "webhookToken": "your-cola-token" },
       { "id": "betmen", "name": "Betmen", "host": "VPS Dev", "accentHex": "#FBBF24", "webhookUrl": "https://<vps1-host>:10000/webhook", "webhookToken": "your-betmen-token" },
       { "id": "cimol", "name": "Cimol", "host": "VPS Tencent", "accentHex": "#34D399", "webhookUrl": "https://<vps2-host>:10000/webhook", "webhookToken": "your-cimol-token" }
     ]
   }
   ```
3. *(Optional)* Place custom `128x128` PNG avatars in `./avatars/<botId>.png` (e.g., `avatars/betmen.png`, `avatars/cimol.png`).
4. Push them to the watch (validates `bots.local.json` JSON syntax before pushing):
   ```bash
   ./scripts/push-config.sh
   ```
   *(If multiple ADB devices are connected, pass `ADB_SERIAL=<watch-ip:port> ./scripts/push-config.sh`.)*

Config load priority:
1. `/sdcard/Android/data/dev.kueno.orcawear/files/bots.local.json` (runtime override pushed via ADB)
2. Bundled asset `app/src/main/assets/bots.local.json` (optional local build-time override, gitignored)
3. Bundled asset `app/src/main/assets/bots.example.json` (demo mode)

## Bridge Server (`bridge/`)

Optional zero-dependency Python 3 server that receives the watch's webhooks, runs your bots, and publishes replies to ntfy:

```bash
cd bridge
cp bridge.config.example.json bridge.config.json   # set tokens, ntfy_base_url, ntfy_topic, ntfy_token, bots
chmod 600 bridge.config.json
python3 orca_wear_bridge.py                        # http://127.0.0.1:8788
python3 -m unittest discover -s bridge -v          # run its test suite
```

Supports two runner modes per bot: `orca_agent` (drives `orca agent send/wait/read`) and `command` (any argv/shell command, text on stdin, reply on stdout). Includes systemd unit examples plus Tailscale Funnel, Caddy & Cloudflare Tunnel reverse-proxy guides — see [`bridge/README.md`](bridge/README.md).

> **Note:** The bridge loads `bridge.config.json` once at startup. Always restart the bridge service on every host after updating code or rotating any webhook/ntfy token.

For agent-oriented operational instructions and repo invariants, see [`AGENTS.md`](AGENTS.md).
