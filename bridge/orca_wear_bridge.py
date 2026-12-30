#!/usr/bin/env python3
"""Orca Wear bridge — zero-dependency webhook -> bot runner -> ntfy relay.

Receives webhook posts from the Orca Wear watch app, runs the configured bot
(Orca agent session or arbitrary command), formats the reply for a small watch
screen and publishes it to an ntfy topic so the watch receives it as a reply.

Python 3 standard library only.
"""

import argparse
import hmac
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_MAX_CHARS = 1200
DEFAULT_MAX_CHUNKS = 6
DEFAULT_MAX_BYTES = 3600  # stay well under ntfy's 4096-byte inline message limit
DEFAULT_CHUNK_DELAY_SEC = 0.35
CONTINUATION_NOTICE = "… (lanjutan di Orca)"
MAX_BODY_BYTES = 1_000_000
DEFAULT_MAX_CONCURRENT_WORKERS = 4


# ---------------------------------------------------------------------------
# Config helpers
# ---------------------------------------------------------------------------

def load_config(path):
    with open(path, "r", encoding="utf-8") as handle:
        config = json.load(handle)
    if not isinstance(config, dict):
        raise ValueError("bridge config root must be a JSON object")
    return config


def get_bot_config(config, bot_id):
    bots = config.get("bots") or {}
    if not isinstance(bots, dict):
        return None
    bot_cfg = bots.get(bot_id)
    return bot_cfg if isinstance(bot_cfg, dict) else None


def get_setting(config, bot_cfg, key, default):
    """Resolve a config value: per-bot wins, then global, then default.

    Explicit falsy values (0, false) are honored so settings like
    `chunk_delay_sec: 0` and `preserve_inline_markdown: false` work.
    """
    for source in (bot_cfg, config):
        if not isinstance(source, dict):
            continue
        value = source.get(key)
        if value is not None and value != "":
            return value
    return default


def get_bool_setting(config, bot_cfg, key, default=False):
    """Boolean variant of get_setting; also accepts common string truthies."""
    value = get_setting(config, bot_cfg, key, default)
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return bool(value)


def expected_webhook_token(config, bot_cfg):
    """Per-bot token wins; otherwise fall back to the global default token."""
    if bot_cfg:
        token = bot_cfg.get("token") or bot_cfg.get("webhook_token")
        if token:
            return str(token)
    return str(config.get("webhook_token") or "")


def extract_bearer_token(auth_header):
    if not auth_header:
        return None
    parts = auth_header.split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return None
    token = parts[1].strip()
    return token or None


def token_matches(provided, expected):
    """Constant-time token check. Fails closed when either side is empty."""
    if not provided or not expected:
        return False
    return hmac.compare_digest(
        provided.encode("utf-8"), expected.encode("utf-8")
    )


# ---------------------------------------------------------------------------
# Watch formatting
# ---------------------------------------------------------------------------

_TABLE_SEPARATOR_CELL = re.compile(r":?-+:?")


def _split_table_row(line):
    """Split a markdown pipe-table row into trimmed cell values.

    Handles optional leading/trailing pipes and escaped ``\\|`` pipes.
    Returns None when the line is not a pipe row at all.
    """
    stripped = line.strip()
    if "|" not in stripped:
        return None
    protected = stripped.replace("\\|", "\x00")
    if protected.startswith("|"):
        protected = protected[1:]
    if protected.endswith("|"):
        protected = protected[:-1]
    return [cell.replace("\x00", "|").strip() for cell in protected.split("|")]


