#!/usr/bin/env python3
"""Orca Wear bridge — zero-dependency webhook -> bot runner -> ntfy relay.

Receives webhook posts from the Orca Wear watch app, runs the configured bot
(Orca agent session or arbitrary command), formats the reply for a small watch
screen and publishes it to an ntfy topic so the watch receives it as a reply.

Python 3 standard library only.
"""

import argparse
from collections import deque
import hashlib
import hmac
import json
import os
import re
import secrets
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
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

def client_config_sidecar_path(config_path):
    return os.path.join(
        os.path.dirname(os.path.abspath(config_path)),
        "client_config.override.json",
    )


def load_config(path):
    with open(path, "r", encoding="utf-8") as handle:
        config = json.load(handle)
    if not isinstance(config, dict):
        raise ValueError("bridge config root must be a JSON object")
    sidecar_path = client_config_sidecar_path(path)
    try:
        with open(sidecar_path, "r", encoding="utf-8") as handle:
            override = json.load(handle)
        if not isinstance(override, dict):
            raise ValueError("client config override root must be a JSON object")
        config["client_config"] = override
    except FileNotFoundError:
        pass
    except (OSError, ValueError, UnicodeDecodeError) as exc:
        sys.stderr.write(
            "bridge: warning: could not load %s: %s\n" % (sidecar_path, exc)
        )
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


def authorize_global_endpoint(config, auth_header):
    """Strict host-admin auth: only the global webhook token is accepted."""
    provided = extract_bearer_token(auth_header)
    expected = str(config.get("webhook_token") or "")
    return token_matches(provided, expected)


def _as_bool(value, default=False):
    """Lenient boolean coercion for config flags (accepts 1/true/yes/on strings)."""
    if value is None:
        return default
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return bool(value)


def is_authorized_any_token(config, auth_header):
    """Fail-closed Bearer check against the global token OR any bot token.

    Every candidate is compared with constant-time token_matches() and the
    loop never early-exits, so the result does not reveal which token
    matched. Fails closed when no token is configured at all.
    """
    provided = extract_bearer_token(auth_header)
    if not provided:
        return False
    candidates = []
    global_token = str(config.get("webhook_token") or "")
    if global_token:
        candidates.append(global_token)
    bots = config.get("bots")
    if isinstance(bots, dict):
        for bot_cfg in bots.values():
            if not isinstance(bot_cfg, dict):
                continue
            token = bot_cfg.get("token") or bot_cfg.get("webhook_token")
            if token:
                candidates.append(str(token))
    if not candidates:
        return False
    matched = False
    for expected in candidates:
        if token_matches(provided, expected):
            matched = True
    return matched


def authorize_host_endpoint(config, auth_header, bot_id=None):
    """Auth for host-level endpoints (/status, /client-config, /notify, /automations/run).

    When a bot id is supplied and matches a configured bot, either that bot's
    configured token or the host-level global `webhook_token` is accepted
    (constant-time across all candidates without early exit; sibling bots'
    tokens are rejected). Otherwise any configured token (global or per-bot)
    is accepted via is_authorized_any_token. Fails closed when no token is set.
    """
    if bot_id:
        bot_cfg = get_bot_config(config, bot_id)
        if bot_cfg is not None:
            provided = extract_bearer_token(auth_header)
            if not provided:
                return False
            candidates = []
            bot_expected = expected_webhook_token(config, bot_cfg)
            if bot_expected:
                candidates.append(bot_expected)
            global_token = str(config.get("webhook_token") or "")
            if global_token:
                candidates.append(global_token)
            if not candidates:
                return False
            matched = False
            for expected in candidates:
                if token_matches(provided, expected):
                    matched = True
            return matched
    return is_authorized_any_token(config, auth_header)


# ---------------------------------------------------------------------------
# One-time watch pairing (memory only)
# ---------------------------------------------------------------------------

PAIRING_DEFAULT_TTL_SEC = 180
PAIRING_MIN_TTL_SEC = 60
PAIRING_MAX_TTL_SEC = 600
PAIRING_MAX_SESSIONS = 3
PAIRING_MAX_FAILED_ATTEMPTS = 5
PAIRING_LOCKOUT_SEC = 60
PAIRING_LOCKOUT_ERROR = "too many failed pairing attempts; generate a new code"


class PairingStore:
    """Thread-safe, single-use pairing sessions; never persisted to disk."""

    def __init__(self, clock=None):
        self._clock = clock or time.time
        self._lock = threading.Lock()
        self._sessions = {}
        self._failed_attempts = 0
        self._lockout_until = 0.0

    def _purge_expired_locked(self, now):
        expired = [
            code
            for code, session in self._sessions.items()
            if session["expires_at"] <= now
        ]
        for code in expired:
            del self._sessions[code]

    def create(self, config, ttl_seconds=PAIRING_DEFAULT_TTL_SEC):
        try:
            ttl = int(ttl_seconds)
        except (TypeError, ValueError, OverflowError):
            ttl = PAIRING_DEFAULT_TTL_SEC
        ttl = max(PAIRING_MIN_TTL_SEC, min(PAIRING_MAX_TTL_SEC, ttl))
        with self._lock:
            now = self._clock()
            self._purge_expired_locked(now)
            while len(self._sessions) >= PAIRING_MAX_SESSIONS:
                oldest = min(
                    self._sessions,
                    key=lambda code: self._sessions[code]["created_at"],
                )
                del self._sessions[oldest]
            while True:
                code = "%06d" % secrets.randbelow(1_000_000)
                if code not in self._sessions:
                    break
            expires_at = now + ttl
            self._sessions[code] = {
                "config": config,
                "created_at": now,
                "expires_at": expires_at,
            }
            return {
                "code": code,
                "expiresAtMs": int(expires_at * 1000),
                "ttlSeconds": ttl,
            }

    def claim(self, code):
        """Return (status, config), where status is ok, invalid, or lockout."""
        with self._lock:
            now = self._clock()
            if now < self._lockout_until:
                return "lockout", None
            if self._lockout_until:
                self._lockout_until = 0.0
                self._failed_attempts = 0
            self._purge_expired_locked(now)

            matched_code = None
            for candidate in self._sessions:
                if hmac.compare_digest(code, candidate):
                    matched_code = candidate
            if matched_code is not None:
                session = self._sessions.pop(matched_code)
                self._failed_attempts = 0
                return "ok", session["config"]

            self._failed_attempts += 1
            if self._failed_attempts >= PAIRING_MAX_FAILED_ATTEMPTS:
                self._sessions.clear()
                self._failed_attempts = 0
                self._lockout_until = now + PAIRING_LOCKOUT_SEC
                return "lockout", None
            return "invalid", None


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


def _unique_action_id(base_id, seen_ids):
    """Return a unique action id not yet in seen_ids, appending -2, -3, ... on collision."""
    candidate = base_id
    suffix = 2
    while candidate in seen_ids:
        candidate = "%s-%d" % (base_id, suffix)
        suffix += 1
    seen_ids.add(candidate)
    return candidate


def _normalize_watch_action(item, seen_ids):
    """Normalize one action dict; returns None when unusable (no label)."""
    if not isinstance(item, dict):
        return None
    label = str(item.get("label") or "").strip()
    if not label:
        return None
    payload = str(item.get("payload") or "").strip()
    raw_id = str(item.get("id") or "").strip()
    if not payload:
        payload = raw_id or label
    base_id = raw_id or _slugify(payload)
    action_id = _unique_action_id(base_id, seen_ids)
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
    if payload.get("group_member_id"):
        env["ORCA_GROUP_MEMBER_ID"] = str(payload["group_member_id"])
    if payload.get("group_member_name"):
        env["ORCA_GROUP_MEMBER_NAME"] = str(payload["group_member_name"])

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
        detail = (proc.stderr or proc.stdout or "").strip()[:500]
        raise RuntimeError("orca exited %d: %s" % (proc.returncode, detail))
    return proc.stdout


def _is_bot_group_send_error(error_text, session_id=""):
    """Return True when `orca agent send` refused because the session belongs
    to an Orca bot group (CLI `agent_unavailable` / bot-group policy)."""
    lowered = str(error_text or "").lower()
    if "belongs to a bot group" in lowered or "bot group conversation" in lowered:
        return True
    if "agent_unavailable" in lowered and (
        "bot-group-member-" in lowered
        or str(session_id or "").strip().lower().startswith("bot-group-member-")
    ):
        return True
    return False


def _resolve_home_chat_session_id(orca_bin, bot_name, env_args):
    """Look up a bot's open Home Chat session ID via `orca bot chats`."""
    chats_argv = [orca_bin, "bot", "chats", "--bot", bot_name, "--json"] + env_args
    chats_output = _run_orca(chats_argv, timeout=30)
    return extract_home_chat_id(chats_output)


def _format_group_fallback_prompt(text, group_name):
    """Prefix lightweight group context when routing a group turn to Home Chat."""
    clean_text = str(text or "").strip()
    clean_group = str(group_name or "").strip()
    if not clean_group:
        return clean_text
    prefix = "[Grup %s via Orca Wear]" % clean_group
    if clean_text.lower().startswith(prefix.lower()):
        return clean_text
    return "%s %s" % (prefix, clean_text)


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


def extract_latest_assistant_message(read_output):
    """Pull `(message_id, text)` for the newest assistant message from
    `orca agent read ... --json`, or `None` if no assistant message exists."""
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
        return None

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
            msg_id = None
            for id_key in (
                "id", "messageId", "message_id", "uuid",
                "entryId", "entry_id", "timestamp", "createdAt", "ts",
            ):
                val = message.get(id_key)
                if val is not None and str(val).strip():
                    msg_id = str(val).strip()
                    break
            return msg_id, str(content).strip()
    return None


