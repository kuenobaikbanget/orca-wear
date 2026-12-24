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
- **Zero-Dependency Python Bridge (`bridge/`)**: optional stdlib-only server that receives the watch webhooks, runs your bots (Orca agent session or any command), formats replies for the watch, and publishes them to ntfy. See [`bridge/README.md`](bridge/README.md).
- **Real Bot Avatars + Runtime Overrides**: bundled 128×128 `avatar_cola.png`, crisp initial badges for `betmen` (`#FBBF24`) & `cimol` (`#34D399`), plus runtime PNG overrides loaded from `<externalFilesDir>/avatars/<botId>.png`.
- **Wear OS Tile (`OrcaWearTileService`)**: quick-launch AMOLED pills for your bots that open directly into that bot's thread and immediately start voice input.

## Building

> Note: Ensure `local.properties` points to your Android SDK (`sdk.dir=/path/to/Android/Sdk`) and use JDK 17–25 (e.g. Android Studio's JBR at `/opt/android-studio/jbr`).

```bash
# Run unit tests + build debug APK
./gradlew testDebugUnitTest assembleDebug
```

If your system default Java is newer than Gradle supports, point `JAVA_HOME` to Android Studio's bundled JBR:

```bash
JAVA_HOME=/opt/android-studio/jbr ./gradlew testDebugUnitTest assembleDebug
```

Debug APK output:
```text
app/build/outputs/apk/debug/app-debug.apk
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
6. Install the APK:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

## Pushing Webhook Config & Custom Avatars

1. Copy the example config (note: `bots.local.json` is gitignored so tokens/URLs stay local):
   ```bash
   cp bots.example.json bots.local.json
   ```
2. Edit `bots.local.json` with your `ntfyTopic`, optional `ntfyToken`, and each bot's `webhookUrl` (+ optional `webhookToken` for Bearer auth):
   ```json
   {
     "ntfyBaseUrl": "https://ntfy.sh",
     "ntfyTopic": "your-private-orca-topic",
     "ntfyToken": "tk_optional_token",
     "bots": [
       { "id": "cola", "name": "Cola", "host": "Local PC", "accentHex": "#38BDF8", "webhookUrl": "https://...", "webhookToken": "optional-bearer-token" },
       { "id": "betmen", "name": "Betmen", "host": "VPS Dev", "accentHex": "#FBBF24", "webhookUrl": "https://...", "webhookToken": "" },
       { "id": "cimol", "name": "Cimol", "host": "VPS Tencent", "accentHex": "#34D399", "webhookUrl": "https://...", "webhookToken": "" }
     ]
   }
   ```
3. *(Optional)* Place custom `128x128` PNG avatars in `./avatars/<botId>.png` (e.g., `avatars/betmen.png`, `avatars/cimol.png`).
4. Push them to the watch (the script validates `bots.local.json` JSON syntax before pushing):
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
cp bridge.config.example.json bridge.config.json   # set tokens, ntfy topic, bots
python3 orca_wear_bridge.py                        # http://127.0.0.1:8788
python3 -m unittest discover -s bridge -v          # run its test suite
```

Supports two runner modes per bot: `orca_agent` (drives `orca agent send/wait/read`) and `command` (any argv/shell command, text on stdin, reply on stdout). Includes a systemd unit example plus Caddy & Cloudflare Tunnel reverse-proxy guides — see [`bridge/README.md`](bridge/README.md).
