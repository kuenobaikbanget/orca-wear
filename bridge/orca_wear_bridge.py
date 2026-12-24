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
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_MAX_CHARS = 1200
MAX_BODY_BYTES = 1_000_000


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

def format_for_watch(text, max_chars=DEFAULT_MAX_CHARS):
    """Clean heavy markdown and truncate so replies stay readable on a watch."""
    if text is None:
        return ""
    cleaned = str(text).replace("\r\n", "\n").replace("\r", "\n")

    # Fenced code blocks: drop the fence markers, keep the inner content.
    cleaned = re.sub(r"```[a-zA-Z0-9_+-]*[ \t]*\n?", "", cleaned)
    # Images: ![alt](url) -> alt
    cleaned = re.sub(r"!\[([^\]]*)\]\([^)]*\)", r"\1", cleaned)
    # Links: [text](url) -> text
    cleaned = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", cleaned)
    # Headers: strip leading #'s
    cleaned = re.sub(r"(?m)^[ \t]{0,3}#{1,6}[ \t]*", "", cleaned)
    # Bold / italic / strikethrough markers
    cleaned = re.sub(r"(\*\*|__)(.*?)\1", r"\2", cleaned)
    cleaned = re.sub(r"(\*|_)(.*?)\1", r"\2", cleaned)
    cleaned = re.sub(r"~~(.*?)~~", r"\1", cleaned)
    # Inline code backticks and blockquote markers
    cleaned = cleaned.replace("`", "")
    cleaned = re.sub(r"(?m)^[ \t]*>[ \t]?", "", cleaned)
    # Collapse duplicate blank lines
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned)
    cleaned = cleaned.strip()

    if len(cleaned) <= max_chars:
        return cleaned
    truncated = cleaned[: max_chars - 1]
    cut = truncated.rfind(" ")
    if cut > max_chars // 2:
        truncated = truncated[:cut]
    return truncated.rstrip() + "…"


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


def publish_to_ntfy(config, title, message):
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
    max_chars = int(
        bot_cfg.get("max_reply_chars")
        or config.get("max_reply_chars")
        or DEFAULT_MAX_CHARS
    )
    try:
        raw_reply = run_bot(config, bot_id, bot_cfg, payload)
        reply = format_for_watch(raw_reply, max_chars=max_chars)
        if not reply:
            reply = "(balasan kosong)"
        publish_to_ntfy(config, title, reply)
    except Exception as exc:  # tell the watch user something failed
        try:
            notice = format_for_watch("Error: %s" % exc, max_chars=300)
            publish_to_ntfy(config, title, notice)
        except Exception:
            sys.stderr.write("bridge: failed to publish error notice: %r\n" % exc)


# ---------------------------------------------------------------------------
# HTTP server
# ---------------------------------------------------------------------------

class BridgeHandler(BaseHTTPRequestHandler):
    server_version = "OrcaWearBridge/1.1"
    protocol_version = "HTTP/1.1"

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

        normalized = {
            "bot": bot_id,
            "source": str(payload.get("source") or "orca-wear"),
            "via": str(payload.get("via") or ""),
            "text": text,
        }
        self._send_json(202, {"ok": True, "queued": True})

        worker = threading.Thread(
            target=process_webhook,
            args=(config, normalized),
            daemon=True,
        )
        worker.start()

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