def extract_latest_assistant_reply(read_output):
    """Pull the newest assistant message out of `orca agent read ... --json`."""
    latest = extract_latest_assistant_message(read_output)
    if latest is None:
        raise RuntimeError("no assistant reply found in orca agent read output")
    return latest[1]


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
    """Drive an Orca agent session: (optional home lookup) -> send -> wait -> read.

    Supports an optional `send_session_id` override (useful when a group member's
    `session_id` is a read-only `bot-group-member-*` session for polling) and
    automatically falls back to the bot's open Home Chat if Orca CLI refuses
    `agent send` with `agent_unavailable` ("belongs to a bot group").
    """
    orca_bin = str(bot_cfg.get("orca_bin") or "orca")
    explicit_send_sid = str(
        bot_cfg.get("send_session_id") or bot_cfg.get("sendSessionId") or ""
    ).strip()
    configured_sid = str(bot_cfg.get("session_id") or payload.get("bot") or "").strip()
    session_id = explicit_send_sid or configured_sid
    if not session_id:
        raise RuntimeError("orca_agent mode requires session_id")
    environment = bot_cfg.get("environment")
    wait_timeout = int(bot_cfg.get("wait_timeout_sec") or 120)
    text = str(payload.get("text") or "")
    group_name = str(payload.get("group_name") or "").strip()

    # The Orca CLI expects --environment on bot chats, send, wait and read alike.
    env_args = ["--environment", str(environment)] if environment else []

    resolved_via_home = False
    send_text = text
    if session_id.lower() == "home":
        bot_name = str(
            bot_cfg.get("bot_name")
            or bot_cfg.get("display_name")
            or payload.get("group_member_name")
            or payload.get("bot")
            or ""
        ).strip()
        if not bot_name:
            raise RuntimeError("session_id='home' requires bot_name or display_name")
        session_id = _resolve_home_chat_session_id(orca_bin, bot_name, env_args)
        resolved_via_home = True
        if explicit_send_sid and configured_sid and configured_sid.lower() != "home":
            send_text = _format_group_fallback_prompt(text, group_name)
            payload["_used_alternate_session"] = True

    if explicit_send_sid and explicit_send_sid != configured_sid:
        payload["_used_alternate_session"] = True

    send_argv = [orca_bin, "agent", "send", session_id, send_text, "--json"] + env_args
    try:
        send_output = _run_orca(send_argv, timeout=30)
    except RuntimeError as exc:
        if resolved_via_home or not _is_bot_group_send_error(str(exc), session_id):
            raise
        bot_name = str(
            bot_cfg.get("bot_name")
            or bot_cfg.get("display_name")
            or payload.get("group_member_name")
            or payload.get("bot")
            or ""
        ).strip()
        if not bot_name:
            raise
        sys.stderr.write(
            "bridge: session %s belongs to a bot group; falling back to %s Home chat\n"
            % (session_id, bot_name)
        )
        session_id = _resolve_home_chat_session_id(orca_bin, bot_name, env_args)
        fallback_text = _format_group_fallback_prompt(text, group_name)
        payload["_used_alternate_session"] = True
        send_argv = [
            orca_bin, "agent", "send", session_id, fallback_text, "--json"
        ] + env_args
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
# Group chat support (Assembit & generic Orca bot groups)
# ---------------------------------------------------------------------------

_MENTION_TOKEN_RE = re.compile(r"(?:^|(?<=[^\w]))@([A-Za-z0-9._-]+)")
_DEFAULT_GROUP_RECENT_PUBLISHED_MAX = 32


def is_group_bot(bot_cfg):
    """Return True when a bot entry is configured as a multi-member group chat."""
    if not isinstance(bot_cfg, dict):
        return False
    if str(bot_cfg.get("kind") or "").strip().lower() == "group":
        return True
    if str(bot_cfg.get("mode") or "").strip().lower() == "group":
        return True
    if _as_bool(bot_cfg.get("is_group"), False):
        return True
    if _as_bool(bot_cfg.get("isGroup"), False):
        return True
    return False


def get_group_members(bot_cfg):
    """Return normalized, deduplicated member dicts for a group bot."""
    if not isinstance(bot_cfg, dict):
        return []
    raw_members = bot_cfg.get("members")
    if not isinstance(raw_members, list):
        return []
    members = []
    seen_ids = set()
    for item in raw_members:
        if not isinstance(item, dict):
            continue
        member_id = str(item.get("id") or "").strip()
        if not member_id:
            continue
        key = member_id.lower()
        if key in seen_ids:
            continue
        seen_ids.add(key)
        name = str(item.get("name") or item.get("display_name") or member_id).strip()
        if not name:
            name = member_id
        accent_color = str(
            item.get("accentColor")
            or item.get("accent_color")
            or item.get("accentHex")
            or item.get("accent_hex")
            or ""
        ).strip()
        member = {
            "id": member_id,
            "name": name,
            "session_id": str(item.get("session_id") or item.get("sessionId") or "").strip(),
            "send_session_id": str(
                item.get("send_session_id") or item.get("sendSessionId") or ""
            ).strip(),
            "bot_name": str(item.get("bot_name") or item.get("botName") or "").strip(),
            "accent_color": accent_color,
        }
        for passthrough in (
            "mode", "argv", "command", "shell", "orca_bin",
            "environment", "wait_timeout_sec", "timeout_sec",
        ):
            if item.get(passthrough) is not None:
                member[passthrough] = item[passthrough]
        members.append(member)
    return members


def resolve_group_member(bot_cfg, identifier, members=None):
    """Look up a group member by id or display name (case-insensitive)."""
    needle = str(identifier or "").strip().lower()
    if not needle:
        return None
    candidates = members if members is not None else get_group_members(bot_cfg)
    for member in candidates:
        if member["id"].lower() == needle or member["name"].lower() == needle:
            return member
    return None


def resolve_default_member(bot_cfg, members=None):
    """Return the configured default member, or the first member when unset."""
    candidates = members if members is not None else get_group_members(bot_cfg)
    if not candidates:
        return None
    raw_default = str(
        bot_cfg.get("default_member") or bot_cfg.get("defaultMember") or ""
    ).strip()
    if raw_default:
        found = resolve_group_member(bot_cfg, raw_default, members=candidates)
        if found is not None:
            return found
    return candidates[0]


def get_group_poll_interval(config, bot_cfg):
    """Return group poll interval in seconds (0.0 = polling disabled)."""
    raw = None
    if isinstance(bot_cfg, dict):
        for key in ("poll_interval_seconds", "poll_interval_sec"):
            if bot_cfg.get(key) is not None:
                raw = bot_cfg.get(key)
                break
    if raw is None and isinstance(config, dict):
        for key in ("group_poll_interval_seconds", "group_poll_interval_sec"):
            if config.get(key) is not None:
                raw = config.get(key)
                break
    if raw is None or raw == "":
        return 0.0
    if isinstance(raw, bool):
        return 0.0
    try:
        value = float(raw)
    except (TypeError, ValueError):
        return 0.0
    return value if value > 0 else 0.0


def validate_group_config(bot_cfg):
    """Validate a group bot config dict; raises ValueError on invalid setup."""
    if not isinstance(bot_cfg, dict):
        raise ValueError("group bot config must be a JSON object")
    raw_members = bot_cfg.get("members")
    if not isinstance(raw_members, list) or not raw_members:
        raise ValueError("group bot requires a non-empty members list")
    seen = set()
    for index, item in enumerate(raw_members):
        if not isinstance(item, dict):
            raise ValueError("group member at index %d must be an object" % index)
        member_id = str(item.get("id") or "").strip()
        if not member_id:
            raise ValueError("group member at index %d missing id" % index)
        lower_id = member_id.lower()
        if lower_id in seen:
            raise ValueError("duplicate group member id: %s" % member_id)
        seen.add(lower_id)
        session_id = str(
            item.get("session_id")
            or item.get("sessionId")
            or item.get("send_session_id")
            or item.get("sendSessionId")
            or ""
        ).strip()
        has_runner = bool(session_id or item.get("argv") or item.get("command"))
        if not has_runner:
            raise ValueError(
                "group member '%s' requires session_id, argv, or command" % member_id
            )
    members = get_group_members(bot_cfg)
    raw_default = str(
        bot_cfg.get("default_member") or bot_cfg.get("defaultMember") or ""
    ).strip()
    if raw_default and resolve_group_member(bot_cfg, raw_default, members=members) is None:
        raise ValueError("default_member '%s' not found in group members" % raw_default)
    for key in ("poll_interval_seconds", "poll_interval_sec"):
        raw_poll = bot_cfg.get(key)
        if raw_poll is not None and raw_poll != "":
            if isinstance(raw_poll, bool):
                raise ValueError("%s must be a non-negative number" % key)
            try:
                interval = float(raw_poll)
            except (TypeError, ValueError):
                raise ValueError("%s must be a non-negative number" % key)
            if interval < 0:
                raise ValueError("%s must be a non-negative number" % key)
    return members


def resolve_group_targets(text, bot_cfg):
    """Resolve which group members should receive an outgoing watch message.

    Supports leading or inline `@<member_id>`, `@<member_name>` (case-insensitive),
    and `@all`. Falls back to `default_member` (or the first member) when no
    configured member is mentioned.
    """
    members = get_group_members(bot_cfg)
    if not members:
        raise RuntimeError("group bot has no members configured")
    body = str(text or "")

    # Check single-token mentions (@tiko, @pixa, @all, ...), ignoring email
    # addresses such as user@pixa.com via the non-word lookbehind.
    tokens = _MENTION_TOKEN_RE.findall(body)
    if any(token.lower() == "all" for token in tokens):
        return list(members)

    matched = []
    seen_ids = set()
    for token in tokens:
        member = resolve_group_member(bot_cfg, token, members=members)
        if member is not None and member["id"].lower() not in seen_ids:
            matched.append(member)
            seen_ids.add(member["id"].lower())

    # Also support multi-word member display names (e.g. `@Design Bot`).
    for member in members:
        if " " not in member["name"] or member["id"].lower() in seen_ids:
            continue
        pattern = r"(?:^|(?<=[^\w]))@" + re.escape(member["name"]) + r"(?=$|[^\w])"
        if re.search(pattern, body, flags=re.IGNORECASE):
            matched.append(member)
            seen_ids.add(member["id"].lower())

    if matched:
        return matched
    default_member = resolve_default_member(bot_cfg, members=members)
    return [default_member] if default_member is not None else []


def _sanitize_sender_name(sender_name):
    return re.sub(r"[\r\n,\s]+", " ", str(sender_name or "")).strip()


def _format_sender_tag(sender_name):
    clean = _sanitize_sender_name(sender_name)
    return ("sender:%s" % clean) if clean else ""


def _strip_leading_sender_prefix(text, sender_name):
    """Remove a redundant leading `**<sender>:** `, `**<sender>**: `, or
    `<sender>: ` prefix so we never double-prefix group messages."""
    clean_sender = _sanitize_sender_name(sender_name)
    if not clean_sender or text is None:
        return "" if text is None else str(text)
    raw = str(text)
    escaped = re.escape(clean_sender)
    patterns = (
        r"^[ \t]*\*\*" + escaped + r"\s*:\*\*[ \t]*",
        r"^[ \t]*\*\*" + escaped + r"\*\*\s*:[ \t]*",
        r"^[ \t]*" + escaped + r"\s*:[ \t]*",
    )
    for pattern in patterns:
        match = re.match(pattern, raw, flags=re.IGNORECASE)
        if match:
            return raw[match.end():]
    return raw


