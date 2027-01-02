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

- `GET /health` → `200 {"ok": true}` (no auth)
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

Host-level endpoints:

- `POST /notify` → proactive push hook (see below)
- `GET /status` → live Orca agents / automations / pending gates (see below)
- `POST /automations/run` → 1-tap Orca automation trigger (see below)
- `GET /client-config` → safe OTA watch config sync (see below)
- `PUT /client-config` → authenticated OTA config push + sidecar persistence
- `POST /pair/create` → create a one-time watch pairing code (global admin token only)
- `POST /pair/claim` → public, single-use code exchange for the watch config

For `/notify`, `/status`, `/automations/run`, and `GET /client-config`, auth accepts
the global `webhook_token` or any configured bot token. When a matching `bot` field or
`?bot=` is supplied, only that bot's token or the global token is accepted; sibling
bot tokens are rejected. **`PUT /client-config` and `POST /pair/create` are stricter: they accept
ONLY the global `webhook_token`; per-bot tokens are rejected.** Auth is fail-closed
and uses `hmac.compare_digest`. `/pair/claim` is public because the one-time code is
the credential. Protected endpoints return
`401 {"ok": false, "error": "unauthorized"}` on missing/wrong tokens.

## Host endpoints

### `POST /notify` — proactive push

Lets Orca lifecycle hooks, CI scripts or external automations push a message (and
optionally watch action buttons) to ntfy through the bridge:

```bash
curl -X POST http://127.0.0.1:8788/notify \
  -H "Authorization: Bearer $WEBHOOK_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"text": "Backup selesai ✅", "title": "CI", "tags": ["backup"],
       "priority": 3,
       "actions": [{"id": "logs", "label": "Lihat log", "payload": "show logs", "style": "primary"}]}'
```

Body fields (JSON object, bounded by `MAX_BODY_BYTES`):

| Field | Required | Meaning |
|---|---|---|
| `text` | yes | message body; `400` when missing/blank. Inline `[action:...]` / ` ```orca-actions ` markers also work |
| `bot` | no | bot id — defaults `title` to its `display_name` and applies its `max_reply_chars` / `max_reply_chunks` / `preserve_inline_markdown` / `chunk_delay_sec`; auth then uses that bot's token rule |
| `title` | no | ntfy `Title` override; falls back to the bot display name or `"Orca"` |
| `actions` | no | list of `{id, label, payload, style}` action dicts, merged with extracted markers, capped at 3 |
| `tags` | no | list of ntfy tags; `needs-attention` is added automatically when actions are present; `sender:<Name>` is added automatically when `sender` is supplied |
| `sender` / `sender_name` / `senderName` | no | optional speaker attribution (especially for group chats): resolves member `id` → display `name` when targeting a group bot, attaches `Tags: sender:<Name>` to every chunk, and prefixes `**<Name>:** ` if not already prefixed |
| `priority` | no | ntfy priority 1..5 (out-of-range values are ignored) |

Responses: `200 {"ok": true, "chunks": <n>}` on success, `400` for a missing/blank
`text`, `401` unauthorized, `502 {"ok": false, "error": ...}` when the ntfy publish
fails. The text is chunked with `split_for_watch()`; `actions`/`tags`/`priority` are
attached to the **last** chunk only.

### `GET /status` — live Orca snapshot

Runs read-only Orca CLI snapshots (10s timeout each, graceful degradation to empty
lists when `orca` is missing or fails) and returns:

```json
{
  "ok": true,
  "host": "Local PC",
  "updatedAtMs": 1735689600000,
  "agents": [{"id": "…", "name": "…", "repo": "…", "workspace": "…", "state": "working", "summary": "…"}],
  "automations": [{"id": "…", "name": "…", "schedule": "0 9 * * *", "enabled": true, "lastStatus": "ok"}],
  "pendingGates": [{"id": "…", "title": "…", "runId": "…"}]
}
```

- `orca agent list --json` → up to 12 agents, sorted working/waiting/blocked/error first,
  then newest `updatedAt`; `summary` trimmed to 80 chars
- `orca automations list --json` → up to 12 automations (`result.automations` or `result.items`)
- `orca orchestration gate-list --json` → up to 10 **pending** gates (resolved ones filtered out)

`host` comes from `host_label` (then `host`, then `"Orca Host"`). `orca_bin` and
`environment` (top-level config) control the CLI invocation.

### `POST /automations/run` — 1-tap automation trigger

```bash
curl -X POST http://127.0.0.1:8788/automations/run \
  -H "Authorization: Bearer $WEBHOOK_TOKEN" -H "Content-Type: application/json" \
  -d '{"id": "nightly-backup", "bot": "ops"}'
