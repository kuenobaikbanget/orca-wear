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
  `{"bot": "<id>", "source": "orca-wear", "via": "voice|keyboard", "text": "...", "actionId": "..."}`
  (`actionId`/`action_id` optional — set when the watch user taps an action button,
  forwarded to `command` bots as `ORCA_ACTION_ID`):
  - `401` — missing/wrong token (checked with `hmac.compare_digest`; per-bot `token`
    wins over the global `webhook_token`; fails closed when no token is configured)
  - `400` — malformed JSON or missing `bot`/`text`
  - `404` — unknown bot id
  - `429` — too many concurrent workers (see `max_concurrent_workers` below)
  - `202 {"ok": true, "queued": true}` — accepted; the bot runs asynchronously on a
    worker thread and the reply is published to ntfy with `Title: <display_name>`
- Runner errors are published back to ntfy as a concise `Error: ...` notice so the
  watch user sees that something failed.
- Replies are cleaned for the watch and published with `split_for_watch()`: short
  replies go out as a single bubble, longer ones are split into ordered
  `[1/N]`..`[N/N]` chunks along natural boundaries instead of being hard
  truncated. Every chunk stays within `max_reply_chars` characters and 3600 UTF-8
  bytes (ntfy's inline message limit is 4096 bytes), and at most
  `max_reply_chunks` bubbles are sent — when content is left over, the last chunk
  ends with `… (lanjutan di Orca)`.

## Reply formatting & chunking

`format_for_watch()` / `split_for_watch()` clean every reply before publishing:

- fenced code blocks: fence markers dropped, inner content kept
- **markdown pipe tables** (`| A | B |` + `|---|---|` + data rows) are converted to
  watch-friendly bullet lines, one per data row, using the header names:
  `• A: val1 | B: val2`. Empty cells are skipped; optional outer pipes, padded
  cells, alignment colons (`:---:`) and escaped `\|` pipes are handled.
- images `![alt](url)` → `alt`, links `[label](url)` → `label`
- headings `#` and blockquote `>` markers stripped
- duplicate blank lines collapsed
- inline markers (`**bold**`, `__bold__`, `*italic*`, `_italic_`, `` `code` ``,
  `~~strike~~`) stripped by default

With `"preserve_inline_markdown": true`, `**bold**`, `*italic*` and `` `code` ``
are kept intact (tables are still converted, headings/images/links still cleaned)
so the watch's rich markdown renderer can display them; the other markers
(`__`, `_`, `~~`) are still stripped.

Long replies are split along natural boundaries in priority order: paragraph
(`\n\n`) → line (`\n`) → sentence (`. `/`! `/`? `) → word (space) → hard character
split only when a single token exceeds the limit. Multi-chunk replies are
prefixed `[1/N]`..`[N/N]`; a single-chunk reply carries no prefix. Chunks are
published sequentially with a small `chunk_delay_sec` pause between them so ntfy
delivers them in exact order.

All of these keys can be set globally or per bot (per-bot wins):

| Key | Default | Meaning |
|---|---|---|
| `max_reply_chars` | `1200` | max characters per bubble (prefix included) |
| `max_reply_chunks` | `6` | max bubbles per reply; overflow ends with `… (lanjutan di Orca)` |
| `preserve_inline_markdown` | `false` | keep `**bold**` / `*italic*` / `` `code` `` for the watch renderer |
| `chunk_delay_sec` | `0.35` | pause between chunk publishes; `0` disables it |

Two more global-only keys (not per-bot):

| Key | Default | Meaning |
|---|---|---|
| `max_concurrent_workers` | `4` | max bot workers running at once; extra authenticated webhooks get `429` until a slot frees up (values `< 1` clamp to `1`) |
| handler read timeout | `30s` | fixed in code (`BridgeHandler.timeout`); a client that stalls mid-body is disconnected instead of holding a thread forever |

## Watch action cards (Allow/Deny buttons)

A bot reply can end with tappable action buttons. The bridge strips the markers
**before** chunking (raw JSON/marker lines never reach the watch screen) and
publishes them as an ntfy `Actions` header using ntfy's pure-ASCII JSON array
format (`json.dumps(..., ensure_ascii=True)`) of `broadcast` actions — plus
`Tags: needs-attention` — on the **last** chunk only, so the buttons always land
at the end of a multi-bubble reply. ntfy allows at most 3 actions per message, so
extras are capped at 3. Encoding as ASCII JSON keeps the HTTP header `latin-1`
safe, prevents CR/LF header injection, and preserves quotes, `,;=`, and
Unicode/emoji labels and payloads losslessly.

Two equivalent marker formats a bot can emit in its reply:

````markdown
```orca-actions
[{"id": "allow", "label": "Setuju", "payload": "allow", "style": "primary"},
 {"id": "deny", "label": "Tolak", "payload": "deny", "style": "danger"}]
```
````

or compact bracket lines on their own line (payload defaults to the label,
style to `default`, id is auto-derived from the slugified payload/label):

```text
[action:Setuju|allow|primary]
[action:Tolak|deny|danger]
```

- `style` must be `default`, `primary` or `danger`; anything else falls back to `default`.
- Malformed JSON inside an `orca-actions` block fails safe: the block is dropped
  and no actions are published.
- Each action is serialized inside the `Actions` JSON array as
  `{"action": "broadcast", "label": "<label>", "extras": {"action_id": "<id>", "payload": "<payload>", "style": "<style>"}, "clear": true}`
  with `ensure_ascii=True` so quotes, punctuation, and emoji round-trip cleanly.

When the watch user taps a button, the app posts back to `/webhook` with
`"actionId": "<id>"` (or `"action_id"`); the bridge forwards it to `command` bots
as the `ORCA_ACTION_ID` environment variable (empty string when absent).

## Bot runner modes

### `orca_agent`

Drives an Orca agent session:

```text
orca agent send <sessionId> <text> --json [--environment <env>]
orca agent wait <requestId> --timeout <sec> --json
orca agent read <sessionId> --json     # latest assistant message = reply
```

```json
"assistant": {
  "display_name": "Assistant",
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
`ORCA_SOURCE`, `ORCA_ACTION_ID` (from a watch action tap, empty when absent).

```json
"ops": {
  "display_name": "Ops Bot",
  "mode": "command",
  "argv": ["/opt/orca-bots/ops.sh"],
  "timeout_sec": 120
}
```

or a shell string:

```json
"dev": {
  "display_name": "Dev Bot",
  "mode": "command",
  "command": "/opt/orca-bots/dev.sh --fast",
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
  -d '{"bot":"ops","source":"orca-wear","via":"keyboard","text":"Status?"}'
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

### 3. Reverse proxy — Tailscale Funnel (no custom domain required)

Expose the localhost bridge over public HTTPS with automatic `*.ts.net` TLS
(the watch does **not** need Tailscale VPN):

```bash
sudo tailscale funnel --bg --https=10000 http://127.0.0.1:8788
tailscale serve status
```

Point the watch `webhookUrl` at `https://<your-host>.<tailnet>.ts.net:10000/webhook`.
*(Using `:10000` leaves `:443` free if you also self-host `ntfy` on the same VPS.)*

### 4. Reverse proxy — Caddy

Expose the bridge over HTTPS with a domain you control:

```caddyfile
bridge.example.com {
    reverse_proxy 127.0.0.1:8788
}
```

Point the watch `webhookUrl` at `https://bridge.example.com/webhook`.

### 5. Reverse proxy — Cloudflare Tunnel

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
      "id": "assistant",
      "name": "Assistant",
      "webhookUrl": "https://bridge.example.com/webhook",
      "webhookToken": "change-me-bot-token"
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

Covers auth (401/202), malformed payloads (400), `format_for_watch` (including
markdown table conversion and `preserve_inline_markdown`), `split_for_watch`
(boundary priorities, `[1/N]` prefixes, UTF-8 byte limits, the `max_chunks` cap
with the continuation notice), the `command` runner end-to-end against a mock
ntfy server (including multi-chunk ordered publishing and `chunk_delay_sec`),
`orca_agent` JSON reply extraction (plus a full run against a fake `orca`
binary), watch action card extraction (`extract_watch_actions`), ntfy
`Actions`/`Tags`/`Priority` headers (ASCII JSON array format, quotes/punctuation,
Unicode/emoji preservation, duplicate ID deduplication, 3-action cap, backward
compatibility), last-chunk-only action attachment in `process_webhook`, and
`actionId` → `ORCA_ACTION_ID` forwarding.