def _detect_leading_group_member(text, bot_cfg):
    """If `text` starts with `**<MemberName>:** ` matching a group member,
    return that member's canonical display name; otherwise None."""
    if not text or not is_group_bot(bot_cfg):
        return None
    raw = str(text)
    for member in get_group_members(bot_cfg):
        for alias in (member["name"], member["id"]):
            escaped = re.escape(alias)
            if re.match(
                r"^[ \t]*\*\*" + escaped + r"\s*:\*\*[ \t]*",
                raw,
                flags=re.IGNORECASE,
            ) or re.match(
                r"^[ \t]*\*\*" + escaped + r"\*\*\s*:[ \t]*",
                raw,
                flags=re.IGNORECASE,
            ):
                return member["name"]
    return None


def _build_member_runner_config(config, bot_cfg, member):
    """Construct an effective single-bot runner config for one group member."""
    runner_cfg = {}
    for inherited_key in (
        "orca_bin", "environment", "wait_timeout_sec", "timeout_sec", "shell"
    ):
        val = get_setting(config, bot_cfg, inherited_key, None)
        if val is not None:
            runner_cfg[inherited_key] = val
    for member_key in (
        "orca_bin", "environment", "wait_timeout_sec", "timeout_sec",
        "shell", "argv", "command", "session_id", "send_session_id", "bot_name",
    ):
        if member.get(member_key):
            runner_cfg[member_key] = member[member_key]
    runner_cfg["display_name"] = member["name"]
    if not runner_cfg.get("bot_name"):
        runner_cfg["bot_name"] = member["name"]
    member_mode = str(member.get("mode") or "").strip().lower()
    if member_mode:
        runner_cfg["mode"] = member_mode
    elif runner_cfg.get("argv") or runner_cfg.get("command"):
        runner_cfg["mode"] = "command"
    else:
        runner_cfg["mode"] = "orca_agent"
    return runner_cfg


def run_group_member(config, bot_id, bot_cfg, member, payload):
    """Execute one targeted member of a group chat and return its raw reply."""
    runner_cfg = _build_member_runner_config(config, bot_cfg, member)
    member_payload = dict(payload)
    member_payload["group_member_id"] = member["id"]
    member_payload["group_member_name"] = member["name"]
    member_payload["group_name"] = str(bot_cfg.get("display_name") or bot_id)
    reply = run_bot(config, bot_id, runner_cfg, member_payload)
    if member_payload.get("_used_alternate_session"):
        payload["_used_alternate_session_%s" % member["id"].lower()] = True
    return reply


def _message_fingerprint(text):
    return hashlib.sha256(str(text or "").strip().encode("utf-8")).hexdigest()


def _read_member_latest_message(config, bot_id, bot_cfg, member):
    """Read `(message_id, text)` for a group member's Orca agent session."""
    runner_cfg = _build_member_runner_config(config, bot_cfg, member)
    session_id = str(runner_cfg.get("session_id") or "").strip()
    if not session_id:
        return None
    orca_bin = str(runner_cfg.get("orca_bin") or "orca")
    environment = runner_cfg.get("environment")
    env_args = ["--environment", str(environment)] if environment else []
    if session_id.lower() == "home":
        bot_name = str(
            runner_cfg.get("bot_name") or runner_cfg.get("display_name") or member["name"]
        ).strip()
        chats_output = _run_orca(
            [orca_bin, "bot", "chats", "--bot", bot_name, "--json"] + env_args,
            timeout=30,
        )
        session_id = extract_home_chat_id(chats_output)
    read_output = _run_orca(
        [orca_bin, "agent", "read", session_id, "--json"] + env_args,
        timeout=30,
    )
    return extract_latest_assistant_message(read_output)


def has_pollable_groups(config):
    """Return True if at least one group bot has members and poll_interval > 0."""
    bots = config.get("bots") if isinstance(config, dict) else None
    if not isinstance(bots, dict):
        return False
    for bot_cfg in bots.values():
        if not is_group_bot(bot_cfg):
            continue
        if get_group_poll_interval(config, bot_cfg) <= 0:
            continue
        if any(m.get("session_id") for m in get_group_members(bot_cfg)):
            return True
    return False


class GroupMemberPoller:
    """Lightweight daemon poller for autonomous replies in Orca bot groups.

    Periodically runs `orca agent read` on configured group member sessions.
    - Seeds last-seen message state on first successful read (zero startup spam).
    - Deduplicates replies already published by watch-triggered turns via
      in-flight guards and recent-reply content fingerprints.
    - Catches all transient CLI/network errors so it never crashes the bridge.
    """

    def __init__(self, config, reader=None, publisher=None):
        self.config = config
        self.reader = reader or _read_member_latest_message
        self.publisher = publisher
        self._lock = threading.Lock()
        self._publish_lock = threading.Lock()
        self._member_state = {}
        self._in_flight = {}
        self._recent_published = {}
        self._next_poll_at = {}
        self._stop_event = None
        self._thread = None

    def begin_turn(self, bot_id, member_id):
        key = (str(bot_id), str(member_id).lower())
        with self._lock:
            self._in_flight[key] = self._in_flight.get(key, 0) + 1

    def end_turn(self, bot_id, member_id):
        key = (str(bot_id), str(member_id).lower())
        with self._lock:
            remaining = self._in_flight.get(key, 0) - 1
            if remaining <= 0:
                self._in_flight.pop(key, None)
            else:
                self._in_flight[key] = remaining

    def record_direct_reply(self, bot_id, member_id, raw_reply, msg_id=None):
        """Record a reply published directly by a watch-triggered turn so the
        poller never double-posts it."""
        if not raw_reply or not str(raw_reply).strip():
            return
        key = (str(bot_id), str(member_id).lower())
        digest = _message_fingerprint(raw_reply)
        with self._lock:
            recent = self._recent_published.get(key)
            if recent is None:
                recent = deque(maxlen=_DEFAULT_GROUP_RECENT_PUBLISHED_MAX)
                self._recent_published[key] = recent
            recent.append(digest)
            state = self._member_state.get(key)
            if state is None:
                state = {"seeded": True, "last_seen_id": msg_id, "last_seen_hash": digest}
                self._member_state[key] = state
            else:
                state["last_seen_hash"] = digest
                if msg_id is not None:
                    state["last_seen_id"] = msg_id

    def _pollable_groups(self):
        bots = self.config.get("bots") if isinstance(self.config, dict) else None
        if not isinstance(bots, dict):
            return []
        result = []
        for bot_id, bot_cfg in bots.items():
            if not is_group_bot(bot_cfg):
                continue
            interval = get_group_poll_interval(self.config, bot_cfg)
            if interval <= 0:
                continue
            members = [m for m in get_group_members(bot_cfg) if m.get("session_id")]
            if members:
                result.append((bot_id, bot_cfg, interval, members))
        return result

    def poll_once(self, now=None, force=False):
        """Run one poll sweep across all due pollable groups.

        Returns a list of published event dicts `{bot_id, member_id, sender, text}`.
        """
        current_time = time.monotonic() if now is None else float(now)
        published_events = []

        for bot_id, bot_cfg, interval, members in self._pollable_groups():
            with self._lock:
                due_at = self._next_poll_at.get(bot_id, 0.0)
                if not force and due_at > current_time:
                    continue
                self._next_poll_at[bot_id] = current_time + interval

            title = str(bot_cfg.get("display_name") or bot_id)
            max_chars = int(get_setting(self.config, bot_cfg, "max_reply_chars", DEFAULT_MAX_CHARS))
            max_chunks = int(get_setting(self.config, bot_cfg, "max_reply_chunks", DEFAULT_MAX_CHUNKS))
            preserve = get_bool_setting(self.config, bot_cfg, "preserve_inline_markdown", False)
            chunk_delay = float(
                get_setting(self.config, bot_cfg, "chunk_delay_sec", DEFAULT_CHUNK_DELAY_SEC)
            )

            for member in members:
                key = (str(bot_id), member["id"].lower())
                with self._lock:
                    if self._in_flight.get(key, 0) > 0:
                        continue
                try:
                    latest = self.reader(self.config, bot_id, bot_cfg, member)
                except Exception as exc:
                    sys.stderr.write(
                        "bridge: group poll read failed (%s/%s): %r\n"
                        % (bot_id, member["id"], exc)
                    )
                    continue

                should_publish = False
                reply_text = ""
                with self._lock:
                    if self._in_flight.get(key, 0) > 0:
                        continue
                    state = self._member_state.get(key)
                    if latest is None:
                        if state is None:
                            self._member_state[key] = {
                                "seeded": True,
                                "last_seen_id": None,
                                "last_seen_hash": None,
                            }
                        continue

                    msg_id, content = latest
                    content_hash = _message_fingerprint(content)
                    if state is None or not state.get("seeded"):
                        # First successful read: seed baseline without spamming history.
                        self._member_state[key] = {
                            "seeded": True,
                            "last_seen_id": msg_id,
                            "last_seen_hash": content_hash,
                        }
                        continue

                    same_hash = content_hash == state.get("last_seen_hash")
                    same_id = msg_id is not None and msg_id == state.get("last_seen_id")
                    if same_id or (same_hash and (msg_id is None or state.get("last_seen_id") is None)):
                        if msg_id is not None and state.get("last_seen_id") is None:
                            state["last_seen_id"] = msg_id
                        recent = self._recent_published.get(key)
                        if recent and content_hash in recent:
                            try:
                                recent.remove(content_hash)
                            except ValueError:
                                pass
                        continue

                    recent = self._recent_published.get(key)
                    if recent and content_hash in recent:
                        try:
                            recent.remove(content_hash)
                        except ValueError:
                            pass
                        state["last_seen_id"] = msg_id
                        state["last_seen_hash"] = content_hash
                        continue

                    state["last_seen_id"] = msg_id
                    state["last_seen_hash"] = content_hash
                    if content.strip().upper() == "NO_REPLY":
                        continue
                    should_publish = True
                    reply_text = content

                if should_publish:
                    try:
                        cleaned_reply, actions = extract_watch_actions(reply_text)
                        extra_tags = ["needs-attention"] if actions else None
                        with self._publish_lock:
                            _publish_watch_chunks(
                                self.config,
                                title=title,
                                text=cleaned_reply,
                                max_chars=max_chars,
                                max_chunks=max_chunks,
                                preserve=preserve,
                                chunk_delay=chunk_delay,
                                actions=actions or None,
                                tags=extra_tags,
                                sender_name=member["name"],
                                publisher=self.publisher,
                            )
                        published_events.append({
                            "bot_id": bot_id,
                            "member_id": member["id"],
                            "sender": member["name"],
                            "text": reply_text,
                        })
                    except Exception as exc:
                        sys.stderr.write(
                            "bridge: group poll publish failed (%s/%s): %r\n"
                            % (bot_id, member["id"], exc)
                        )
        return published_events

    def start(self):
        """Start the daemon polling thread; first sweep seeds baselines only."""
        with self._lock:
            if self._thread is not None:
                return self._thread
            stop_event = threading.Event()
            self._stop_event = stop_event

            def _loop():
                while not stop_event.is_set():
                    try:
                        self.poll_once()
                    except Exception as exc:
                        sys.stderr.write("bridge: group poller loop failed: %r\n" % exc)
                    intervals = [g[2] for g in self._pollable_groups()]
                    sleep_sec = max(1.0, min(intervals)) if intervals else 5.0
                    stop_event.wait(min(sleep_sec, 5.0))

            self._thread = threading.Thread(
                target=_loop, name="orca-group-poller", daemon=True
            )
            self._thread.start()
            return self._thread

    def stop(self):
        with self._lock:
            if self._stop_event is not None:
                self._stop_event.set()


