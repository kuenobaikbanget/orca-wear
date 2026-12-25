# AGENTS.md — Orca Wear (`orca-wear`)

Guide for coding agents and maintainers working in this repository.

## Architecture Overview

```text
Wear OS Watch (app/)
  ├── Outbound: POST <webhookUrl>  (Authorization: Bearer <webhookToken>)
  │     └──▶ Bridge (bridge/orca_wear_bridge.py) on PC / VPS
  │            └── runs bot (orca_agent or command)
  │            └── POST <ntfy_base_url>/<ntfy_topic> (Authorization: Bearer <bridge-wo-token>)
  └── Inbound:  GET  <ntfyBaseUrl>/<ntfyTopic>/json (Authorization: Bearer <watch-ro-token>)
                ▲
                └── Self-hosted ntfy (recommended) or hosted ntfy.sh
```

- **Wear OS App (`app/`)**: Kotlin + Jetpack Compose for Wear OS (minSdk 30, targetSdk 35, target device Xiaomi Watch 2 Pro 466×466 AMOLED).
  - `MainActivity.kt`, `ChatRepository.kt`, `NtfyListenerService.kt`, `NotificationReplyReceiver.kt`: app shell, single shared ntfy stream coordinator, background foreground service, direct-reply broadcast receiver (`goAsync()`).
  - `data/ConfigLoader.kt`, `data/ChatStore.kt`: external config loading (`<externalFilesDir>/bots.local.json` with asset fallback) and single-file atomic JSON persistence (`filesDir/orca_wear_store.json`).
  - `network/WebhookClient.kt`, `network/NtfyStreamClient.kt`: webhook POST and NDJSON streaming client with cursor resume + backoff.
  - `ui/RichMarkdown.kt`: zero-dependency markdown renderer (inline nesting capped at `MAX_INLINE_DEPTH = 8`).
  - `ui/AttachmentImage.kt`: memory-safe ntfy image attachment loader (attaches Bearer token only when host matches `ntfyBaseUrl`).
  - `tile/OrcaWearTileService.kt`: Wear OS Tile with pre-rendered circular avatars.
  - `res/xml/data_extraction_rules.xml`, `res/xml/backup_rules.xml`: excludes `external/bots.local.json` and `file/.` from Android cloud backup & D2D transfer.
- **Bridge (`bridge/`)**: zero-dependency Python 3 stdlib HTTP server (`orca_wear_bridge.py`).
  - Constant-time Bearer auth (`hmac.compare_digest`, fail-closed).
  - Bounded pre-auth read timeout (`BridgeHandler.timeout = 30`s) and bounded worker concurrency (`max_concurrent_workers`, default `4`, returns `429` when full).
  - Markdown cleanup, pipe-table-to-bullet conversion, and ordered chunk splitting (`split_for_watch`).
- **Push Helper (`scripts/push-config.sh`)**: validates `bots.local.json` JSON syntax and pushes config + `avatars/*.png` to the watch over ADB.

---

## Build, Test & Verification Commands

Always run tests after modifying code:

```bash
# 1. Bridge unit tests (Python 3 stdlib only)
python3 -m unittest discover -s bridge -v

# 2. Android unit tests + Debug APK
JAVA_HOME=/opt/android-studio/jbr ./gradlew testDebugUnitTest assembleDebug

# 3. Android Release APK (R8 shrinking + resource shrinking + lintVital)
JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleRelease

# 4. Shell script syntax check
bash -n scripts/push-config.sh
```

> Adjust `JAVA_HOME` if your JDK 17–25 installation is elsewhere. Ensure `local.properties` sets `sdk.dir=/path/to/Android/Sdk` (gitignored).

---

## Deploying to the Watch (ADB over Wi-Fi)

1. Connect to the watch (Wireless debugging enabled in Developer options):
   ```bash
   ADB=~/Android/Sdk/platform-tools/adb
   "$ADB" pair <WATCH_IP>:<PAIRING_PORT>          # first time only
   "$ADB" connect <WATCH_IP>:<DEBUG_PORT>
   ```