def _convert_tables(text):
    """Turn markdown pipe tables into watch-friendly bullet lines.

    A table is a header row, a separator row (``|---|---|`` with optional
    alignment colons) and one or more data rows. Each data row becomes
    ``• Header: value | Header: value``; empty cells are skipped.
    """
    lines = text.split("\n")
    out = []
    i = 0
    while i < len(lines):
        header = _split_table_row(lines[i])
        if header is not None and len(header) >= 2 and i + 1 < len(lines):
            separator = _split_table_row(lines[i + 1])
            if (
                separator is not None
                and len(separator) == len(header)
                and all(_TABLE_SEPARATOR_CELL.fullmatch(cell) for cell in separator)
            ):
                rows = []
                j = i + 2
                while j < len(lines):
                    cells = _split_table_row(lines[j])
                    if cells is None:
                        break
                    rows.append((cells + [""] * len(header))[: len(header)])
                    j += 1
                if rows:
                    for cells in rows:
                        parts = []
                        for name, value in zip(header, cells):
                            if not value:
                                continue
                            parts.append("%s: %s" % (name, value) if name else value)
                        if parts:
                            out.append("• " + " | ".join(parts))
                    i = j
                    continue
        out.append(lines[i])
        i += 1
    return "\n".join(out)


def _clean_for_watch(text, preserve_inline_markdown=False):
    """Full markdown cleanup for the watch, without any truncation."""
    if text is None:
        return ""
    cleaned = str(text).replace("\r\n", "\n").replace("\r", "\n")

    # Fenced code blocks: drop the fence markers, keep the inner content.
    cleaned = re.sub(r"```[a-zA-Z0-9_+-]*[ \t]*\n?", "", cleaned)
    # Pipe tables: convert to bullet lists before the inline cleanup.
    cleaned = _convert_tables(cleaned)
    # Images: ![alt](url) -> alt
    cleaned = re.sub(r"!\[([^\]]*)\]\([^)]*\)", r"\1", cleaned)
    # Links: [text](url) -> text
    cleaned = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", cleaned)
    # Headers: strip leading #'s
    cleaned = re.sub(r"(?m)^[ \t]{0,3}#{1,6}[ \t]*", "", cleaned)
    if preserve_inline_markdown:
        # Mask **bold**, *italic* and `code` so the cleanup below leaves them
        # intact for the watch's rich markdown renderer.
        cleaned = cleaned.replace("**", "\x01").replace("*", "\x02").replace("`", "\x03")
    # Bold / italic / strikethrough markers
    cleaned = re.sub(r"(\*\*|__)(.*?)\1", r"\2", cleaned)
    cleaned = re.sub(r"(\*|_)(.*?)\1", r"\2", cleaned)
    cleaned = re.sub(r"~~(.*?)~~", r"\1", cleaned)
    # Inline code backticks and blockquote markers
    cleaned = cleaned.replace("`", "")
    cleaned = re.sub(r"(?m)^[ \t]*>[ \t]?", "", cleaned)
    if preserve_inline_markdown:
        cleaned = cleaned.replace("\x01", "**").replace("\x02", "*").replace("\x03", "`")
    # Collapse duplicate blank lines
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned)
    return cleaned.strip()


def format_for_watch(text, max_chars=DEFAULT_MAX_CHARS, preserve_inline_markdown=False):
    """Clean heavy markdown and truncate so replies stay readable on a watch."""
    cleaned = _clean_for_watch(text, preserve_inline_markdown=preserve_inline_markdown)
    if len(cleaned) <= max_chars:
        return cleaned
    truncated = cleaned[: max_chars - 1]
    cut = truncated.rfind(" ")
    if cut > max_chars // 2:
        truncated = truncated[:cut]
    return truncated.rstrip() + "…"


def _fit_prefix(text, max_chars, max_bytes):
    """Longest prefix of text within both the char and UTF-8 byte budgets."""
    if len(text) <= max_chars and len(text.encode("utf-8")) <= max_bytes:
        return text
    end = 0
    used = 0
    limit = min(max_chars, len(text))
    while end < limit:
        size = len(text[end].encode("utf-8"))
        if used + size > max_bytes:
            break
        used += size
        end += 1
    return text[:end]


def _find_boundary(piece):
    """Best split point inside piece, as (cut, separator_length).

    Priority: paragraph break, line break, sentence end, word boundary.
    Returns (None, 0) when no natural boundary exists (hard split needed).
    The emitted chunk keeps piece[:cut]; the separator itself is dropped.
    """
    pos = piece.rfind("\n\n")
    if pos > 0:
        return pos, 2
    pos = piece.rfind("\n")
    if pos > 0:
        return pos, 1
    best = -1
    for separator in (". ", "! ", "? "):
        pos = piece.rfind(separator)
        if pos > best:
            best = pos
    if best > 0:
        return best + 1, 1  # keep the punctuation, drop the space
    pos = piece.rfind(" ")
    if pos > 0:
        return pos, 1
    return None, 0