# ---------------------------------------------------------------------------
# ntfy publishing
# ---------------------------------------------------------------------------

def _header_safe(value):
    sanitized = re.sub(r"[\r\n]+", " ", str(value))
    try:
        sanitized.encode("latin-1")
        return sanitized
    except UnicodeEncodeError:
        return sanitized.encode("latin-1", "replace").decode("latin-1")


def format_actions_header(actions):
    """Build the ntfy `Actions` header value as a pure-ASCII JSON array.

    Uses ntfy's JSON array syntax (`[{"action": "broadcast", ...}]`) with
    `ensure_ascii=True`, so the resulting HTTP header is pure ASCII (safe for
    `latin-1` / HTTP/1.1), immune to `,;=`, quotes, and CR/LF header injection,
    and preserves Unicode/emoji labels and payloads losslessly. Capped at
    MAX_WATCH_ACTIONS (ntfy's hard limit of 3). Returns "" when there is
    nothing to send.
    """
    if not isinstance(actions, (list, tuple)):
        return ""
    entries = []
    seen_ids = set()
    for item in actions:
        if len(entries) >= MAX_WATCH_ACTIONS:
            break
        normalized = _normalize_watch_action(item, seen_ids)
        if normalized is None:
            continue
        entries.append({
            "action": "broadcast",
            "label": normalized["label"],
            "extras": {
                "action_id": normalized["id"],
                "payload": normalized["payload"],
                "style": normalized["style"],
            },
            "clear": True,
        })
    if not entries:
        return ""
    return json.dumps(entries, ensure_ascii=True)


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
        headers["Actions"] = actions_header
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


def _merge_sender_tag(tags, sender_tag):
    """Prepend `sender:<Name>` to `tags` unless a `sender:` tag is already present."""
    result = [tag for tag in (_tag_safe(t) for t in (tags or [])) if tag]
    if sender_tag and not any(t.lower().startswith("sender:") for t in result):
        result.insert(0, sender_tag)
    return result


def _publish_watch_chunks(
    config,
    title,
    text,
    max_chars=DEFAULT_MAX_CHARS,
    max_chunks=DEFAULT_MAX_CHUNKS,
    preserve=False,
    chunk_delay=DEFAULT_CHUNK_DELAY_SEC,
    actions=None,
    tags=None,
    priority=None,
    sender_name=None,
    empty_fallback="(balasan kosong)",
    publisher=None,
):
    """Split `text` for the watch and publish ordered chunks to ntfy.

    When `sender_name` is set (group chat or `/notify` with `sender`):
      - strips any redundant leading `**<sender>:** ` / `<sender>: ` prefix,
      - reserves char/byte budget for `**<sender>:** `,
      - prepends `**<sender>:** ` to every emitted chunk, and
      - attaches `sender:<sender>` tag to every chunk (merged cleanly with
        `tags` on the last chunk).
    """
    publish_fn = publisher or (
        lambda t, m, actions=None, tags=None, priority=None: publish_to_ntfy(
            config, t, m, actions=actions, tags=tags, priority=priority
        )
    )
    clean_sender = _sanitize_sender_name(sender_name) if sender_name else ""
    sender_tag = _format_sender_tag(clean_sender) if clean_sender else ""
    speaker_prefix = ("**%s:** " % clean_sender) if clean_sender else ""

    body_text = _strip_leading_sender_prefix(text, clean_sender) if clean_sender else text
    chunk_max_chars = max_chars
    chunk_max_bytes = DEFAULT_MAX_BYTES
    if speaker_prefix:
        chunk_max_chars = max(32, max_chars - len(speaker_prefix))
        chunk_max_bytes = max(64, DEFAULT_MAX_BYTES - len(speaker_prefix.encode("utf-8")))

    chunks = split_for_watch(
        body_text,
        max_chars=chunk_max_chars,
        max_chunks=max_chunks,
        max_bytes=chunk_max_bytes,
        preserve_inline_markdown=preserve,
    )
    if not any(chunk.strip() for chunk in chunks):
        chunks = [empty_fallback]

    if speaker_prefix:
        chunks = [speaker_prefix + chunk for chunk in chunks]

    last_index = len(chunks) - 1
    last_tags = _merge_sender_tag(tags, sender_tag)
    non_last_tags = [sender_tag] if sender_tag else None

    for index, chunk in enumerate(chunks):
        if index and chunk_delay > 0:
            # small pause so ntfy delivers the chunks in exact order
            time.sleep(chunk_delay)
        if index == last_index:
            publish_fn(
                title,
                chunk,
                actions=actions or None,
                tags=last_tags or None,
                priority=priority,
            )
        else:
            publish_fn(
                title,
                chunk,
                actions=None,
                tags=non_last_tags,
                priority=None,
            )
    return len(chunks)


def process_group_webhook(config, bot_id, bot_cfg, payload, group_poller=None):
    """Route a watch message to targeted group member(s) and publish replies
    attributed with `Title: <group name>`, `sender:<MemberName>` tag, and
    `**<MemberName>:** ` body prefix."""
    title = str(bot_cfg.get("display_name") or bot_id)
    max_chars = int(get_setting(config, bot_cfg, "max_reply_chars", DEFAULT_MAX_CHARS))
    max_chunks = int(get_setting(config, bot_cfg, "max_reply_chunks", DEFAULT_MAX_CHUNKS))
    preserve = get_bool_setting(config, bot_cfg, "preserve_inline_markdown", False)
    chunk_delay = float(
        get_setting(config, bot_cfg, "chunk_delay_sec", DEFAULT_CHUNK_DELAY_SEC)
    )
    try:
        targets = resolve_group_targets(payload.get("text") or "", bot_cfg)
    except Exception as exc:
        try:
            notice = format_for_watch("Error: %s" % exc, max_chars=300)
            publish_to_ntfy(config, title, notice)
        except Exception:
            sys.stderr.write("bridge: failed to publish group error notice: %r\n" % exc)
        return

    publish_lock = getattr(group_poller, "_publish_lock", None) or threading.Lock()

    def _handle_member(member):
        if group_poller is not None:
            group_poller.begin_turn(bot_id, member["id"])
        try:
            member_run_payload = dict(payload)
            raw_reply = run_group_member(config, bot_id, bot_cfg, member, member_run_payload)
            used_alternate = bool(
                member_run_payload.get("_used_alternate_session_%s" % member["id"].lower())
            )
            if group_poller is not None and not used_alternate:
                group_poller.record_direct_reply(bot_id, member["id"], raw_reply)
            cleaned_reply, actions = extract_watch_actions(raw_reply)
            extra_tags = ["needs-attention"] if actions else None
            with publish_lock:
                _publish_watch_chunks(
                    config,
                    title=title,
                    text=cleaned_reply,
                    max_chars=max_chars,
                    max_chunks=max_chunks,
                    preserve=preserve,
                    chunk_delay=chunk_delay,
                    actions=actions or None,
                    tags=extra_tags,
                    sender_name=member["name"],
                )
        except Exception as exc:
            try:
                notice = format_for_watch("Error: %s" % exc, max_chars=300)
                with publish_lock:
                    _publish_watch_chunks(
                        config,
                        title=title,
                        text=notice,
                        max_chars=max_chars,
                        max_chunks=1,
                        preserve=False,
                        chunk_delay=0,
                        sender_name=member["name"],
                    )
            except Exception:
                sys.stderr.write(
                    "bridge: failed to publish member error notice (%s/%s): %r\n"
                    % (bot_id, member["id"], exc)
                )
        finally:
            if group_poller is not None:
                group_poller.end_turn(bot_id, member["id"])

    if len(targets) == 1:
        _handle_member(targets[0])
    else:
        with ThreadPoolExecutor(max_workers=len(targets)) as executor:
            futures = [executor.submit(_handle_member, member) for member in targets]
            for future in futures:
                future.result()


def process_webhook(config, payload, group_poller=None):
    """Worker-thread entry point: run the bot and publish the reply to ntfy."""
    bot_id = str(payload.get("bot") or "").strip()
    bot_cfg = get_bot_config(config, bot_id) or {}
    if is_group_bot(bot_cfg):
        process_group_webhook(config, bot_id, bot_cfg, payload, group_poller=group_poller)
        return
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
        extra_tags = ["needs-attention"] if actions else None
        _publish_watch_chunks(
            config,
            title=title,
            text=cleaned_reply,
            max_chars=max_chars,
            max_chunks=max_chunks,
            preserve=preserve,
            chunk_delay=chunk_delay,
            actions=actions or None,
            tags=extra_tags,
        )
    except Exception as exc:  # tell the watch user something failed
        try:
            notice = format_for_watch("Error: %s" % exc, max_chars=300)
            publish_to_ntfy(config, title, notice)
        except Exception:
            sys.stderr.write("bridge: failed to publish error notice: %r\n" % exc)


# ---------------------------------------------------------------------------
# Proactive push: POST /notify
# ---------------------------------------------------------------------------