```

- `id` is strictly validated: non-empty, ≤128 chars, `^[A-Za-z0-9._:@/-]+$` and
  never starting with `-` (no flag injection) → `400` otherwise
- `bot` optional; resolves `orca_bin`/`environment` from the bot, else top-level
- `202 {"ok": true, "queued": true, "id": "…"}` — a daemon worker runs
  `orca automations run <id> --json [--environment <env>]` (argv list, 120s timeout)
  and publishes a concise `Automation <id> selesai.` / `… gagal: …` notice to ntfy
- `429` when all `max_concurrent_workers` slots are busy (slot released leak-free)

### `GET /client-config` — OTA watch config sync

Returns `200 {"ok": true, "config": {...}}` with a watch-ready `AppConfig` payload:

```json
{
  "ntfyBaseUrl": "https://ntfy.sh",
  "ntfyTopic": "your-private-orca-topic",
  "ntfyToken": "",
  "bots": [{"id": "assistant", "name": "Assistant", "host": "Local PC",
            "accentHex": "#38BDF8", "webhookUrl": "https://…", "webhookToken": "…",
            "quickReplies": ["Status hari ini?"]}]
}
```

**Security invariant: the bridge's write-only `ntfy_token` is never exposed.**
`ntfyToken` is populated only from `client_config.ntfy_token` (when non-empty) or
top-level `client_ntfy_token`; otherwise it is `""` so the watch keeps its own
read-only subscribe token. When derived from `config.bots`, only `display_name`,
`host`, `accent_hex`, `public_webhook_url`, `quick_replies` → `quickReplies`, and
(for group bots) `isGroup: true`, `members` (`id`, `name`, optional `accentColor`),
and `defaultMember` are mapped — `webhookToken` is always `""` and server-only
fields like `session_id`/`argv`/`command`/`orca_bin` never leave the host. Explicit
`client_config.bots` entries may include `webhookToken` values; over HTTP, callers
authenticated only with a per-bot token never receive sibling bots' tokens (only
the global `webhook_token` receives the full list).
`ntfyBaseUrl`/`ntfyTopic` come from `client_config.*` first, then top-level.
Camel-case (`ntfyBaseUrl`, `ntfyToken`) and snake-case (`ntfy_base_url`,
`ntfy_token`) client override keys are both accepted.

### `PUT /client-config` — OTA push + hot reload

Requires **only** the global `webhook_token` (per-bot tokens get `401`). The bounded
JSON body can be an `AppConfig` directly or `{"config": AppConfig}`; camelCase and
snake_case fields are accepted. Bots are limited to 50, ids to
`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`, URLs to blank or valid HTTP(S), and quick replies
to six deduplicated entries of at most 32 characters. Group member ids and
`defaultMember` references are validated too; malformed payloads return `400`.

```bash
curl -X PUT http://127.0.0.1:8788/client-config \
  -H "Authorization: Bearer $WEBHOOK_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"config":{"ntfyBaseUrl":"https://ntfy.example.com",
       "ntfyTopic":"private-topic","ntfyToken":"watch-ro-token",
       "bots":[{"id":"assistant","name":"Assistant",
                "webhookUrl":"https://bridge.example.com/webhook",
                "webhookToken":"bot-token","quickReplies":["Status?"]}]}}'
```

Only `config["client_config"]` changes. Top-level runner config (`bots`, `command`,
`argv`, `session_id`, `orca_bin`), `webhook_token`, and the bridge's write-only
`ntfy_token` are never modified or copied into the watch payload. Blank incoming
`ntfyToken`/`webhookToken` values preserve the corresponding existing client secret
(bot matching is case-insensitive). Updates are lock-protected and immediately
visible to `GET /client-config`.

When `--config` is set, the normalized override is written atomically to
`<config_dir>/client_config.override.json` via a mode-`0600` `.tmp` file and
`os.replace`. Startup overlays this sidecar automatically; an unreadable sidecar
logs a warning without preventing startup. Keep this file private because it can
contain watch read tokens and bot webhook tokens. If persistence is unavailable,
the in-memory update still succeeds and the response contains `"persisted": false`
plus a `warning`.

Success response:

```json
{"ok":true,"botCount":1,"persisted":true,"config":{"ntfyBaseUrl":"...","bots":[]}}
```

### `POST /pair/create` + `POST /pair/claim` — zero-ADB watch pairing

`POST /pair/create` requires the same strict global admin token as OTA push. Its
optional body is `{"config": AppConfig, "ttlSeconds": 180}`; supplied config uses
the exact same validation and secret preservation as `PUT /client-config`. When
`config` is omitted, the current safe `build_client_config()` payload is used.

```bash
curl -X POST http://127.0.0.1:8788/pair/create \
  -H "Authorization: Bearer $WEBHOOK_TOKEN" \
  -H "Content-Type: application/json" -d '{}'
# {"ok":true,"code":"482917","expiresAtMs":1735689780000,"ttlSeconds":180}
```

On the watch, open **Hubungkan / Pair Jam → Tempel Link / Kode** and paste
`https://bridge.example.com#482917` using Wear OS RemoteInput (including **Ketik di
ponsel**). If the watch already has a valid bot webhook URL, the sheet also shows a
six-digit numpad; entering six digits submits automatically and needs no phone.

The watch calls the public claim endpoint (spaces and hyphens are ignored):