def _split_cleaned(text, char_budget, byte_budget):
    """Split cleaned text into pieces that each fit both budgets."""
    pieces = []
    rest = text
    while rest:
        piece = _fit_prefix(rest, char_budget, byte_budget)
        if not piece:
            piece = rest[:1]  # defensive: always make progress
        if len(piece) == len(rest):
            if rest.strip():
                pieces.append(rest.strip())
            break
        cut, skip = _find_boundary(piece)
        if cut is None:
            cut, skip = len(piece), 0  # hard split: single token too long
        chunk = piece[:cut]
        rest = rest[cut + skip:]
        if chunk.strip():
            pieces.append(chunk.strip())
    return pieces


def split_for_watch(text, max_chars=DEFAULT_MAX_CHARS, max_chunks=DEFAULT_MAX_CHUNKS,
                    max_bytes=DEFAULT_MAX_BYTES, preserve_inline_markdown=False):
    """Clean a reply and split it into watch-sized chunks (no hard truncation).

    Returns a list of message strings. A reply that fits returns a single
    chunk with no prefix; longer replies are split along natural boundaries
    (paragraph, line, sentence, word, then hard) and prefixed [1/N] .. [N/N].
    Every chunk fits within max_chars characters and max_bytes UTF-8 bytes
    including its prefix, so ntfy's 4096-byte inline limit is never hit.
    At most max_chunks chunks are returned; when content is left over the
    last chunk ends with the continuation notice.
    """
    cleaned = _clean_for_watch(text, preserve_inline_markdown=preserve_inline_markdown)
    if not cleaned:
        return [""]
    if len(cleaned) <= max_chars and len(cleaned.encode("utf-8")) <= max_bytes:
        return [cleaned]

    max_chunks = max(1, int(max_chunks))
    # Reserve room for the worst-case "[i/N]\n" prefix so every emitted
    # chunk stays within both limits once its prefix is added.
    prefix_worst = "[%d/%d]\n" % (max_chunks, max_chunks)
    char_budget = max(1, max_chars - len(prefix_worst))
    byte_budget = max(4, max_bytes - len(prefix_worst.encode("utf-8")))

    pieces = _split_cleaned(cleaned, char_budget, byte_budget)
    if len(pieces) > max_chunks:
        pieces = pieces[:max_chunks]
        # Make room for the continuation notice inside the last chunk.
        notice = CONTINUATION_NOTICE
        last = pieces[-1]
        limit_chars = max(1, char_budget - len(notice))
        limit_bytes = max(4, byte_budget - len(notice.encode("utf-8")))
        if len(last) > limit_chars or len(last.encode("utf-8")) > limit_bytes:
            fitted = _fit_prefix(last, limit_chars, limit_bytes)
            cut, _skip = _find_boundary(fitted)
            if cut:
                fitted = fitted[:cut]
            last = fitted
        pieces[-1] = last.rstrip() + notice

    if len(pieces) == 1:
        return [pieces[0]]
    total = len(pieces)
    return [
        "[%d/%d]\n%s" % (index + 1, total, piece)
        for index, piece in enumerate(pieces)
    ]


# ---------------------------------------------------------------------------
# Watch action cards
# ---------------------------------------------------------------------------

# ntfy hard limit: at most 3 actions per message.
MAX_WATCH_ACTIONS = 3
ALLOWED_ACTION_STYLES = ("default", "primary", "danger")
# One combined pattern so markers are consumed in document order: group 1 is a
# fenced ```orca-actions JSON block, group 2 a compact [action:...] line.
_ACTION_MARKER = re.compile(
    r"```[ \t]*orca-actions[ \t]*\r?\n(.*?)```"
    r"|^[ \t]*\[action:([^\]\r\n]*)\][ \t]*$",
    re.IGNORECASE | re.DOTALL | re.MULTILINE,
)