def process_notify(config, payload):
    """Publish a proactive message (lifecycle hook, CI, external automation)
    to ntfy. Returns the number of chunks published.

    Supports optional `sender` / `sender_name` / `senderName` for group speaker
    attribution (`Tags: sender:<Name>` and `**<Name>:** ` body prefix).
    Raises ValueError when `text` is missing/blank or `sender` is non-string;
    ntfy publish failures propagate to the caller.
    """
    bot_id = str(payload.get("bot") or "").strip()
    bot_cfg = get_bot_config(config, bot_id) if bot_id else None
    text = payload.get("text")
    if not isinstance(text, str) or not text.strip():
        raise ValueError("missing required field: text (non-empty string)")

    raw_sender = None
    for sender_key in ("sender", "sender_name", "senderName"):
        if sender_key in payload and payload.get(sender_key) is not None:
            raw_sender = payload.get(sender_key)
            break
    if raw_sender is not None and not isinstance(raw_sender, str):
        raise ValueError("invalid field: sender")
    sender_name = (raw_sender or "").strip()
    if sender_name and bot_cfg and is_group_bot(bot_cfg):
        matched_member = resolve_group_member(bot_cfg, sender_name)
        if matched_member is not None:
            sender_name = matched_member["name"]
    elif not sender_name and bot_cfg and is_group_bot(bot_cfg):
        detected = _detect_leading_group_member(text, bot_cfg)
        if detected:
            sender_name = detected

    title = str(payload.get("title") or "").strip()
    if not title:
        title = str(bot_cfg.get("display_name") or bot_id) if bot_cfg else "Orca"
    max_chars = int(get_setting(config, bot_cfg, "max_reply_chars", DEFAULT_MAX_CHARS))
    max_chunks = int(get_setting(config, bot_cfg, "max_reply_chunks", DEFAULT_MAX_CHUNKS))
    preserve = get_bool_setting(config, bot_cfg, "preserve_inline_markdown", False)
    chunk_delay = float(
        get_setting(config, bot_cfg, "chunk_delay_sec", DEFAULT_CHUNK_DELAY_SEC)
    )

    # Inline action markers in the text work too; explicit `actions` merge in.
    cleaned, actions = extract_watch_actions(text)
    explicit_actions = payload.get("actions")
    if isinstance(explicit_actions, list):
        seen_ids = {action["id"] for action in actions}
        for item in explicit_actions:
            if len(actions) >= MAX_WATCH_ACTIONS:
                break
            normalized = _normalize_watch_action(item, seen_ids)
            if normalized is not None:
                actions.append(normalized)
    actions = actions[:MAX_WATCH_ACTIONS]

    tags = []
    raw_tags = payload.get("tags")
    if isinstance(raw_tags, list):
        tags = [tag for tag in (_tag_safe(t) for t in raw_tags if t is not None) if tag]
    if actions and not any(tag.lower() == "needs-attention" for tag in tags):
        tags.append("needs-attention")
    priority = _normalize_priority(payload.get("priority"))

    return _publish_watch_chunks(
        config,
        title=title,
        text=cleaned,
        max_chars=max_chars,
        max_chunks=max_chunks,
        preserve=preserve,
        chunk_delay=chunk_delay,
        actions=actions or None,
        tags=tags or None,
        priority=priority,
        sender_name=sender_name or None,
        empty_fallback="(pesan kosong)",
    )


# ---------------------------------------------------------------------------
# Orca status snapshot: GET /status
# ---------------------------------------------------------------------------

STATUS_CLI_TIMEOUT_SEC = 10
MAX_STATUS_AGENTS = 12
MAX_STATUS_AUTOMATIONS = 12
MAX_STATUS_GATES = 10
SUMMARY_MAX_CHARS = 80
# working/waiting/blocked/error sort before every other state, in this order.
_AGENT_STATE_RANK = {"working": 0, "waiting": 1, "blocked": 1, "error": 2}
_GATE_RESOLVED_STATES = frozenset(
    {"resolved", "approved", "rejected", "done", "closed", "completed", "cancelled"}
)


def _first_key(item, keys, default=""):
    for key in keys:
        value = item.get(key)
        if value is not None and value != "":
            return value
    return default


def _unwrap_result(data):
    if isinstance(data, dict) and isinstance(data.get("result"), dict):
        return data["result"]
    return data


def _find_list(data, keys):
    data = _unwrap_result(data)
    if isinstance(data, list):
        return data
    if isinstance(data, dict):
        for key in keys:
            value = data.get(key)
            if isinstance(value, list):
                return value
    return []


def _run_orca_json(orca_bin, args, timeout=STATUS_CLI_TIMEOUT_SEC):
    output = _run_orca([orca_bin] + list(args), timeout=timeout)
    return json.loads(output)


def _updated_at_key(item):
    """Best-effort epoch-seconds sort key for an `updatedAt`-style field."""
    raw = _first_key(item, ("updatedAt", "updated_at", "updated", "lastUpdate"), None)
    if raw is None or isinstance(raw, bool):
        return 0.0
    if isinstance(raw, (int, float)):
        value = float(raw)
        if value > 1e12:  # epoch milliseconds
            value /= 1000.0
        return value
    text = str(raw).strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return 0.0
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.timestamp()


def _normalize_agent(item):
    summary = str(
        _first_key(
            item,
            (
                "summary",
                "lastAssistantMessage",
                "lastMessage",
                "last_message",
                "detail",
                "title",
            ),
            "",
        )
    ).strip()
    if len(summary) > SUMMARY_MAX_CHARS:
        summary = summary[: SUMMARY_MAX_CHARS - 1].rstrip() + "…"
    agent_id = str(
        _first_key(item, ("orcaSessionId", "id", "sessionId", "session_id"), "")
    )
    name = str(
        _first_key(item, ("name", "agent", "displayName", "label", "title"), "")
    )
    return {
        "id": agent_id or name,
        "name": name or agent_id,
        "repo": str(_first_key(item, ("repo", "repository", "project"), "")),
        "workspace": str(_first_key(item, ("workspace", "worktree", "path", "dir"), "")),
        "state": str(_first_key(item, ("state", "status"), "")).lower(),
        "summary": summary,
    }


def _collect_agents(orca_bin, env_args):
    try:
        data = _run_orca_json(orca_bin, ["agent", "list", "--json"] + env_args)
    except Exception:
        return []
    items = [
        item
        for item in _find_list(data, ("agents", "items", "sessions", "entries"))
        if isinstance(item, dict)
    ]
    items.sort(
        key=lambda item: (
            _AGENT_STATE_RANK.get(
                str(_first_key(item, ("state", "status"), "")).lower(), 3
            ),
            -_updated_at_key(item),
        )
    )
    return [_normalize_agent(item) for item in items[:MAX_STATUS_AGENTS]]


def _collect_automations(orca_bin, env_args):
    try:
        data = _run_orca_json(orca_bin, ["automations", "list", "--json"] + env_args)
    except Exception:
        return []
    result = _unwrap_result(data)
    items = []
    if isinstance(result, list):
        items = result
    elif isinstance(result, dict):
        for key in ("automations", "items"):
            if isinstance(result.get(key), list):
                items = result[key]
                break
    out = []
    for item in items:
        if not isinstance(item, dict):
            continue
        enabled = item.get("enabled", item.get("active"))
        out.append({
            "id": str(_first_key(item, ("id", "name"), "")),
            "name": str(_first_key(item, ("name", "label", "title"), "")),
            "schedule": str(_first_key(item, ("schedule", "cron", "trigger"), "")),
            "enabled": _as_bool(enabled, True),
            "lastStatus": str(
                _first_key(item, ("lastStatus", "last_status", "lastRun", "status"), "")
            ),
        })
    return out[:MAX_STATUS_AUTOMATIONS]


def _collect_pending_gates(orca_bin, env_args):
    try:
        data = _run_orca_json(
            orca_bin, ["orchestration", "gate-list", "--json"] + env_args
        )
    except Exception:
        return []
    items = [
        item
        for item in _find_list(data, ("gates", "items", "pendingGates", "pending"))
        if isinstance(item, dict)
    ]
    out = []
    for item in items:
        state = str(_first_key(item, ("state", "status"), "")).lower()
        if state in _GATE_RESOLVED_STATES:
            continue
        gate_id = str(_first_key(item, ("id", "gateId", "gate_id"), ""))
        if not gate_id:
            continue
        out.append({
            "id": gate_id,
            "title": str(_first_key(item, ("title", "name", "label", "question"), "")),
            "runId": str(_first_key(item, ("runId", "run_id", "run"), "")),
        })
    return out[:MAX_STATUS_GATES]


def collect_orca_status(config):
    """Read-only snapshot of live Orca agents, automations and pending gates.

    Every CLI call gets a short timeout and degrades gracefully to an empty
    list when the `orca` binary is missing or a call fails. Calls run in
    parallel so worst-case latency stays near STATUS_CLI_TIMEOUT_SEC (fitting
    inside the watch's 20s HTTP read timeout) instead of 3x sequential.
    """
    orca_bin = str(config.get("orca_bin") or "orca")
    environment = config.get("environment")
    env_args = ["--environment", str(environment)] if environment else []
    with ThreadPoolExecutor(max_workers=3) as executor:
        agents_future = executor.submit(_collect_agents, orca_bin, env_args)
        automations_future = executor.submit(_collect_automations, orca_bin, env_args)
        gates_future = executor.submit(_collect_pending_gates, orca_bin, env_args)
        agents = agents_future.result()
        automations = automations_future.result()
        pending_gates = gates_future.result()
    return {
        "ok": True,
        "host": str(config.get("host_label") or config.get("host") or "Orca Host"),
        "updatedAtMs": int(time.time() * 1000),
        "agents": agents,
        "automations": automations,
        "pendingGates": pending_gates,
    }


# ---------------------------------------------------------------------------
# OTA watch config sync and zero-ADB pairing
# ---------------------------------------------------------------------------

_CLIENT_BOT_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
_client_config_lock_init = threading.Lock()
_pairing_store_init = threading.Lock()


def get_client_config_lock(server):
    lock = getattr(server, "client_config_lock", None)
    if lock is None:
        with _client_config_lock_init:
            lock = getattr(server, "client_config_lock", None)
            if lock is None:
                lock = threading.Lock()
                server.client_config_lock = lock
    return lock


def get_pairing_store(server):
    store = getattr(server, "pairing_store", None)
    if store is None:
        with _pairing_store_init:
            store = getattr(server, "pairing_store", None)
            if store is None:
                store = PairingStore()
                server.pairing_store = store
    return store


def _client_text(source, keys, field):
    for key in keys:
        if key not in source:
            continue
        value = source.get(key)
        if value is None:
            return ""
        if not isinstance(value, str):
            raise ValueError("invalid field: %s" % field)
        return value.strip()
    return ""


def _existing_client_text(source, keys):
    if not isinstance(source, dict):
        return ""
    for key in keys:
        value = source.get(key)
        if value is not None and value != "":
            return str(value)
    return ""