2. Check whether the currently installed package is debug or release before installing (`DEBUGGABLE` flag in `dumpsys`):
   ```bash
   "$ADB" -s <WATCH_IP>:<DEBUG_PORT> shell dumpsys package dev.kueno.orcawear | grep -E 'versionCode|flags=\['
   ```
3. Push local watch config & optional avatars:
   ```bash
   ADB="$ADB" ADB_SERIAL=<WATCH_IP>:<DEBUG_PORT> ./scripts/push-config.sh
   ```
4. Install APK in-place (`-r` preserves chat history & permissions):
   - **Release build (recommended for daily use, ~2.6 MB)**:
     ```bash
     JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleRelease
     APKSIGNER=$(find ~/Android/Sdk/build-tools -name apksigner | sort -V | tail -n 1)
     "$APKSIGNER" sign \
       --ks ~/.android/debug.keystore \
       --ks-key-alias androiddebugkey \
       --ks-pass pass:android \
       --key-pass pass:android \
       --out /tmp/orca-wear-release-signed.apk \
       app/build/outputs/apk/release/app-release-unsigned.apk
     "$ADB" -s <WATCH_IP>:<DEBUG_PORT> install -r /tmp/orca-wear-release-signed.apk
     rm -f /tmp/orca-wear-release-signed.apk
     ```
     *(Use your own release keystore if you previously signed the watch install with one.)*
   - **Debug build**:
     ```bash
     "$ADB" -s <WATCH_IP>:<DEBUG_PORT> install -r app/build/outputs/apk/debug/app-debug.apk
     ```
5. Restart the app so config/stream changes take effect immediately:
   ```bash
   "$ADB" -s <WATCH_IP>:<DEBUG_PORT> shell am force-stop dev.kueno.orcawear
   "$ADB" -s <WATCH_IP>:<DEBUG_PORT> shell am start -n dev.kueno.orcawear/.MainActivity
   ```

---

## Setting Up Self-Hosted `ntfy` (Recommended)

Self-hosting `ntfy` on an always-on Linux VPS avoids public `ntfy.sh` unauthenticated topic exposure and enables strict `deny-all` ACLs + least-privilege tokens for free.

### 1. Run `ntfy` with Docker on the VPS

Create persistent directories and `/home/<user>/orca-ntfy/etc/server.yml`:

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

Start the container bound to localhost only:

```bash
docker run -d --name orca-ntfy --restart unless-stopped \
  -p 127.0.0.1:2586:80 \
  -v /home/<user>/orca-ntfy/etc:/etc/ntfy \
  -v /home/<user>/orca-ntfy/cache:/var/cache/ntfy \
  -v /home/<user>/orca-ntfy/lib:/var/lib/ntfy \
  binwiederhier/ntfy serve
```

### 2. Create Least-Privilege Users & Tokens

Use **separate tokens** for the watch (read-only) and bridges (write-only):

```bash
TOPIC="orca-wear-$(openssl rand -hex 12)"
docker exec -e NTFY_PASSWORD="$(openssl rand -hex 24)" orca-ntfy ntfy user add --role=user orca-watch
docker exec -e NTFY_PASSWORD="$(openssl rand -hex 24)" orca-ntfy ntfy user add --role=user orca-bridge
docker exec orca-ntfy ntfy access orca-watch "$TOPIC" ro
docker exec orca-ntfy ntfy access orca-bridge "$TOPIC" wo
docker exec orca-ntfy ntfy token add --label="watch-ro" orca-watch
docker exec orca-ntfy ntfy token add --label="bridge-wo" orca-bridge
```

### 3. Expose Over Public HTTPS (Tailscale Funnel or Reverse Proxy)

With **Tailscale Funnel** (public HTTPS with automatic TLS — the watch does **not** need Tailscale VPN):

```bash
sudo tailscale funnel --bg --https=443 http://127.0.0.1:2586
tailscale serve status
```

*(Alternatively, reverse-proxy `127.0.0.1:2586` via Caddy/Nginx on a custom domain at root path `/`.)*