def _slugify(value):
    slug = re.sub(r"[^a-z0-9]+", "-", str(value).lower()).strip("-")
    return slug or "action"


def _normalize_action_style(style):
    value = str(style or "default").strip().lower()
    return value if value in ALLOWED_ACTION_STYLES else "default"


def _normalize_watch_action(item, seen_ids):
    """Normalize one action dict; returns None when unusable (no label)."""
    if not isinstance(item, dict):
        return None
    label = str(item.get("label") or "").strip()
    if not label:
        return None
    payload = str(item.get("payload") or "").strip()
    action_id = str(item.get("id") or "").strip()
    if not payload:
        payload = action_id or label
    if not action_id:
        action_id = _slugify(payload)
        if action_id in seen_ids:
            action_id = "%s-%d" % (_slugify(payload), len(seen_ids))
    seen_ids.add(action_id)
    return {
        "id": action_id,
        "label": label,
        "payload": payload,
        "style": _normalize_action_style(item.get("style")),
    }


def extract_watch_actions(text):
    """Split watch action cards out of a bot reply.

    Returns (cleaned_text, actions). Two deterministic marker formats:
      - a fenced ```orca-actions block holding a JSON list of
        {"id", "label", "payload", "style"} dicts
      - compact `[action:Label|payload|style]` lines (payload defaults to the
        label, style to "default")
    Markers are removed from the returned text so raw JSON/lines never reach
    the watch screen; at most MAX_WATCH_ACTIONS actions are kept. Malformed
    JSON inside an orca-actions block fails safe: the block is dropped and
    yields no actions.
    """
    if text is None:
        return "", []
    cleaned = str(text)
    actions = []
    seen_ids = set()

    def collect(items):
        for item in items:
            if len(actions) >= MAX_WATCH_ACTIONS:
                return
            normalized = _normalize_watch_action(item, seen_ids)
            if normalized is not None:
                actions.append(normalized)

    def marker_sub(match):
        if match.group(1) is not None:  # fenced orca-actions block
            try:
                data = json.loads(match.group(1))
            except ValueError:
                return ""
            if isinstance(data, dict):
                data = [data]
            if isinstance(data, list):
                collect(data)
            return ""
        parts = [part.strip() for part in match.group(2).split("|")]
        item = {"label": parts[0] if parts else ""}
        if len(parts) > 1 and parts[1]:
            item["payload"] = parts[1]
        if len(parts) > 2 and parts[2]:
            item["style"] = parts[2]
        collect([item])
        return ""

    cleaned = _ACTION_MARKER.sub(marker_sub, cleaned)
    return cleaned, actions


# ---------------------------------------------------------------------------
# Bot runners
# ---------------------------------------------------------------------------

def run_command_bot(bot_cfg, payload):
    """Run a configured command; text arrives on stdin, reply is stdout."""
    env = os.environ.copy()
    env["ORCA_BOT_ID"] = str(payload.get("bot") or "")
    env["ORCA_TEXT"] = str(payload.get("text") or "")
    env["ORCA_VIA"] = str(payload.get("via") or "")
    env["ORCA_SOURCE"] = str(payload.get("source") or "")
    env["ORCA_ACTION_ID"] = str(payload.get("action_id") or "")

    timeout = int(bot_cfg.get("timeout_sec") or 120)
    argv = bot_cfg.get("argv")
    command = bot_cfg.get("command")
    stdin_text = str(payload.get("text") or "")

    if argv:
        if not isinstance(argv, list):
            raise RuntimeError("argv must be a list of arguments")
        proc = subprocess.run(
            [str(a) for a in argv],
            input=stdin_text,
            capture_output=True,
            text=True,
            env=env,
            timeout=timeout,
        )
    elif command:
        proc = subprocess.run(
            str(command),
            shell=True,
            input=stdin_text,
            capture_output=True,
            text=True,
            env=env,
            timeout=timeout,
            executable=bot_cfg.get("shell") or None,
        )
    else:
        raise RuntimeError("bot has no argv or command configured")

    if proc.returncode != 0:
        detail = (proc.stderr or "").strip()[:200]
        raise RuntimeError("command exited %d: %s" % (proc.returncode, detail))
    reply = (proc.stdout or "").strip()
    if not reply:
        raise RuntimeError("command produced no output")
    return reply