def _validate_client_url(value, field):
    if not value:
        return ""
    if any(char.isspace() for char in value):
        raise ValueError("invalid field: %s" % field)
    try:
        parsed = urllib.parse.urlparse(value)
        hostname = parsed.hostname
        parsed.port  # Validate the port as well as the scheme and hostname.
    except ValueError:
        raise ValueError("invalid field: %s" % field)
    if parsed.scheme.lower() not in ("http", "https") or not parsed.netloc or not hostname:
        raise ValueError("invalid field: %s" % field)
    return value


def _normalize_client_quick_replies(raw, field):
    if not isinstance(raw, list):
        raise ValueError("invalid field: %s" % field)
    result = []
    seen = set()
    for entry in raw:
        if not isinstance(entry, str):
            raise ValueError("invalid field: %s" % field)
        value = entry.strip()[:32]
        if not value or value in seen:
            continue
        seen.add(value)
        result.append(value)
        if len(result) >= 6:
            break
    return result


def _existing_client_bots(config):
    client_cfg = config.get("client_config")
    if not isinstance(client_cfg, dict) or not isinstance(client_cfg.get("bots"), list):
        return {}
    result = {}
    for bot in client_cfg["bots"]:
        if not isinstance(bot, dict):
            continue
        bot_id = _existing_client_text(bot, ("id",)).strip().lower()
        if bot_id:
            result[bot_id] = bot
    return result


def normalize_client_config_payload(payload, config):
    """Validate and normalize an AppConfig without copying server-only fields."""
    if not isinstance(payload, dict):
        raise ValueError("config must be a JSON object")
    raw_bots = payload.get("bots")
    if not isinstance(raw_bots, list):
        raise ValueError("invalid field: bots")
    if len(raw_bots) > 50:
        raise ValueError("too many bots (maximum 50)")

    client_cfg = config.get("client_config")
    if not isinstance(client_cfg, dict):
        client_cfg = {}
    existing_bots = _existing_client_bots(config)
    ntfy_base_url = _validate_client_url(
        _client_text(payload, ("ntfyBaseUrl", "ntfy_base_url"), "ntfyBaseUrl"),
        "ntfyBaseUrl",
    )
    ntfy_topic = _client_text(payload, ("ntfyTopic", "ntfy_topic"), "ntfyTopic")
    ntfy_token = _client_text(payload, ("ntfyToken", "ntfy_token"), "ntfyToken")
    if not ntfy_token:
        ntfy_token = _existing_client_text(client_cfg, ("ntfyToken", "ntfy_token"))

    bots_out = []
    seen_bot_ids = set()
    for index, source in enumerate(raw_bots):
        if not isinstance(source, dict):
            raise ValueError("invalid bot at index %d" % index)
        field_prefix = "bots[%d]" % index
        bot_id = _client_text(source, ("id",), field_prefix + ".id")
        if not _CLIENT_BOT_ID_RE.fullmatch(bot_id):
            raise ValueError("invalid field: %s.id" % field_prefix)
        id_key = bot_id.lower()
        if id_key in seen_bot_ids:
            raise ValueError("duplicate bot id: %s" % bot_id)
        seen_bot_ids.add(id_key)
        name = _client_text(source, ("name",), field_prefix + ".name")
        if not name:
            raise ValueError("invalid field: %s.name" % field_prefix)
        host = _client_text(source, ("host",), field_prefix + ".host")
        accent = _client_text(
            source, ("accentHex", "accent_hex", "accentColor", "accent_color"),
            field_prefix + ".accentHex",
        )
        webhook_url = _validate_client_url(
            _client_text(
                source, ("webhookUrl", "webhook_url"), field_prefix + ".webhookUrl"
            ),
            field_prefix + ".webhookUrl",
        )
        webhook_token = _client_text(
            source, ("webhookToken", "webhook_token"), field_prefix + ".webhookToken"
        )
        if not webhook_token:
            existing = existing_bots.get(id_key) or {}
            webhook_token = _existing_client_text(
                existing, ("webhookToken", "webhook_token")
            )
        quick_raw = source.get("quickReplies")
        if quick_raw is None and "quick_replies" in source:
            quick_raw = source.get("quick_replies")
        if quick_raw is None and "quickReplies" not in source and "quick_replies" not in source:
            quick_raw = []
        quick_replies = _normalize_client_quick_replies(
            quick_raw, field_prefix + ".quickReplies"
        )

        bot = {
            "id": bot_id,
            "name": name,
            "host": host,
            "accentHex": accent,
            "webhookUrl": webhook_url,
            "webhookToken": webhook_token,
            "quickReplies": quick_replies,
        }
        raw_is_group = source.get("isGroup")
        if raw_is_group is None and "is_group" in source:
            raw_is_group = source.get("is_group")
        is_group = _as_bool(raw_is_group, False)
        raw_members = source.get("members", [])
        if not isinstance(raw_members, list):
            raise ValueError("invalid field: %s.members" % field_prefix)
        members = []
        member_ids = {}
        for member_index, member_source in enumerate(raw_members):
            if not isinstance(member_source, dict):
                raise ValueError("invalid group member at index %d" % member_index)
            member_field = "%s.members[%d]" % (field_prefix, member_index)
            member_id = _client_text(member_source, ("id",), member_field + ".id")
            if not _CLIENT_BOT_ID_RE.fullmatch(member_id):
                raise ValueError("invalid field: %s.id" % member_field)
            member_key = member_id.lower()
            if member_key in member_ids:
                raise ValueError("duplicate group member id: %s" % member_id)
            member_name = _client_text(
                member_source, ("name", "display_name"), member_field + ".name"
            ) or member_id
            member_accent = _client_text(
                member_source,
                ("accentColor", "accentHex", "accent_color", "accent_hex"),
                member_field + ".accentColor",
            )
            member = {"id": member_id, "name": member_name}
            if member_accent:
                member["accentColor"] = member_accent
            members.append(member)
            member_ids[member_key] = member_id
        default_member = _client_text(
            source, ("defaultMember", "default_member"), field_prefix + ".defaultMember"
        )
        if default_member:
            canonical_default = member_ids.get(default_member.lower())
            if canonical_default is None:
                raise ValueError("invalid field: %s.defaultMember" % field_prefix)
            default_member = canonical_default
        if is_group or "isGroup" in source or "is_group" in source:
            bot["isGroup"] = is_group
        if is_group or "members" in source:
            bot["members"] = members
        if default_member:
            bot["defaultMember"] = default_member
        bots_out.append(bot)

    return {
        "ntfyBaseUrl": ntfy_base_url,
        "ntfyTopic": ntfy_topic,
        "ntfyToken": ntfy_token,
        "bots": bots_out,
    }