### 4. Verify Auth Matrix Before Switching Bridges

```bash
BASE="https://<your-vps-hostname>"
# Must return 403:
curl -s -o /dev/null -w '%{http_code}\n' "$BASE/$TOPIC/json?poll=1"
curl -s -o /dev/null -w '%{http_code}\n' -d 'test' "$BASE/$TOPIC"
curl -s -o /dev/null -w '%{http_code}\n' -H "Authorization: Bearer <WATCH_RO_TOKEN>" -d 'test' "$BASE/$TOPIC"
curl -s -o /dev/null -w '%{http_code}\n' -H "Authorization: Bearer <BRIDGE_WO_TOKEN>" "$BASE/$TOPIC/json?poll=1"
# Must return 200:
curl -s -o /dev/null -w '%{http_code}\n' -H "Authorization: Bearer <WATCH_RO_TOKEN>" "$BASE/$TOPIC/json?poll=1"
curl -s -o /dev/null -w '%{http_code}\n' -H "Authorization: Bearer <BRIDGE_WO_TOKEN>" -H "Cache: no" -d 'smoke' "$BASE/$TOPIC"
curl -fsS "$BASE/v1/health"
```

---

## Deploying & Operating Bridges (`bridge/`)

1. Copy `bridge/bridge.config.example.json` → `bridge/bridge.config.json` (`chmod 600`), set:
   - `webhook_token` and per-bot `token` (strong random secrets)
   - `ntfy_base_url` = `https://<your-vps-hostname>`
   - `ntfy_topic` = `<TOPIC>`
   - `ntfy_token` = `<BRIDGE_WO_TOKEN>`
2. Expose locally bound `127.0.0.1:8788` over HTTPS, e.g. with Tailscale Funnel on `:10000` (if `:443` is used by `ntfy`):
   ```bash
   sudo tailscale funnel --bg --https=10000 http://127.0.0.1:8788
   ```
3. Run under systemd (user unit `~/.config/systemd/user/orca-wear-bridge.service` or system unit `bridge/orca-wear-bridge.service`).
4. **Operational rules**:
   - `orca_wear_bridge.py` loads `bridge.config.json` **once at startup** — it does **not** hot-reload code or config. Always restart the service after any code update or token rotation (`systemctl --user restart orca-wear-bridge.service` or `sudo systemctl restart orca-wear-bridge`).
   - If you run multiple bridges across PC + VPS hosts, keep **all** of them synced on the same `orca_wear_bridge.py` version and the same `ntfy_base_url` / `ntfy_topic` / `ntfy_token`.
   - Verify `GET http://127.0.0.1:8788/health` (and the public Funnel `/health` URL) returns `{"ok": true}` after every restart.

---

## Security & Repository Invariants

- **Never commit secrets or machine-specific endpoints**:
  - Keep `bots.local.json`, `app/src/main/assets/bots.local.json`, `bridge/bridge.config.json`, `avatars/`, and `local.properties` untracked (already in `.gitignore`).
  - Keep local secret files `chmod 600`.
  - Never hardcode real Tailscale hostnames (`*.ts.net`), VPS IPs, `ntfy` topics, or Bearer tokens in docs, code, or tests.
- **Preserve hardening invariants**:
  - `bridge/orca_wear_bridge.py`: keep `BridgeHandler.timeout` (bounded pre-auth reads), `max_concurrent_workers` (`BoundedSemaphore` with leak-free release), `MAX_BODY_BYTES`, and fail-closed `hmac.compare_digest` auth.
  - `app/src/main/java/dev/kueno/orcawear/ui/RichMarkdown.kt`: keep `MAX_INLINE_DEPTH` recursion cap.
  - `app/src/main/res/xml/data_extraction_rules.xml` & `backup_rules.xml`: keep `external/bots.local.json` and `file/.` excluded from backups.
  - `app/src/main/java/dev/kueno/orcawear/ui/AttachmentImage.kt`: keep same-host check before attaching the ntfy Bearer token.