def _run_orca(argv, timeout):
    proc = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()[:200]
        raise RuntimeError("orca exited %d: %s" % (proc.returncode, detail))
    return proc.stdout


def extract_request_id(send_output):
    """Pull the request id out of `orca agent send ... --json` output."""
    data = json.loads(send_output)
    candidates = []
    if isinstance(data, dict):
        # Prefer nested payload objects over the top-level JSON-RPC envelope
        # (whose `id` field is the RPC call id, not the agent send requestId).
        for key in ("result", "request", "data"):
            nested = data.get(key)
            if isinstance(nested, dict):
                candidates.append(nested)
                for subkey in ("request", "receipt", "data"):
                    sub = nested.get(subkey)
                    if isinstance(sub, dict):
                        candidates.append(sub)
        candidates.append(data)
    for key in ("requestId", "request_id"):
        for candidate in candidates:
            value = candidate.get(key)
            if value:
                return str(value)
    for candidate in candidates:
        value = candidate.get("id")
        if value:
            return str(value)
    raise RuntimeError("could not find requestId in orca agent send output")


def extract_latest_assistant_reply(read_output):
    """Pull the newest assistant message out of `orca agent read ... --json`."""
    data = json.loads(read_output)
    # Unwrap the standard Orca CLI envelope: {"ok": true, "result": {...}}
    if isinstance(data, dict) and isinstance(data.get("result"), dict):
        data = data["result"]

    messages = None
    if isinstance(data, list):
        messages = data
    elif isinstance(data, dict):
        for key in ("entries", "messages", "history", "thread", "turns"):
            if isinstance(data.get(key), list):
                messages = data[key]
                break
        if messages is None and isinstance(data.get("message"), dict):
            messages = [data["message"]]
    if not messages:
        raise RuntimeError("no messages found in orca agent read output")

    for message in reversed(messages):
        if not isinstance(message, dict):
            continue
        kind = message.get("kind")
        if kind is not None and str(kind).lower() != "message":
            continue
        role = str(message.get("role") or "").lower()
        if role != "assistant":
            continue
        content = message.get("content")
        if content is None:
            content = message.get("text") or message.get("message")
        if isinstance(content, list):
            parts = []
            for part in content:
                if isinstance(part, dict):
                    parts.append(str(part.get("text") or ""))
                else:
                    parts.append(str(part))
            content = "".join(parts)
        if content and str(content).strip():
            return str(content).strip()
    raise RuntimeError("no assistant reply found in orca agent read output")


def extract_home_chat_id(chats_output):
    """Find the active Home Chat id from `orca bot chats --bot <name> --json`."""
    data = json.loads(chats_output)
    if isinstance(data, dict) and isinstance(data.get("result"), dict):
        data = data["result"]
    chats = data.get("chats") if isinstance(data, dict) else None
    if not isinstance(chats, list):
        raise RuntimeError("no chats list in orca bot chats output")

    open_homes = [
        c for c in chats
        if isinstance(c, dict) and c.get("home") is True and not c.get("closed")
    ]
    if not open_homes:
        raise RuntimeError("no open Home chat found for bot")

    for chat in open_homes:
        if str(chat.get("homeOf") or "").lower() == "owner" and chat.get("id"):
            return str(chat["id"])
    chat_id = open_homes[0].get("id")
    if not chat_id:
        raise RuntimeError("Home chat entry missing id")
    return str(chat_id)