```bash
curl -X POST http://127.0.0.1:8788/pair/claim \
  -H "Content-Type: application/json" -d '{"code":"482-917"}'
# {"ok":true,"config":{...AppConfig...}}
```

Codes are six numeric digits generated with `secrets.randbelow`, default to 180s
(TTL clamped to 60..600s), and are strictly single-use. At most three sessions are
active (expired entries are evicted first, then the oldest). Comparisons cover all
active codes with `hmac.compare_digest`. Five failed claims wipe **all** sessions
and activate a 60-second lockout returning `429`; a successful claim consumes the
session and resets the failure counter. Invalid/expired codes return `404`, malformed
codes return `400`. Pairing sessions are memory-only and never written to disk; the
bridge's write-only `ntfy_token` and server runner fields are never returned.

### Optional built-in watcher + gate resolve

```json
"watcher": {"enabled": false, "interval_sec": 30, "title": "Orca", "allow_gate_resolve": false}
```

Disabled by default — existing deployments get zero background polling. When
enabled, a daemon thread polls `collect_orca_status()` every `interval_sec`:

- the **first** poll only seeds the baseline (no notifications — zero startup spam)
- agents transitioning `working` → `done` / `error` / `waiting` / `blocked` publish a concise
  alert (`tags: needs-attention` for waiting/blocked/error)
- newly appearing pending gates publish an alert with action buttons
  `Setuju` (`gate:<id>:approve`, primary) and `Tolak` (`gate:<id>:reject`, danger)
  plus `tags: needs-attention, approval`

With `allow_gate_resolve` (in `watcher` or top-level) enabled, a `/webhook` post with
`via: "action"` and `text` matching `^gate:([A-Za-z0-9._-]+):(approve|reject)$`
runs `orca orchestration gate-resolve --id <id> --resolution <approve|reject> --json`
(argv list only, no shell) and publishes a confirmation to ntfy.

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

### `group` (Orca bot group chats)

Configure a multi-member group chat by setting `"kind": "group"` (or
`"is_group": true`) with a `members` list:

```json
"assembit": {
  "display_name": "Assembit",
  "kind": "group",
  "token": "change-me-group-token",
  "accent_hex": "#A78BFA",
  "public_webhook_url": "https://bridge.example.com/webhook",
  "default_member": "tiko",
  "poll_interval_seconds": 15,
  "preserve_inline_markdown": true,
  "members": [
    {
      "id": "tiko",
      "name": "Tiko",
      "session_id": "bot-group-member-...",
      "accent_color": "#38BDF8"
    },
    {
      "id": "pixa",
      "name": "Pixa",
      "session_id": "bot-group-member-...",
      "accent_color": "#F472B6"
    }
  ]
}
```

- **Outgoing routing (`@mention` + `@all` + default member):**
  - `@<member_id>` or `@<member_name>` (leading or inline, case-insensitive) dispatches
    to the mentioned member(s); email addresses like `user@pixa.com` are ignored.
  - `@all` dispatches to all members in parallel.
  - Messages without a matching mention route to `default_member` (or the first member).
- **ntfy wire format:** replies publish with `Title: <display_name>`,
  `Tags: sender:<MemberName>`, and body prefixed with `**<MemberName>:** <text>`
  so both the Wear OS app (speaker labels) and plain ntfy clients render cleanly.
- **Bot-group CLI fallback (`agent_unavailable`) & optional `send_session_id`:**
  - Orca CLI refuses `orca agent send` directly on `bot-group-member-*` sessions
    (`agent_unavailable`: belongs to a bot group), while `orca agent read` still
    works for polling. When `orca agent send` hits that refusal, the bridge
    automatically resolves the member's open Home Chat (`orca bot chats --bot <bot_name>`),
    dispatches with `[Grup <display_name> via Orca Wear]` context, and leaves the
    `GroupMemberPoller` baseline for `bot-group-member-*` untouched.
  - You may also set `"send_session_id": "home"` (or an explicit session id) on
    a member to route outbound sends directly while continuing to poll `session_id`.
- **Optional group member poller (`poll_interval_seconds > 0`):** runs in a
  background daemon thread, periodically polling `orca agent read` on member
  sessions to catch autonomous group replies initiated outside the watch. Seeds
  last-seen message fingerprints on startup (zero history spam), ignores Orca's
  `NO_REPLY` silence sentinel, and deduplicates against direct watch-triggered
  turns so replies never double-post.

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
`actionId` → `ORCA_ACTION_ID` forwarding, the Phase 2 host endpoints (`/notify`,
`/status`, `/automations/run`, `/client-config` — fail-closed auth, chunking and
action merging, status normalization with graceful CLI degradation, automation id
validation and 429 slot bounding, client-config secret hygiene), OTA push validation,
blank-secret preservation, atomic sidecar reload/failure fallback, one-time pairing
(TTL, single use, normalization, cap, lockout and write-token hygiene), the `OrcaWatcher`
baseline seeding and agent/gate alerts, and opt-in `gate:<id>:approve|reject`
resolution.
