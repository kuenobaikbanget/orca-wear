# Orca Wear Bridge

Zero-dependency Python 3 bridge that sits between the Orca Wear watch app and your
bots. The watch posts a webhook; the bridge runs the bot (an Orca agent session or
any command), cleans the reply for a 466×466 watch screen, and publishes it to your
ntfy topic — which the watch is already listening to.

```text
Watch (orca-wear) ──POST /webhook──▶ bridge ──run bot──▶ reply
                                           │
                                           └──POST <ntfyBaseUrl>/<ntfyTopic>──▶ watch (ntfy stream)
```

Python 3.8+ standard library only — no pip installs, no virtualenv required.

## How it works

- `GET /health` → `200 {"ok": true}`
- `POST /webhook` with header `Authorization: Bearer <token>` and JSON body
  `{"bot": "<id>", "source": "orca-wear", "via": "voice|keyboard", "text": "..."}`:
  - `401` — missing/wrong token (checked with `hmac.compare_digest`; per-bot `token`
    wins over the global `webhook_token`; fails closed when no token is configured)
  - `400` — malformed JSON or missing `bot`/`text`
  - `404` — unknown bot id
  - `202 {"ok": true, "queued": true}` — accepted; the bot runs asynchronously on a
    worker thread and the reply is published to ntfy with `Title: <display_name>`
- Runner errors are published back to ntfy as a concise `Error: ...` notice so the
  watch user sees that something failed.
- Replies are cleaned by `format_for_watch()` (code fences, headers, links, bold /
  italic markers and duplicate blank lines removed) and truncated to 1200 chars so
  they stay readable on the watch and within ntfy inline message limits.

## Bot runner modes

### `orca_agent`

Drives an [Orca](https://github.com/kuenobaikbanget) agent session:

```text
orca agent send <sessionId> <text> --json [--environment <env>]
orca agent wait <requestId> --timeout <sec> --json
orca agent read <sessionId> --json     # latest assistant message = reply
```

```json
"cola": {
  "display_name": "Cola",
  "token": "per-bot-token",
  "mode": "orca_agent",
  "session_id": "YOUR_ORCA_SESSION_ID",
  "environment": "production",
  "wait_timeout_sec": 120,
  "orca_bin": "orca"
}
```

### `command`

Runs any command. The text arrives on **stdin** and the reply is read from
**stdout**. These env vars are set: `ORCA_BOT_ID`, `ORCA_TEXT`, `ORCA_VIA`,
`ORCA_SOURCE`.

```json
"betmen": {
  "display_name": "Betmen",
  "mode": "command",
  "argv": ["/opt/orca-bots/betmen.sh"],
  "timeout_sec": 120
}
```

or a shell string:

```json
"cimol": {
  "display_name": "Cimol",
  "mode": "command",
  "command": "/opt/orca-bots/cimol.sh --fast",
  "timeout_sec": 60
}
```

## Setup

### 1. Local PC (quick test)

```bash
cd bridge
cp bridge.config.example.json bridge.config.json
$EDITOR bridge.config.json        # set tokens, ntfy topic, bots
python3 orca_wear_bridge.py --config bridge.config.json
curl http://127.0.0.1:8788/health
curl -X POST http://127.0.0.1:8788/webhook \
  -H "Authorization: Bearer change-me-global-token" \
  -H "Content-Type: application/json" \
  -d '{"bot":"betmen","source":"orca-wear","via":"keyboard","text":"Status?"}'
```

Then point the watch app's `webhookUrl` for that bot at
`http://<PC-LAN-IP>:8788/webhook` (the app allows cleartext traffic), set the
bot's `webhookToken` to the same token, and push with `./scripts/push-config.sh`.

### 2. Linux VPS with systemd

```bash
sudo useradd --system --home /opt/orca-wear-bridge orca
sudo mkdir -p /opt/orca-wear-bridge
sudo cp orca_wear_bridge.py bridge.config.example.json /opt/orca-wear-bridge/
sudo cp bridge.config.example.json /opt/orca-wear-bridge/bridge.config.json
sudo $EDITOR /opt/orca-wear-bridge/bridge.config.json
sudo cp orca-wear-bridge.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now orca-wear-bridge
systemctl status orca-wear-bridge
```

### 3. Reverse proxy — Caddy

Expose the bridge over HTTPS with a domain you control:

```caddyfile
bridge.example.com {
    reverse_proxy 127.0.0.1:8788
}
```

Point the watch `webhookUrl` at `https://bridge.example.com/webhook`.

### 4. Reverse proxy — Cloudflare Tunnel

```bash
cloudflared tunnel login
cloudflared tunnel create orca-wear-bridge
cloudflared tunnel route dns orca-wear-bridge bridge.example.com
```

`~/.cloudflared/config.yml`:

```yaml
tunnel: orca-wear-bridge
credentials-file: /home/you/.cloudflared/<tunnel-id>.json
ingress:
  - hostname: bridge.example.com
    service: http://127.0.0.1:8788
  - service: http_status:404
```

```bash
cloudflared tunnel run orca-wear-bridge
```

## Watch app configuration

In `bots.local.json` (pushed with `./scripts/push-config.sh`):

```json
{
  "ntfyBaseUrl": "https://ntfy.sh",
  "ntfyTopic": "your-private-orca-topic",
  "bots": [
    {
      "id": "cola",
      "name": "Cola",
      "webhookUrl": "https://bridge.example.com/webhook",
      "webhookToken": "change-me-cola-token"
    }
  ]
}
```

The bridge publishes replies to `<ntfyBaseUrl>/<ntfyTopic>` with
`Title: <display_name>`; the watch routes them to the matching bot by title.
If your ntfy topic is protected, set `ntfy_token` in the bridge config (publish)
and `ntfyToken` on the watch (subscribe).

## Tests

```bash
python3 -m unittest discover -s bridge -v
```

Covers auth (401/202), malformed payloads (400), `format_for_watch`, the
`command` runner end-to-end against a mock ntfy server, and `orca_agent` JSON
reply extraction (plus a full run against a fake `orca` binary).