def run_orca_agent_bot(bot_cfg, payload):
    """Drive an Orca agent session: (optional home lookup) -> send -> wait -> read."""
    orca_bin = str(bot_cfg.get("orca_bin") or "orca")
    session_id = str(bot_cfg.get("session_id") or payload.get("bot") or "").strip()
    if not session_id:
        raise RuntimeError("orca_agent mode requires session_id")
    environment = bot_cfg.get("environment")
    wait_timeout = int(bot_cfg.get("wait_timeout_sec") or 120)
    text = str(payload.get("text") or "")

    # The Orca CLI expects --environment on bot chats, send, wait and read alike.
    env_args = ["--environment", str(environment)] if environment else []

    if session_id.lower() == "home":
        bot_name = str(
            bot_cfg.get("bot_name")
            or bot_cfg.get("display_name")
            or payload.get("bot")
            or ""
        ).strip()
        if not bot_name:
            raise RuntimeError("session_id='home' requires bot_name or display_name")
        chats_argv = [orca_bin, "bot", "chats", "--bot", bot_name, "--json"] + env_args
        chats_output = _run_orca(chats_argv, timeout=30)
        session_id = extract_home_chat_id(chats_output)

    send_argv = [orca_bin, "agent", "send", session_id, text, "--json"] + env_args
    send_output = _run_orca(send_argv, timeout=30)
    request_id = extract_request_id(send_output)

    wait_argv = [
        orca_bin, "agent", "wait", request_id,
        "--timeout", str(wait_timeout), "--json",
    ] + env_args
    _run_orca(wait_argv, timeout=wait_timeout + 30)

    read_argv = [orca_bin, "agent", "read", session_id, "--json"] + env_args
    read_output = _run_orca(read_argv, timeout=30)
    return extract_latest_assistant_reply(read_output)


def run_bot(config, bot_id, bot_cfg, payload):
    mode = str(bot_cfg.get("mode") or "command").strip()
    if mode == "orca_agent":
        return run_orca_agent_bot(bot_cfg, payload)
    if mode == "command":
        return run_command_bot(bot_cfg, payload)
    raise RuntimeError("unknown bot mode: %s" % mode)


# ---------------------------------------------------------------------------
# ntfy publishing
# ---------------------------------------------------------------------------

def _header_safe(value):
    try:
        value.encode("latin-1")
        return value
    except UnicodeEncodeError:
        return value.encode("latin-1", "replace").decode("latin-1")


def _action_value_safe(value):
    """Make a value safe inside an ntfy header value.

    Strips CR/LF (header injection) and neutralizes the list separators
    (`,`, `;`) and the extras separator (`=`) so action formatting can never
    break the header or smuggle in extra fields.
    """
    text = str(value if value is not None else "")
    text = re.sub(r"[\r\n]+", " ", text)
    text = re.sub(r"[,;=]", "-", text)
    return text.strip()


def format_actions_header(actions):
    """Build the ntfy `Actions` header value of broadcast actions.

    Each action becomes
    `broadcast, <label>, extras.action_id=<id>, extras.payload=<payload>,
    extras.style=<style>, clear=true`; distinct actions are joined with "; "
    in one header — commas separate parameters within a single action, so a
    comma join would make ntfy reject multi-action headers. Capped at
    MAX_WATCH_ACTIONS (ntfy's hard limit of 3). Returns "" when there is
    nothing to send.
    """
    if not isinstance(actions, (list, tuple)):
        return ""
    parts = []
    seen_ids = set()
    for index, item in enumerate(actions):
        if len(parts) >= MAX_WATCH_ACTIONS:
            break
        if not isinstance(item, dict):
            continue
        label = str(item.get("label") or "").strip()
        if not label:
            continue
        payload = str(item.get("payload") or "").strip()
        action_id = str(item.get("id") or "").strip()
        if not payload:
            payload = action_id or label
        if not action_id:
            action_id = _slugify(payload)
            if action_id in seen_ids:
                action_id = "%s-%d" % (_slugify(payload), index)
        seen_ids.add(action_id)
        parts.append(
            "broadcast, %s, extras.action_id=%s, extras.payload=%s, "
            "extras.style=%s, clear=true"
            % (
                _action_value_safe(label),
                _action_value_safe(action_id),
                _action_value_safe(payload),
                _action_value_safe(_normalize_action_style(item.get("style"))),
            )
        )
    return "; ".join(parts)


def _tag_safe(tag):
    return re.sub(r"[\r\n,]+", " ", str(tag)).strip()