def persist_client_config(config_path, client_config):
    """Atomically persist the sidecar; return (persisted, warning)."""
    if not config_path:
        return False, "no config path configured; update kept in memory only"
    path = client_config_sidecar_path(config_path)
    tmp_path = path + ".tmp"
    fd = None
    try:
        fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.chmod(tmp_path, 0o600)
        handle = os.fdopen(fd, "w", encoding="utf-8")
        fd = None  # the file object owns the descriptor from here on
        with handle:
            json.dump(client_config, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
        return True, None
    except (OSError, TypeError, ValueError) as exc:
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        return False, "could not persist client config: %s" % exc


def _normalize_client_bot(source, config, default_id=None, include_token=False):
    """Map a bot definition onto the watch's BotConfig JSON shape.

    The payload is built key by key, so server-only fields (argv, command,
    orca_bin, mode, ...) are never copied to the watch. When auto-deriving
    from `config["bots"]` (`include_token=False`), `webhookToken` is left ""
    so a caller holding one bot's token cannot harvest sibling bots' tokens
    or the global `webhook_token` (the watch preserves existing tokens on merge).
    """
    quick = source.get("quick_replies")
    if quick is None:
        quick = source.get("quickReplies")
    webhook_token = ""
    if include_token:
        webhook_token = str(
            source.get("webhookToken")
            or source.get("webhook_token")
            or source.get("token")
            or ""
        )
    bot = {
        "id": str(source.get("id") or default_id or ""),
        "name": str(source.get("name") or source.get("display_name") or default_id or ""),
        "host": str(
            source.get("host") or config.get("host_label") or config.get("host") or ""
        ),
        "accentHex": str(
            source.get("accentHex")
            or source.get("accent_hex")
            or source.get("accentColor")
            or source.get("accent_color")
            or ""
        ),
        "webhookUrl": str(
            source.get("webhookUrl")
            or source.get("webhook_url")
            or source.get("public_webhook_url")
            or ""
        ),
        "webhookToken": webhook_token,
    }
    if isinstance(quick, list):
        bot["quickReplies"] = [str(entry) for entry in quick]
    if is_group_bot(source):
        bot["isGroup"] = True
        members_out = []
        for member in get_group_members(source):
            entry = {
                "id": member["id"],
                "name": member["name"],
            }
            if member["accent_color"]:
                entry["accentColor"] = member["accent_color"]
            members_out.append(entry)
        bot["members"] = members_out
        default_member = resolve_default_member(source)
        if default_member is not None:
            bot["defaultMember"] = default_member["id"]
        else:
            raw_default = str(
                source.get("defaultMember") or source.get("default_member") or ""
            ).strip()
            if raw_default:
                bot["defaultMember"] = raw_default
    elif "isGroup" in source or "is_group" in source:
        # Preserve an explicit false so a watch can clear an earlier group config.
        bot["isGroup"] = False
    return bot


def build_client_config(config):
    """Build a watch-ready AppConfig payload for OTA sync.

    SECURITY INVARIANT: the bridge's write-only `ntfy_token` is NEVER exposed.
    `ntfyToken` is populated only from an explicitly configured
    `client_config.ntfy_token` (or top-level `client_ntfy_token`); otherwise it
    is "" so the watch keeps its own read-only subscribe token.
    """
    client_cfg = config.get("client_config")
    if not isinstance(client_cfg, dict):
        client_cfg = {}
    ntfy_token = _first_key(client_cfg, ("ntfy_token", "ntfyToken"), "")
    if not ntfy_token:
        ntfy_token = config.get("client_ntfy_token")
    bots_out = []
    explicit_bots = client_cfg.get("bots")
    if isinstance(explicit_bots, list):
        for item in explicit_bots:
            if isinstance(item, dict):
                bots_out.append(_normalize_client_bot(item, config, include_token=True))
    else:
        bots = config.get("bots") or {}
        if isinstance(bots, dict):
            for bot_id, bot_cfg in bots.items():
                if isinstance(bot_cfg, dict):
                    bots_out.append(
                        _normalize_client_bot(
                            bot_cfg, config, default_id=bot_id, include_token=False
                        )
                    )
    return {
        "ntfyBaseUrl": str(
            _first_key(client_cfg, ("ntfy_base_url", "ntfyBaseUrl"), "")
            or config.get("ntfy_base_url")
            or ""
        ),
        "ntfyTopic": str(
            _first_key(client_cfg, ("ntfy_topic", "ntfyTopic"), "")
            or config.get("ntfy_topic")
            or ""
        ),
        "ntfyToken": str(ntfy_token or ""),
        "bots": bots_out,
    }


def filter_client_config_for_auth(config, payload, auth_header):
    """Scope explicit `client_config.bots` webhookTokens to the caller's token.

    A caller holding the global `webhook_token` receives the full payload.
    A caller holding only a per-bot token never receives sibling bots' tokens
    (any non-matching `webhookToken` is blanked to ""). Auto-derived configs
    already have empty `webhookToken` values.
    """
    provided = extract_bearer_token(auth_header)
    global_token = str(config.get("webhook_token") or "")
    if token_matches(provided, global_token):
        return payload
    scoped_bots = []
    for bot in payload.get("bots") or []:
        if not isinstance(bot, dict):
            continue
        bot_token = str(bot.get("webhookToken") or "")
        if bot_token and not token_matches(provided, bot_token):
            bot = dict(bot)
            bot["webhookToken"] = ""
        scoped_bots.append(bot)
    scoped = dict(payload)
    scoped["bots"] = scoped_bots
    return scoped


# ---------------------------------------------------------------------------
# Orca CLI invocation helpers: automations + gate resolve (argv lists only)
# ---------------------------------------------------------------------------

def _resolve_orca_invocation(config, bot_cfg):
    """Resolve (orca_bin, env_args): per-bot config wins, then global config."""
    orca_bin = str(get_setting(config, bot_cfg, "orca_bin", "orca"))
    environment = get_setting(config, bot_cfg, "environment", None)
    env_args = ["--environment", str(environment)] if environment else []
    return orca_bin, env_args


_AUTOMATION_ID_RE = re.compile(r"^[A-Za-z0-9._:@/-]+$")
MAX_AUTOMATION_ID_CHARS = 128
_AUTOMATION_RUN_TIMEOUT_SEC = 120
_GATE_ACTION_RE = re.compile(r"^gate:([A-Za-z0-9._-]+):(approve|reject)$")


def validate_automation_id(value):
    """Strict automation id check: non-empty, <=128 chars, safe charset, and
    never a leading '-' so it cannot be mistaken for a CLI flag."""
    if not isinstance(value, str):
        return False
    if not value or len(value) > MAX_AUTOMATION_ID_CHARS:
        return False
    if value.startswith("-"):
        return False
    return _AUTOMATION_ID_RE.fullmatch(value) is not None


def parse_gate_action(text):
    """Parse a `gate:<id>:approve|reject` action payload; None when not matching."""
    match = _GATE_ACTION_RE.fullmatch(str(text or "").strip())
    if not match:
        return None
    return match.group(1), match.group(2)


def gate_resolve_enabled(config):
    """Opt-in 1-tap gate resolution from watch action cards (default off)."""
    watcher_cfg = config.get("watcher")
    if isinstance(watcher_cfg, dict) and _as_bool(watcher_cfg.get("allow_gate_resolve")):
        return True
    return _as_bool(config.get("allow_gate_resolve"))


def run_automation_worker(config, automation_id, bot_cfg, slots):
    """Worker: run one Orca automation and publish a concise notice to ntfy."""
    try:
        orca_bin, env_args = _resolve_orca_invocation(config, bot_cfg)
        title = str(
            (bot_cfg or {}).get("display_name") or config.get("host_label") or "Orca"
        )
        try:
            output = _run_orca(
                [orca_bin, "automations", "run", automation_id, "--json"] + env_args,
                timeout=_AUTOMATION_RUN_TIMEOUT_SEC,
            )
            notice = "Automation %s selesai." % automation_id
            detail = format_for_watch(output or "", max_chars=200).strip()
            if detail:
                notice += "\n" + detail
        except Exception as exc:
            notice = "Automation %s gagal: %s" % (automation_id, str(exc)[:200])
        try:
            publish_to_ntfy(config, title, format_for_watch(notice, max_chars=400))
        except Exception as exc:
            sys.stderr.write("bridge: failed to publish automation notice: %r\n" % exc)
    finally:
        slots.release()


def run_gate_resolve_worker(config, gate_id, decision, bot_cfg, slots):
    """Worker: resolve a pending decision gate and confirm on ntfy."""
    try:
        orca_bin, env_args = _resolve_orca_invocation(config, bot_cfg)
        title = str(
            (bot_cfg or {}).get("display_name") or config.get("host_label") or "Orca"
        )
        try:
            _run_orca(
                [
                    orca_bin, "orchestration", "gate-resolve",
                    "--id", gate_id,
                    "--resolution", decision,
                    "--json",
                ]
                + env_args,
                timeout=30,
            )
            verb = "disetujui" if decision == "approve" else "ditolak"
            notice = "Gate %s %s." % (gate_id, verb)
        except Exception as exc:
            notice = "Gate %s gagal: %s" % (gate_id, str(exc)[:200])
        try:
            publish_to_ntfy(config, title, format_for_watch(notice, max_chars=300))
        except Exception as exc:
            sys.stderr.write("bridge: failed to publish gate notice: %r\n" % exc)
    finally:
        slots.release()


# ---------------------------------------------------------------------------
# Optional Orca watcher (proactive agent/gate alerts) — disabled by default
# ---------------------------------------------------------------------------

DEFAULT_WATCHER_INTERVAL_SEC = 30


def _watcher_enabled(config):
    watcher_cfg = config.get("watcher")
    if not isinstance(watcher_cfg, dict):
        return False
    return _as_bool(watcher_cfg.get("enabled"), False)


class OrcaWatcher:
    """Polls collect_orca_status() and pushes concise alerts to ntfy.

    The first poll_once() only seeds the baseline (known agent states and
    pending gate ids) and never publishes, so starting the watcher causes zero
    notification spam. Later polls alert on:
      - agents transitioning from `working` to `done` / `error` / `waiting`
        (`needs-attention` tag for waiting/error), and
      - newly appearing pending decision gates, with Setuju/Tolak action
        buttons the watch can tap back through /webhook.
    """

    def __init__(self, config, status_collector=None, publisher=None):
        self.config = config
        self.status_collector = status_collector or collect_orca_status
        watcher_cfg = config.get("watcher")
        if not isinstance(watcher_cfg, dict):
            watcher_cfg = {}
        self.title = str(watcher_cfg.get("title") or "Orca")
        self.interval_sec = self._interval(watcher_cfg)
        if publisher is not None:
            self.publisher = publisher
        else:
            def publish(title, message, actions=None, tags=None, priority=None):
                return publish_to_ntfy(
                    self.config, title, message,
                    actions=actions, tags=tags, priority=priority,
                )
            self.publisher = publish
        self._lock = threading.Lock()
        self._seeded = False
        self._agent_states = {}
        self._known_gate_ids = set()
        self._stop_event = None
        self._thread = None

    @staticmethod
    def _interval(watcher_cfg):
        try:
            value = float(
                watcher_cfg.get("interval_sec") or DEFAULT_WATCHER_INTERVAL_SEC
            )
        except (TypeError, ValueError):
            value = DEFAULT_WATCHER_INTERVAL_SEC
        return max(1.0, value)

    def _agent_alert(self, agent, state):
        name = agent.get("name") or agent.get("id") or "?"
        summary = str(agent.get("summary") or "").strip()
        if state == "done":
            message = "Agent %s selesai." % name
            tags = None
        elif state == "error":
            message = "Agent %s error." % name
            tags = ["needs-attention"]
        else:  # waiting / blocked
            message = "Agent %s menunggu persetujuan." % name
            tags = ["needs-attention"]
        if summary:
            message = "%s %s" % (message, summary)
        if len(message) > 300:
            message = message[:299].rstrip() + "…"
        return {
            "kind": "agent",
            "id": agent.get("id"),
            "state": state,
            "title": self.title,
            "message": message,
            "actions": None,
            "tags": tags,
        }

    def _gate_alert(self, gate):
        gate_id = gate.get("id") or ""
        label = gate.get("title") or gate_id
        message = "Gate baru: %s" % label
        run_id = gate.get("runId") or ""
        if run_id:
            message += " (run %s)" % run_id
        if len(message) > 300:
            message = message[:299].rstrip() + "…"
        actions = None
        if parse_gate_action("gate:%s:approve" % gate_id) is not None:
            actions = [
                {
                    "id": "approve",
                    "label": "Setuju",
                    "payload": "gate:%s:approve" % gate_id,
                    "style": "primary",
                },
                {
                    "id": "reject",
                    "label": "Tolak",
                    "payload": "gate:%s:reject" % gate_id,
                    "style": "danger",
                },
            ]
        return {
            "kind": "gate",
            "id": gate_id,
            "title": self.title,
            "message": message,
            "actions": actions,
            "tags": ["needs-attention", "approval"],
        }

    def poll_once(self):
        """One poll cycle; returns the list of alerts that were published."""
        status = self.status_collector(self.config) or {}
        alerts = []
        with self._lock:
            agents = status.get("agents") or []
            gates = status.get("pendingGates") or []
            if not self._seeded:
                for agent in agents:
                    if agent.get("id"):
                        self._agent_states[agent["id"]] = str(
                            agent.get("state") or ""
                        ).lower()
                for gate in gates:
                    if gate.get("id"):
                        self._known_gate_ids.add(gate["id"])
                self._seeded = True
            else:
                for agent in agents:
                    agent_id = agent.get("id") or ""
                    if not agent_id:
                        continue
                    previous = self._agent_states.get(agent_id)
                    state = str(agent.get("state") or "").lower()
                    self._agent_states[agent_id] = state
                    if previous == "working" and state in ("done", "error", "waiting", "blocked"):
                        alerts.append(self._agent_alert(agent, state))
                for gate in gates:
                    gate_id = gate.get("id") or ""
                    if not gate_id or gate_id in self._known_gate_ids:
                        continue
                    self._known_gate_ids.add(gate_id)
                    alerts.append(self._gate_alert(gate))
        for alert in alerts:
            try:
                self.publisher(
                    alert["title"],
                    alert["message"],
                    actions=alert["actions"],
                    tags=alert["tags"],
                )
            except Exception as exc:
                sys.stderr.write("bridge: watcher publish failed: %r\n" % exc)
        return alerts

    def start(self):
        """Start the daemon polling thread; the first poll seeds the baseline."""
        with self._lock:
            if self._thread is not None:
                return self._thread
            stop_event = threading.Event()
            self._stop_event = stop_event

            def _loop():
                while not stop_event.is_set():
                    try:
                        self.poll_once()
                    except Exception as exc:
                        sys.stderr.write("bridge: watcher poll failed: %r\n" % exc)
                    stop_event.wait(self.interval_sec)

            self._thread = threading.Thread(target=_loop, name="orca-watcher", daemon=True)
            self._thread.start()
            return self._thread

    def stop(self):
        with self._lock:
            if self._stop_event is not None:
                self._stop_event.set()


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


def run_worker(config, payload, slots, group_poller=None):
    """Worker-thread wrapper: always release the concurrency slot when done."""
    try:
        process_webhook(config, payload, group_poller=group_poller)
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

    def _send_json(self, status, obj, close_connection=False):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        if close_connection:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        self.wfile.write(body)

    def _read_json_body(self, allow_empty=False):
        """Read a bounded JSON object body.

        Returns (payload, None) on success, or (None, (status, error_obj)).
        """
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            return None, (400, {"ok": False, "error": "invalid content length"})
        if length == 0 and allow_empty:
            return {}, None
        if length <= 0:
            return None, (400, {"ok": False, "error": "invalid content length"})
        if length > MAX_BODY_BYTES:
            return None, (413, {"ok": False, "error": "payload too large"})
        raw = self.rfile.read(length)
        try:
            payload = json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return None, (400, {"ok": False, "error": "malformed JSON payload"})
        if not isinstance(payload, dict):
            return None, (400, {"ok": False, "error": "payload must be a JSON object"})
        return payload, None

    def _query_bot_id(self):
        params = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        values = params.get("bot")
        if not values:
            return None
        return values[0].strip() or None

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/health":
            self._send_json(200, {"ok": True})
            return
        config = self.server.bridge_config
        auth = self.headers.get("Authorization")
        if path == "/status":
            if not authorize_host_endpoint(config, auth, self._query_bot_id()):
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return
            self._send_json(200, collect_orca_status(config))
            return
        if path == "/client-config":
            if not authorize_host_endpoint(config, auth, self._query_bot_id()):
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return
            with get_client_config_lock(self.server):
                client_cfg = build_client_config(config)
            client_cfg = filter_client_config_for_auth(config, client_cfg, auth)
            self._send_json(200, {"ok": True, "config": client_cfg})
            return
        self._send_json(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        if path == "/webhook":
            self._handle_webhook()
        elif path == "/notify":
            self._handle_notify()
        elif path == "/automations/run":
            self._handle_automations_run()
        elif path == "/pair/create":
            self._handle_pair_create()
        elif path == "/pair/claim":
            self._handle_pair_claim()
        else:
            self._send_json(404, {"ok": False, "error": "not found"})

    def do_PUT(self):
        path = self.path.split("?", 1)[0]
        if path != "/client-config":
            self._send_json(404, {"ok": False, "error": "not found"})
            return
        self._handle_client_config_put()

    def _handle_client_config_put(self):
        config = self.server.bridge_config
        if not authorize_global_endpoint(config, self.headers.get("Authorization")):
            self._send_json(
                401, {"ok": False, "error": "unauthorized"}, close_connection=True
            )
            return
        payload, error = self._read_json_body()
        if error is not None:
            self._send_json(error[0], error[1], close_connection=(error[0] == 413))
            return
        source = payload.get("config") if "config" in payload else payload
        if not isinstance(source, dict):
            self._send_json(400, {"ok": False, "error": "config must be a JSON object"})
            return
        try:
            with get_client_config_lock(self.server):
                normalized = normalize_client_config_payload(source, config)
                config["client_config"] = normalized
                persisted, warning = persist_client_config(
                    getattr(self.server, "config_path", None), normalized
                )
                response_config = build_client_config(config)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        response = {
            "ok": True,
            "botCount": len(response_config["bots"]),
            "persisted": persisted,
            "config": response_config,
        }
        if warning:
            response["warning"] = warning
        self._send_json(200, response)

    def _handle_pair_create(self):
        config = self.server.bridge_config
        if not authorize_global_endpoint(config, self.headers.get("Authorization")):
            self._send_json(
                401, {"ok": False, "error": "unauthorized"}, close_connection=True
            )
            return
        payload, error = self._read_json_body(allow_empty=True)
        if error is not None:
            self._send_json(error[0], error[1], close_connection=(error[0] == 413))
            return
        raw_ttl = payload.get("ttlSeconds")
        if raw_ttl is None:
            raw_ttl = payload.get("ttl_seconds", PAIRING_DEFAULT_TTL_SEC)
        if isinstance(raw_ttl, bool):
            self._send_json(400, {"ok": False, "error": "invalid field: ttlSeconds"})
            return
        try:
            ttl = int(raw_ttl)
            if isinstance(raw_ttl, float) and not raw_ttl.is_integer():
                raise ValueError
        except (TypeError, ValueError, OverflowError):
            self._send_json(400, {"ok": False, "error": "invalid field: ttlSeconds"})
            return
        try:
            with get_client_config_lock(self.server):
                if "config" in payload:
                    supplied = payload.get("config")
                    if not isinstance(supplied, dict):
                        raise ValueError("config must be a JSON object")
                    normalized = normalize_client_config_payload(supplied, config)
                    paired_config = build_client_config({"client_config": normalized})
                else:
                    paired_config = build_client_config(config)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        session = get_pairing_store(self.server).create(paired_config, ttl)
        response = {"ok": True}
        response.update(session)
        self._send_json(200, response)

    def _handle_pair_claim(self):
        payload, error = self._read_json_body()
        if error is not None:
            self._send_json(error[0], error[1], close_connection=(error[0] == 413))
            return
        raw_code = payload.get("code")
        if not isinstance(raw_code, str):
            self._send_json(400, {"ok": False, "error": "invalid pairing code"})
            return
        code = re.sub(r"[\s-]+", "", raw_code)
        if not re.fullmatch(r"[0-9]{6}", code):
            self._send_json(400, {"ok": False, "error": "invalid pairing code"})
            return
        status, paired_config = get_pairing_store(self.server).claim(code)
        if status == "lockout":
            self._send_json(429, {"ok": False, "error": PAIRING_LOCKOUT_ERROR})
            return
        if status != "ok":
            self._send_json(
                404, {"ok": False, "error": "invalid or expired pairing code"}
            )
            return
        self._send_json(200, {"ok": True, "config": paired_config})

    def _handle_webhook(self):
        payload, error = self._read_json_body()
        if error is not None:
            self._send_json(error[0], error[1], close_connection=(error[0] == 413))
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

            gate_action = None
            if gate_resolve_enabled(config) and normalized["via"] == "action":
                gate_action = parse_gate_action(text)
            if gate_action is not None:
                # Opt-in 1-tap gate resolution from a watch action card.
                worker = threading.Thread(
                    target=run_gate_resolve_worker,
                    args=(config, gate_action[0], gate_action[1], bot_cfg, slots),
                    daemon=True,
                )
            else:
                group_poller = getattr(self.server, "group_poller", None)
                worker = threading.Thread(
                    target=run_worker,
                    args=(config, normalized, slots, group_poller),
                    daemon=True,
                )
            worker.start()
        except Exception as exc:
            # We still own the slot here: the worker never started (or start()
            # failed), so release it ourselves. Once the worker is running,
            # the worker's finally-block owns the release.
            slots.release()
            sys.stderr.write("bridge: failed to queue worker: %r\n" % exc)

    def _handle_notify(self):
        payload, error = self._read_json_body()
        if error is not None:
            self._send_json(error[0], error[1], close_connection=(error[0] == 413))
            return
        config = self.server.bridge_config
        raw_bot = payload.get("bot")
        if raw_bot is not None and not isinstance(raw_bot, str):
            self._send_json(400, {"ok": False, "error": "invalid field: bot"})
            return
        bot_id = (raw_bot or "").strip()
        if not authorize_host_endpoint(
            config, self.headers.get("Authorization"), bot_id or None
        ):
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return
        try:
            chunks = process_notify(config, payload)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        except Exception as exc:
            self._send_json(502, {"ok": False, "error": str(exc)[:300]})
            return
        self._send_json(200, {"ok": True, "chunks": chunks})

    def _handle_automations_run(self):
        payload, error = self._read_json_body()
        if error is not None:
            self._send_json(error[0], error[1], close_connection=(error[0] == 413))
            return
        config = self.server.bridge_config
        raw_bot = payload.get("bot")
        if raw_bot is not None and not isinstance(raw_bot, str):
            self._send_json(400, {"ok": False, "error": "invalid field: bot"})
            return
        bot_id = (raw_bot or "").strip()
        if not authorize_host_endpoint(
            config, self.headers.get("Authorization"), bot_id or None
        ):
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return
        automation_id = payload.get("id")
        if not validate_automation_id(automation_id):
            self._send_json(400, {"ok": False, "error": "invalid automation id"})
            return
        slots = get_worker_slots(self.server)
        if not slots.acquire(blocking=False):
            self._send_json(429, {"ok": False, "error": "too many concurrent workers"})
            return
        try:
            self._send_json(202, {"ok": True, "queued": True, "id": automation_id})
            bot_cfg = get_bot_config(config, bot_id) if bot_id else None
            worker = threading.Thread(
                target=run_automation_worker,
                args=(config, automation_id, bot_cfg, slots),
                daemon=True,
            )
            worker.start()
        except Exception as exc:
            # We still own the slot here: the worker never started (or start()
            # failed), so release it ourselves.
            slots.release()
            sys.stderr.write("bridge: failed to queue automation worker: %r\n" % exc)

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
    server.config_path = os.path.abspath(args.config)
    server.client_config_lock = threading.Lock()
    server.pairing_store = PairingStore()
    server.worker_slots = threading.BoundedSemaphore(max_concurrent_workers(config))
    watcher = None
    if _watcher_enabled(config):
        watcher = OrcaWatcher(config)
        watcher.start()
        sys.stderr.write(
            "Orca watcher enabled (interval %.0fs)\n" % watcher.interval_sec
        )
    group_poller = None
    if has_pollable_groups(config):
        group_poller = GroupMemberPoller(config)
        server.group_poller = group_poller
        group_poller.start()
        sys.stderr.write("Orca group member poller enabled\n")
    sys.stderr.write("Orca Wear bridge listening on http://%s:%d\n" % (host, port))
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if group_poller is not None:
            group_poller.stop()
        if watcher is not None:
            watcher.stop()
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