def _normalize_priority(priority):
    try:
        value = int(str(priority).strip())
    except (TypeError, ValueError):
        return None
    return value if 1 <= value <= 5 else None


def publish_to_ntfy(config, title, message, actions=None, tags=None, priority=None):
    base = str(config.get("ntfy_base_url") or "https://ntfy.sh").rstrip("/")
    topic = str(config.get("ntfy_topic") or "").strip().strip("/")
    if not topic:
        raise RuntimeError("ntfy_topic is not configured")
    url = "%s/%s" % (base, topic)
    headers = {
        "Title": _header_safe(str(title)),
        "Content-Type": "text/plain; charset=utf-8",
        "User-Agent": "orca-wear-bridge/1.1",
    }
    actions_header = format_actions_header(actions)
    if actions_header:
        headers["Actions"] = _header_safe(actions_header)
    clean_tags = [tag for tag in (_tag_safe(t) for t in (tags or [])) if tag]
    if clean_tags:
        headers["Tags"] = _header_safe(", ".join(clean_tags))
    if priority is not None:
        value = _normalize_priority(priority)
        if value is not None:
            headers["Priority"] = str(value)
    ntfy_token = str(config.get("ntfy_token") or "").strip()
    if ntfy_token:
        headers["Authorization"] = "Bearer " + ntfy_token
    request = urllib.request.Request(
        url, data=message.encode("utf-8"), headers=headers, method="POST"
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        return response.status


def process_webhook(config, payload):
    """Worker-thread entry point: run the bot and publish the reply to ntfy."""
    bot_id = str(payload.get("bot") or "").strip()
    bot_cfg = get_bot_config(config, bot_id) or {}
    title = str(bot_cfg.get("display_name") or bot_id)
    max_chars = int(get_setting(config, bot_cfg, "max_reply_chars", DEFAULT_MAX_CHARS))
    max_chunks = int(get_setting(config, bot_cfg, "max_reply_chunks", DEFAULT_MAX_CHUNKS))
    preserve = get_bool_setting(config, bot_cfg, "preserve_inline_markdown", False)
    chunk_delay = float(
        get_setting(config, bot_cfg, "chunk_delay_sec", DEFAULT_CHUNK_DELAY_SEC)
    )
    try:
        raw_reply = run_bot(config, bot_id, bot_cfg, payload)
        cleaned_reply, actions = extract_watch_actions(raw_reply)
        chunks = split_for_watch(
            cleaned_reply,
            max_chars=max_chars,
            max_chunks=max_chunks,
            preserve_inline_markdown=preserve,
        )
        if not any(chunk.strip() for chunk in chunks):
            chunks = ["(balasan kosong)"]
        last_index = len(chunks) - 1
        for index, chunk in enumerate(chunks):
            if index and chunk_delay > 0:
                # small pause so ntfy delivers the chunks in exact order
                time.sleep(chunk_delay)
            if actions and index == last_index:
                # action buttons belong at the very end of the reply
                publish_to_ntfy(
                    config, title, chunk, actions=actions, tags=["needs-attention"]
                )
            else:
                publish_to_ntfy(config, title, chunk)
    except Exception as exc:  # tell the watch user something failed
        try:
            notice = format_for_watch("Error: %s" % exc, max_chars=300)
            publish_to_ntfy(config, title, notice)
        except Exception:
            sys.stderr.write("bridge: failed to publish error notice: %r\n" % exc)


# ---------------------------------------------------------------------------
# HTTP server
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# Worker concurrency bound
# ---------------------------------------------------------------------------

_slots_init_lock = threading.Lock()


def max_concurrent_workers(config):
    """Global cap on simultaneously running bot workers (config-overridable)."""
    try:
        value = int(config.get("max_concurrent_workers", DEFAULT_MAX_CONCURRENT_WORKERS))
    except (TypeError, ValueError):
        value = DEFAULT_MAX_CONCURRENT_WORKERS
    return max(1, value)


def get_worker_slots(server):
    """Worker semaphore for this server, created lazily for legacy callers."""
    slots = getattr(server, "worker_slots", None)
    if slots is None:
        with _slots_init_lock:
            slots = getattr(server, "worker_slots", None)
            if slots is None:
                slots = threading.BoundedSemaphore(max_concurrent_workers(server.bridge_config))
                server.worker_slots = slots
    return slots


def run_worker(config, payload, slots):
    """Worker-thread wrapper: always release the concurrency slot when done."""
    try:
        process_webhook(config, payload)
    finally:
        slots.release()


class BridgeHandler(BaseHTTPRequestHandler):
    server_version = "OrcaWearBridge/1.1"
    protocol_version = "HTTP/1.1"
    # Bound every read on the connection (request line, headers, body): socketserver
    # applies this via connection.settimeout() in setup(), so a peer that stalls
    # holds its handler thread for at most this many seconds before the base
    # handler logs the timeout and closes the connection.
    timeout = 30

    def _send_json(self, status, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/health":
            self._send_json(200, {"ok": True})
        else:
            self._send_json(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        if path != "/webhook":
            self._send_json(404, {"ok": False, "error": "not found"})
            return

        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > MAX_BODY_BYTES:
            self._send_json(400, {"ok": False, "error": "invalid content length"})
            return

        raw = self.rfile.read(length)
        try:
            payload = json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            self._send_json(400, {"ok": False, "error": "malformed JSON payload"})
            return
        if not isinstance(payload, dict):
            self._send_json(400, {"ok": False, "error": "payload must be a JSON object"})
            return

        bot_id = str(payload.get("bot") or "").strip()
        text = str(payload.get("text") or "").strip()
        if not bot_id or not text:
            self._send_json(
                400, {"ok": False, "error": "missing required fields: bot, text"}
            )
            return

        config = self.server.bridge_config
        bot_cfg = get_bot_config(config, bot_id)
        if bot_cfg is None:
            self._send_json(404, {"ok": False, "error": "unknown bot: %s" % bot_id})
            return

        expected = expected_webhook_token(config, bot_cfg)
        provided = extract_bearer_token(self.headers.get("Authorization"))
        if not token_matches(provided, expected):
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return

        slots = get_worker_slots(self.server)
        if not slots.acquire(blocking=False):
            self._send_json(429, {"ok": False, "error": "too many concurrent workers"})
            return

        try:
            action_id = str(
                payload.get("actionId") or payload.get("action_id") or ""
            ).strip()
            normalized = {
                "bot": bot_id,
                "source": str(payload.get("source") or "orca-wear"),
                "via": str(payload.get("via") or ""),
                "text": text,
            }
            if action_id:
                normalized["action_id"] = action_id
            self._send_json(202, {"ok": True, "queued": True})

            worker = threading.Thread(
                target=run_worker,
                args=(config, normalized, slots),
                daemon=True,
            )
            worker.start()
        except Exception as exc:
            # We still own the slot here: the worker never started (or start()
            # failed), so release it ourselves. Once the worker is running,
            # run_worker's finally-block owns the release.
            slots.release()
            sys.stderr.write("bridge: failed to queue worker: %r\n" % exc)

    def log_message(self, format, *args):
        sys.stderr.write(
            "%s - %s\n" % (self.address_string(), format % args)
        )


def main(argv=None):
    default_config = os.path.join(
        os.path.dirname(os.path.abspath(__file__)), "bridge.config.json"
    )
    parser = argparse.ArgumentParser(description="Orca Wear bridge server")
    parser.add_argument("--config", default=default_config,
                        help="path to bridge.config.json")
    parser.add_argument("--host", default=None, help="override listen host")
    parser.add_argument("--port", type=int, default=None, help="override listen port")
    args = parser.parse_args(argv)

    config = load_config(args.config)
    host = args.host or str(config.get("listen_host") or "127.0.0.1")
    port = args.port or int(config.get("listen_port") or 8788)

    server = ThreadingHTTPServer((host, port), BridgeHandler)
    server.bridge_config = config
    server.worker_slots = threading.BoundedSemaphore(max_concurrent_workers(config))
    sys.stderr.write("Orca Wear bridge listening on http://%s:%d\n" % (host, port))
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
