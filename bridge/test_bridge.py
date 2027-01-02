#!/usr/bin/env python3
"""Unit tests for orca_wear_bridge (Python 3 stdlib only)."""

import json
import os
import shlex
import socket
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import orca_wear_bridge as bridge


# ---------------------------------------------------------------------------
# Test helpers
# ---------------------------------------------------------------------------

class MockNtfyHandler(BaseHTTPRequestHandler):
    """Captures published ntfy messages for assertions."""

    received = []
    event = threading.Event()

    @classmethod
    def reset(cls):
        cls.received = []
        cls.event = threading.Event()

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length)
        type(self).received.append({
            "path": self.path,
            "title": self.headers.get("Title"),
            "authorization": self.headers.get("Authorization"),
            "body": body.decode("utf-8"),
            "headers": {key: value for key, value in self.headers.items()},
        })
        type(self).event.set()
        self.send_response(200)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"{}")

    def log_message(self, *args):
        pass


def start_server(handler, config=None):
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    if config is not None:
        server.bridge_config = config
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, server.server_address[1]


def http_post(url, payload, token=None, raw_body=None):
    if raw_body is not None:
        data = raw_body
    else:
        data = json.dumps(payload).encode("utf-8")
    request = urllib.request.Request(url, data=data, method="POST")
    request.add_header("Content-Type", "application/json")
    if token is not None:
        request.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, json.loads(exc.read().decode("utf-8"))
        finally:
            exc.close()


def http_put(url, payload, token=None, raw_body=None):
    data = raw_body if raw_body is not None else json.dumps(payload).encode("utf-8")
    request = urllib.request.Request(url, data=data, method="PUT")
    request.add_header("Content-Type", "application/json")
    if token is not None:
        request.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, json.loads(exc.read().decode("utf-8"))
        finally:
            exc.close()


def http_get(url):
    with urllib.request.urlopen(url, timeout=10) as response:
        return response.status, json.loads(response.read().decode("utf-8"))


ECHO_ARGV = [
    sys.executable, "-c",
    "import sys; sys.stdout.write(sys.stdin.read())",
]


def make_config(ntfy_port, **overrides):
    config = {
        "listen_host": "127.0.0.1",
        "listen_port": 0,
        "webhook_token": "global-secret",
        "ntfy_base_url": "http://127.0.0.1:%d" % ntfy_port,
        "ntfy_topic": "test-topic",
        "ntfy_token": "",
        "chunk_delay_sec": 0,
        "bots": {
            "cola": {
                "display_name": "Cola",
                "token": "cola-secret",
                "mode": "command",
                "argv": ECHO_ARGV,
            },
            "betmen": {
                "display_name": "Betmen",
                "mode": "command",
                "argv": ECHO_ARGV,
            },
        },
    }
    config.update(overrides)
    return config


# ---------------------------------------------------------------------------
# format_for_watch
# ---------------------------------------------------------------------------

class FormatForWatchTest(unittest.TestCase):

    def test_strips_code_fences_but_keeps_content(self):
        text = "Here:\n```python\nprint('hi')\n```\nDone"
        out = bridge.format_for_watch(text)
        self.assertNotIn("```", out)
        self.assertIn("print('hi')", out)
        self.assertIn("Done", out)

    def test_cleans_headers_and_links(self):
        text = "# Title\nSee [the docs](https://example.com/docs) now"
        out = bridge.format_for_watch(text)
        self.assertNotIn("#", out)
        self.assertNotIn("https://example.com", out)
        self.assertIn("the docs", out)
        self.assertIn("Title", out)

    def test_removes_images_and_inline_markdown(self):
        text = "![logo](https://x/y.png) **bold** and `code` and ~~gone~~"
        out = bridge.format_for_watch(text)
        self.assertNotIn("![", out)
        self.assertNotIn("**", out)
        self.assertNotIn("`", out)
        self.assertNotIn("~~", out)
        self.assertIn("bold", out)
        self.assertIn("code", out)

    def test_collapses_duplicate_blank_lines(self):
        self.assertEqual("a\n\nb", bridge.format_for_watch("a\n\n\n\nb"))

    def test_short_text_passes_through(self):
        self.assertEqual("hello watch", bridge.format_for_watch("hello watch"))

    def test_truncates_cleanly_at_word_boundary(self):
        long_text = "word " * 500
        out = bridge.format_for_watch(long_text, max_chars=100)
        self.assertLessEqual(len(out), 100)
        self.assertTrue(out.endswith("…"))
        self.assertFalse(out[:-1].endswith("wor"))

    def test_never_exceeds_max_chars(self):
        long_text = "x" * 5000
        out = bridge.format_for_watch(long_text, max_chars=1200)
        self.assertLessEqual(len(out), 1200)

    def test_empty_input(self):
        self.assertEqual("", bridge.format_for_watch(""))
        self.assertEqual("", bridge.format_for_watch(None))


# ---------------------------------------------------------------------------
# format_for_watch: markdown table conversion
# ---------------------------------------------------------------------------

class FormatForWatchTableTest(unittest.TestCase):

    def test_two_column_table_becomes_bullet_lines(self):
        text = (
            "| Name | Status |\n"
            "|---|---|\n"
            "| Cola | OK |\n"
            "| Betmen | Down |"
        )
        out = bridge.format_for_watch(text)
        self.assertIn("• Name: Cola | Status: OK", out)
        self.assertIn("• Name: Betmen | Status: Down", out)
        self.assertNotIn("---", out)
        self.assertNotIn("| Name |", out)

    def test_three_column_table(self):
        text = "| A | B | C |\n|---|---|---|\n| 1 | 2 | 3 |"
        out = bridge.format_for_watch(text)
        self.assertIn("• A: 1 | B: 2 | C: 3", out)

    def test_alignment_colons_in_separator(self):
        text = "| Left | Center | Right |\n|:---|:---:|---:|\n| a | b | c |"
        out = bridge.format_for_watch(text)
        self.assertIn("• Left: a | Center: b | Right: c", out)
        self.assertNotIn(":---", out)

    def test_table_with_text_before_and_after(self):
        text = (
            "Before table\n\n"
            "| A | B |\n"
            "|---|---|\n"
            "| 1 | 2 |\n"
            "\n"
            "After table"
        )
        out = bridge.format_for_watch(text)
        self.assertIn("Before table", out)
        self.assertIn("After table", out)
        self.assertIn("• A: 1 | B: 2", out)

    def test_optional_outer_pipes_and_padded_cells(self):
        text = "A | B\n--- | ---\n  1  |  2  "
        out = bridge.format_for_watch(text)
        self.assertIn("• A: 1 | B: 2", out)

    def test_empty_cells_are_skipped(self):
        text = "| A | B | C |\n|---|---|---|\n| 1 |  | 3 |"
        out = bridge.format_for_watch(text)
        self.assertIn("• A: 1 | C: 3", out)
        self.assertNotIn("B:", out)

    def test_escaped_pipe_inside_cell(self):
        text = "| A | B |\n|---|---|\n| x \\| y | 2 |"
        out = bridge.format_for_watch(text)
        self.assertIn("• A: x | y | B: 2", out)

    def test_ragged_data_rows_are_normalized(self):
        text = "| A | B |\n|---|---|\n| 1 |\n| 2 | 3 | 4 |"
        out = bridge.format_for_watch(text)
        self.assertIn("• A: 1", out)
        self.assertIn("• A: 2 | B: 3", out)

    def test_header_and_separator_without_data_rows_is_left_alone(self):
        text = "| A | B |\n|---|---|"
        out = bridge.format_for_watch(text)
        self.assertIn("| A | B |", out)
        self.assertIn("|---|---|", out)

    def test_pipe_line_without_separator_is_not_a_table(self):
        text = "betmen|keyboard|orca-wear|ping"
        self.assertEqual(text, bridge.format_for_watch(text))


# ---------------------------------------------------------------------------
# format_for_watch: preserve_inline_markdown
# ---------------------------------------------------------------------------

class PreserveInlineMarkdownTest(unittest.TestCase):

    def test_default_strips_inline_markers(self):
        out = bridge.format_for_watch("**bold** __also__ *italic* _too_ `code` ~~gone~~")
        for marker in ("**", "__", "*", "_", "`", "~~"):
            self.assertNotIn(marker, out)
        for word in ("bold", "also", "italic", "too", "code", "gone"):
            self.assertIn(word, out)

    def test_preserve_keeps_supported_markers(self):
        out = bridge.format_for_watch(
            "**bold** *italic* `code`", preserve_inline_markdown=True
        )
        self.assertIn("**bold**", out)
        self.assertIn("*italic*", out)
        self.assertIn("`code`", out)

    def test_preserve_still_strips_unsupported_markers(self):
        out = bridge.format_for_watch(
            "__bold__ _italic_ ~~gone~~", preserve_inline_markdown=True
        )
        self.assertNotIn("__", out)
        self.assertNotIn("_", out)
        self.assertNotIn("~~", out)
        self.assertIn("bold", out)
        self.assertIn("italic", out)
        self.assertIn("gone", out)

    def test_preserve_still_cleans_block_elements(self):
        text = (
            "# Title\n"
            "![logo](https://x/y.png) and [docs](https://example.com)\n"
            "> quoted\n"
            "| A | B |\n"
            "|---|---|\n"
            "| **1** | `2` |"
        )
        out = bridge.format_for_watch(text, preserve_inline_markdown=True)
        self.assertNotIn("#", out)
        self.assertNotIn("![", out)
        self.assertNotIn("https://", out)
        self.assertNotIn(">", out)
        self.assertIn("Title", out)
        self.assertIn("logo", out)
        self.assertIn("docs", out)
        self.assertIn("quoted", out)
        self.assertIn("• A: **1** | B: `2`", out)

    def test_default_strips_markers_inside_table_cells(self):
        text = "| A | B |\n|---|---|\n| **1** | `2` |"
        out = bridge.format_for_watch(text)
        self.assertIn("• A: 1 | B: 2", out)


# ---------------------------------------------------------------------------
# split_for_watch
# ---------------------------------------------------------------------------

class SplitForWatchTest(unittest.TestCase):

    def test_short_text_returns_single_chunk_without_prefix(self):
        self.assertEqual(["hello watch"], bridge.split_for_watch("hello watch"))

    def test_empty_input_returns_single_empty_chunk(self):
        self.assertEqual([""], bridge.split_for_watch(""))
        self.assertEqual([""], bridge.split_for_watch(None))

    def test_single_chunk_when_within_char_and_byte_limits(self):
        text = "😀" * 100  # 100 chars, 400 UTF-8 bytes: fits both limits
        self.assertEqual([text], bridge.split_for_watch(text))

    def test_multibyte_text_over_byte_limit_is_split(self):
        text = "😀" * 2000  # 2000 chars and 8000 UTF-8 bytes: over both limits
        chunks = bridge.split_for_watch(text, max_chars=1200, max_chunks=6)
        self.assertEqual(3, len(chunks))
        for index, chunk in enumerate(chunks):
            self.assertTrue(chunk.startswith("[%d/3]\n" % (index + 1)))
            self.assertLessEqual(len(chunk), 1200)
            self.assertLessEqual(len(chunk.encode("utf-8")), 3600)
        bodies = [chunk.split("\n", 1)[1] for chunk in chunks]
        self.assertEqual(2000, sum(body.count("😀") for body in bodies))

    def test_byte_limit_splits_even_when_chars_fit(self):
        text = "😀" * 1000  # 1000 chars <= 1200 but 4000 bytes > 3600
        chunks = bridge.split_for_watch(text, max_chars=1200, max_chunks=6)
        self.assertGreater(len(chunks), 1)
        for chunk in chunks:
            self.assertLessEqual(len(chunk), 1200)
            self.assertLessEqual(len(chunk.encode("utf-8")), 3600)

    def test_multi_paragraph_split_prefixed_and_within_limits(self):
        paragraph = ("word " * 300).strip()
        text = paragraph + "\n\n" + paragraph + "\n\n" + paragraph
        chunks = bridge.split_for_watch(text, max_chars=1200, max_chunks=6)
        self.assertEqual(6, len(chunks))
        bodies = []
        for index, chunk in enumerate(chunks):
            self.assertTrue(chunk.startswith("[%d/6]\n" % (index + 1)))
            self.assertLessEqual(len(chunk), 1200)
            self.assertLessEqual(len(chunk.encode("utf-8")), 3600)
            bodies.append(chunk.split("\n", 1)[1])
        # no word is cut: all 900 words survive the split
        self.assertEqual(900, sum(len(body.split()) for body in bodies))

    def test_paragraph_boundary_beats_line_and_word(self):
        text = "aaa\n\nbbb\nccc " + "ddd " * 200
        chunks = bridge.split_for_watch(text, max_chars=100, max_chunks=10)
        self.assertGreater(len(chunks), 1)
        self.assertEqual("aaa", chunks[0].split("\n", 1)[1])

    def test_line_boundary_beats_word(self):
        text = "aaa bbb\nccc ddd\n" + "eee " * 200
        chunks = bridge.split_for_watch(text, max_chars=100, max_chunks=10)
        self.assertGreater(len(chunks), 1)
        self.assertEqual("aaa bbb\nccc ddd", chunks[0].split("\n", 1)[1])

    def test_sentence_boundary_beats_word(self):
        text = "aaa. bbb " + "ccc " * 200
        chunks = bridge.split_for_watch(text, max_chars=100, max_chunks=10)
        self.assertGreater(len(chunks), 1)
        self.assertEqual("aaa.", chunks[0].split("\n", 1)[1])

    def test_word_boundary_never_cuts_a_word(self):
        text = "word " * 100
        chunks = bridge.split_for_watch(text, max_chars=100, max_chunks=10)
        self.assertGreater(len(chunks), 1)
        bodies = [chunk.split("\n", 1)[1] for chunk in chunks]
        for body in bodies:
            self.assertEqual({"word"}, set(body.split()))
        self.assertEqual(100, sum(len(body.split()) for body in bodies))

    def test_hard_split_when_single_token_exceeds_budget(self):
        text = "x" * 5000
        chunks = bridge.split_for_watch(text, max_chars=100, max_chunks=60)
        self.assertGreater(len(chunks), 1)
        for chunk in chunks:
            self.assertLessEqual(len(chunk), 100)
            self.assertLessEqual(len(chunk.encode("utf-8")), 3600)
        bodies = [chunk.split("\n", 1)[1] for chunk in chunks]
        self.assertEqual(5000, sum(len(body) for body in bodies))

    def test_max_chunks_cap_appends_continuation_notice(self):
        text = "word " * 2000
        chunks = bridge.split_for_watch(text, max_chars=1200, max_chunks=3)
        self.assertEqual(3, len(chunks))
        for index, chunk in enumerate(chunks):
            self.assertTrue(chunk.startswith("[%d/3]\n" % (index + 1)))
            self.assertLessEqual(len(chunk), 1200)
            self.assertLessEqual(len(chunk.encode("utf-8")), 3600)
        self.assertTrue(chunks[-1].endswith("… (lanjutan di Orca)"))
        self.assertNotIn("lanjutan", chunks[0])
        self.assertNotIn("lanjutan", chunks[1])

    def test_split_preserves_inline_markdown_when_requested(self):
        text = ("**bold** move " * 200).strip()
        chunks = bridge.split_for_watch(
            text, max_chars=200, max_chunks=10, preserve_inline_markdown=True
        )
        self.assertGreater(len(chunks), 1)
        joined = " ".join(chunk.split("\n", 1)[1] for chunk in chunks)
        self.assertIn("**bold**", joined)

    def test_split_strips_inline_markdown_by_default(self):
        text = ("**bold** move " * 200).strip()
        chunks = bridge.split_for_watch(text, max_chars=200, max_chunks=10)
        self.assertGreater(len(chunks), 1)
        joined = " ".join(chunk.split("\n", 1)[1] for chunk in chunks)
        self.assertNotIn("**", joined)
        self.assertIn("bold", joined)


# ---------------------------------------------------------------------------
# Auth helpers
# ---------------------------------------------------------------------------

class AuthHelperTest(unittest.TestCase):

    def test_extract_bearer_token(self):
        self.assertEqual("abc", bridge.extract_bearer_token("Bearer abc"))
        self.assertEqual("abc", bridge.extract_bearer_token("bearer   abc"))
        self.assertIsNone(bridge.extract_bearer_token("Basic abc"))
        self.assertIsNone(bridge.extract_bearer_token(""))
        self.assertIsNone(bridge.extract_bearer_token(None))

    def test_token_matches_constant_time_and_fail_closed(self):
        self.assertTrue(bridge.token_matches("secret", "secret"))
        self.assertFalse(bridge.token_matches("secret", "other"))
        self.assertFalse(bridge.token_matches("", "secret"))
        self.assertFalse(bridge.token_matches("secret", ""))
        self.assertFalse(bridge.token_matches(None, None))

    def test_per_bot_token_overrides_global(self):
        config = {"webhook_token": "global", "bots": {"cola": {"token": "per-bot"}}}
        self.assertEqual(
            "per-bot",
            bridge.expected_webhook_token(config, config["bots"]["cola"]),
        )
        self.assertEqual(
            "global",
            bridge.expected_webhook_token(config, {"mode": "command"}),
        )


# ---------------------------------------------------------------------------
# HTTP API: health, auth, validation
# ---------------------------------------------------------------------------

class BridgeHttpTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)
        cls.config = make_config(cls.ntfy_port)
        cls.server, cls.port = start_server(bridge.BridgeHandler, cls.config)
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def test_health_endpoint(self):
        status, body = http_get(self.base + "/health")
        self.assertEqual(200, status)
        self.assertEqual({"ok": True}, body)

    def test_webhook_without_token_returns_401(self):
        status, body = http_post(
            self.base + "/webhook",
            {"bot": "betmen", "via": "voice", "text": "hi"},
        )
        self.assertEqual(401, status)
        self.assertFalse(body["ok"])

    def test_webhook_with_wrong_token_returns_401(self):
        status, _ = http_post(
            self.base + "/webhook",
            {"bot": "betmen", "via": "voice", "text": "hi"},
            token="wrong",
        )
        self.assertEqual(401, status)

    def test_webhook_with_global_token_returns_202(self):
        status, body = http_post(
            self.base + "/webhook",
            {"bot": "betmen", "source": "orca-wear", "via": "voice", "text": "hi"},
            token="global-secret",
        )
        self.assertEqual(202, status)
        self.assertEqual({"ok": True, "queued": True}, body)

    def test_webhook_with_per_bot_token_returns_202(self):
        status, body = http_post(
            self.base + "/webhook",
            {"bot": "cola", "via": "keyboard", "text": "hi"},
            token="cola-secret",
        )
        self.assertEqual(202, status)
        self.assertTrue(body["queued"])

    def test_per_bot_token_does_not_work_for_other_bots(self):
        status, _ = http_post(
            self.base + "/webhook",
            {"bot": "betmen", "via": "voice", "text": "hi"},
            token="cola-secret",
        )
        self.assertEqual(401, status)

    def test_malformed_json_returns_400(self):
        status, body = http_post(
            self.base + "/webhook",
            None,
            token="global-secret",
            raw_body=b"{ not json",
        )
        self.assertEqual(400, status)
        self.assertFalse(body["ok"])

    def test_missing_required_fields_returns_400(self):
        status, _ = http_post(
            self.base + "/webhook",
            {"bot": "betmen"},
            token="global-secret",
        )
        self.assertEqual(400, status)
        status, _ = http_post(
            self.base + "/webhook",
            {"text": "hi"},
            token="global-secret",
        )
        self.assertEqual(400, status)

    def test_unknown_bot_returns_404(self):
        status, _ = http_post(
            self.base + "/webhook",
            {"bot": "ghost", "via": "voice", "text": "hi"},
            token="global-secret",
        )
        self.assertEqual(404, status)

    def test_unknown_path_returns_404(self):
        req = urllib.request.Request(self.base + "/nope", data=b"{}", method="POST")
        try:
            urllib.request.urlopen(req, timeout=10)
            self.fail("expected HTTPError")
        except urllib.error.HTTPError as exc:
            self.assertEqual(404, exc.code)


# ---------------------------------------------------------------------------
# Command runner end-to-end (webhook -> command -> ntfy publish)
# ---------------------------------------------------------------------------

class CommandRunnerEndToEndTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)
        cls.config = make_config(cls.ntfy_port)
        cls.server, cls.port = start_server(bridge.BridgeHandler, cls.config)
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def test_command_runner_posts_reply_to_ntfy(self):
        status, body = http_post(
            self.base + "/webhook",
            {
                "bot": "betmen",
                "source": "orca-wear",
                "via": "voice",
                "text": "Status deploy?",
            },
            token="global-secret",
        )
        self.assertEqual(202, status)
        self.assertTrue(body["queued"])

        self.assertTrue(
            MockNtfyHandler.event.wait(timeout=15),
            "timed out waiting for ntfy publish",
        )
        published = MockNtfyHandler.received[-1]
        self.assertEqual("/test-topic", published["path"])
        self.assertEqual("Betmen", published["title"])
        self.assertEqual("Status deploy?", published["body"])

    def test_command_runner_passes_env_and_stdin(self):
        script = (
            "import os, sys; "
            "sys.stdout.write('%s|%s|%s|%s' % ("
            "os.environ.get('ORCA_BOT_ID'), "
            "os.environ.get('ORCA_VIA'), "
            "os.environ.get('ORCA_SOURCE'), "
            "sys.stdin.read()))"
        )
        self.config["bots"]["betmen"]["argv"] = [sys.executable, "-c", script]
        try:
            status, _ = http_post(
                self.base + "/webhook",
                {"bot": "betmen", "source": "orca-wear", "via": "keyboard", "text": "ping"},
                token="global-secret",
            )
            self.assertEqual(202, status)
            self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
            published = MockNtfyHandler.received[-1]
            self.assertEqual("betmen|keyboard|orca-wear|ping", published["body"])
        finally:
            self.config["bots"]["betmen"]["argv"] = ECHO_ARGV

    def test_runner_error_publishes_error_notice(self):
        self.config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "import sys; sys.stderr.write('boom'); sys.exit(3)",
        ]
        try:
            status, _ = http_post(
                self.base + "/webhook",
                {"bot": "betmen", "via": "voice", "text": "ping"},
                token="global-secret",
            )
            self.assertEqual(202, status)
            self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
            published = MockNtfyHandler.received[-1]
            self.assertEqual("Betmen", published["title"])
            self.assertIn("Error:", published["body"])
            self.assertIn("exited 3", published["body"])
        finally:
            self.config["bots"]["betmen"]["argv"] = ECHO_ARGV

    def test_long_reply_is_formatted_for_watch(self):
        self.config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('## Header\\n' + 'word ' * 2000)",
        ]
        try:
            status, _ = http_post(
                self.base + "/webhook",
                {"bot": "betmen", "via": "voice", "text": "ping"},
                token="global-secret",
            )
            self.assertEqual(202, status)
            raw_reply = ("## Header\n" + "word " * 2000 + "\n").strip()
            expected = bridge.split_for_watch(raw_reply)
            self.assertGreater(len(expected), 1, "expected multi-bubble chunking")
            deadline = time.time() + 15
            while (
                len(MockNtfyHandler.received) < len(expected)
                and time.time() < deadline
            ):
                time.sleep(0.05)
            received = MockNtfyHandler.received
            self.assertEqual(len(expected), len(received))
            total = len(received)
            for index, message in enumerate(received):
                body = message["body"]
                self.assertEqual(expected[index], body)
                self.assertLessEqual(len(body), 1200)
                self.assertLessEqual(len(body.encode("utf-8")), 3600)
                self.assertNotIn("##", body)
                self.assertTrue(body.startswith("[%d/%d]\n" % (index + 1, total)))
        finally:
            self.config["bots"]["betmen"]["argv"] = ECHO_ARGV


# ---------------------------------------------------------------------------
# orca_agent mode
# ---------------------------------------------------------------------------

class OrcaAgentExtractionTest(unittest.TestCase):

    def test_extract_request_id_camel_case(self):
        out = json.dumps({"requestId": "req_123", "ok": True})
        self.assertEqual("req_123", bridge.extract_request_id(out))

    def test_extract_request_id_snake_case(self):
        out = json.dumps({"request_id": "req_456"})
        self.assertEqual("req_456", bridge.extract_request_id(out))

    def test_extract_request_id_nested(self):
        out = json.dumps({"request": {"id": "req_789"}})
        self.assertEqual("req_789", bridge.extract_request_id(out))

    def test_extract_request_id_ignores_rpc_envelope_id(self):
        out = json.dumps({
            "id": "rpc-envelope-uuid",
            "ok": True,
            "result": {"requestId": "real-send-request-id", "status": "accepted"},
        })
        self.assertEqual("real-send-request-id", bridge.extract_request_id(out))

    def test_extract_request_id_missing_raises(self):
        with self.assertRaises(RuntimeError):
            bridge.extract_request_id(json.dumps({"ok": True}))

    def test_extract_latest_assistant_reply(self):
        data = {
            "messages": [
                {"role": "user", "content": "hi"},
                {"role": "assistant", "content": "Hello!"},
            ]
        }
        self.assertEqual(
            "Hello!", bridge.extract_latest_assistant_reply(json.dumps(data))
        )

    def test_extract_orca_cli_result_entries_format(self):
        data = {
            "id": "req-1",
            "ok": True,
            "result": {
                "orcaSessionId": "sess-1",
                "kind": "chat",
                "entries": [
                    {"kind": "message", "role": "user", "text": "Status?"},
                    {"kind": "tool", "name": "execute", "state": "completed"},
                    {"kind": "message", "role": "assistant", "text": "Semua aman!"},
                    {"kind": "tool", "name": "write_file", "state": "completed"},
                ],
            },
        }
        self.assertEqual(
            "Semua aman!", bridge.extract_latest_assistant_reply(json.dumps(data))
        )

    def test_extract_home_chat_id_prefers_open_owner_home(self):
        data = {
            "id": "rpc-1",
            "ok": True,
            "result": {
                "bot": "Cola",
                "chats": [
                    {"id": "c-work", "title": "Work", "home": False, "closed": False},
                    {"id": "c-old-home", "title": "Home", "home": True, "homeOf": "owner", "closed": True},
                    {"id": "c-live-home", "title": "Home", "home": True, "homeOf": "owner", "closed": False},
                ],
            },
        }
        self.assertEqual("c-live-home", bridge.extract_home_chat_id(json.dumps(data)))

    def test_extract_home_chat_id_missing_raises(self):
        data = {"ok": True, "result": {"chats": [{"id": "c1", "home": False}]}}
        with self.assertRaises(RuntimeError):
            bridge.extract_home_chat_id(json.dumps(data))

    def test_extract_prefers_newest_assistant_message(self):
        data = {
            "messages": [
                {"role": "assistant", "content": "old reply"},
                {"role": "user", "content": "again"},
                {"role": "assistant", "content": "new reply"},
            ]
        }
        self.assertEqual(
            "new reply", bridge.extract_latest_assistant_reply(json.dumps(data))
        )

    def test_extract_supports_content_parts(self):
        data = {
            "messages": [
                {
                    "role": "assistant",
                    "content": [{"type": "text", "text": "part one "}, {"text": "part two"}],
                }
            ]
        }
        self.assertEqual(
            "part one part two",
            bridge.extract_latest_assistant_reply(json.dumps(data)),
        )

    def test_extract_unwraps_ok_result_envelope(self):
        data = {
            "ok": True,
            "result": {
                "messages": [
                    {"role": "user", "content": "hi"},
                    {"role": "assistant", "content": "enveloped reply"},
                ]
            },
        }
        self.assertEqual(
            "enveloped reply",
            bridge.extract_latest_assistant_reply(json.dumps(data)),
        )

    def test_extract_no_assistant_raises(self):
        data = {"messages": [{"role": "user", "content": "hi"}]}
        with self.assertRaises(RuntimeError):
            bridge.extract_latest_assistant_reply(json.dumps(data))


class OrcaAgentRunnerTest(unittest.TestCase):

    def test_runner_end_to_end_with_fake_orca_binary(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake_orca = os.path.join(tmp, "orca")
            script = (
                "#!/bin/sh\n"
                "if [ \"$2\" = \"send\" ]; then "
                "  echo '{\"requestId\":\"req_1\"}'; exit 0; fi\n"
                "if [ \"$2\" = \"wait\" ]; then "
                "  echo '{\"ok\":true}'; exit 0; fi\n"
                "if [ \"$2\" = \"read\" ]; then "
                "  echo '{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"},"
                "{\"role\":\"assistant\",\"content\":\"fake reply\"}]}'; exit 0; fi\n"
                "exit 1\n"
            )
            with open(fake_orca, "w", encoding="utf-8") as handle:
                handle.write(script)
            os.chmod(fake_orca, os.stat(fake_orca).st_mode | stat.S_IEXEC)

            bot_cfg = {
                "mode": "orca_agent",
                "session_id": "session-1",
                "orca_bin": fake_orca,
                "wait_timeout_sec": 5,
            }
            payload = {
                "bot": "cola",
                "source": "orca-wear",
                "via": "voice",
                "text": "hi",
            }
            reply = bridge.run_orca_agent_bot(bot_cfg, payload)
            self.assertEqual("fake reply", reply)

    def test_environment_flag_passed_to_send_wait_and_read(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake_orca = os.path.join(tmp, "orca")
            log_file = os.path.join(tmp, "argv.log")
            script = "\n".join([
                "#!/bin/sh",
                "echo \"$@\" >> " + shlex.quote(log_file),
                "if [ \"$2\" = \"send\" ]; then echo '{\"requestId\":\"req_1\"}'; exit 0; fi",
                "if [ \"$2\" = \"wait\" ]; then echo '{\"ok\":true}'; exit 0; fi",
                "if [ \"$2\" = \"read\" ]; then echo '{\"ok\":true,\"result\":{\"messages\":[{\"role\":\"assistant\",\"content\":\"env reply\"}]}}'; exit 0; fi",
                "exit 1",
                "",
            ])
            with open(fake_orca, "w", encoding="utf-8") as handle:
                handle.write(script)
            os.chmod(fake_orca, os.stat(fake_orca).st_mode | stat.S_IEXEC)

            bot_cfg = {
                "mode": "orca_agent",
                "session_id": "session-1",
                "orca_bin": fake_orca,
                "wait_timeout_sec": 5,
                "environment": "production",
            }
            payload = {"bot": "cola", "source": "orca-wear", "via": "voice", "text": "hi"}
            reply = bridge.run_orca_agent_bot(bot_cfg, payload)
            self.assertEqual("env reply", reply)

            with open(log_file, "r", encoding="utf-8") as handle:
                lines = [line for line in handle.read().splitlines() if line.strip()]
            self.assertEqual(3, len(lines))
            self.assertIn(" send ", " " + lines[0] + " ")
            self.assertIn(" wait ", " " + lines[1] + " ")
            self.assertIn(" read ", " " + lines[2] + " ")
            for line in lines:
                self.assertIn(
                    "--environment production", line,
                    "expected --environment on: %s" % line,
                )

    def test_runner_propagates_orca_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake_orca = os.path.join(tmp, "orca")
            with open(fake_orca, "w", encoding="utf-8") as handle:
                handle.write("#!/bin/sh\nexit 7\n")
            os.chmod(fake_orca, os.stat(fake_orca).st_mode | stat.S_IEXEC)

            bot_cfg = {
                "mode": "orca_agent",
                "session_id": "session-1",
                "orca_bin": fake_orca,
            }
            with self.assertRaises(RuntimeError):
                bridge.run_orca_agent_bot(bot_cfg, {"bot": "cola", "text": "hi"})

    def test_session_id_home_resolves_via_bot_chats(self):
        with tempfile.TemporaryDirectory() as tmp:
            log_path = os.path.join(tmp, "calls.log")
            fake_orca = os.path.join(tmp, "orca")
            script = (
                "#!%s\n"
                "import json, sys\n"
                "with open(%r, 'a', encoding='utf-8') as f:\n"
                "    f.write(' '.join(sys.argv[1:]) + '\\n')\n"
                "args = sys.argv[1:]\n"
                "if args[:2] == ['bot', 'chats']:\n"
                "    print(json.dumps({'ok': True, 'result': {'chats': [\n"
                "        {'id': 'work-1', 'home': False, 'closed': False},\n"
                "        {'id': 'home-99', 'home': True, 'homeOf': 'owner', 'closed': False},\n"
                "    ]}}))\n"
                "elif args[:2] == ['agent', 'send']:\n"
                "    print(json.dumps({'id': 'rpc-1', 'ok': True, 'result': {'requestId': 'req-home'}}))\n"
                "elif args[:2] == ['agent', 'wait']:\n"
                "    print(json.dumps({'ok': True}))\n"
                "elif args[:2] == ['agent', 'read']:\n"
                "    print(json.dumps({'ok': True, 'result': {'entries': [\n"
                "        {'kind': 'message', 'role': 'assistant', 'text': 'Halo dari Home!'}\n"
                "    ]}}))\n"
            ) % (sys.executable, log_path)
            with open(fake_orca, "w", encoding="utf-8") as handle:
                handle.write(script)
            os.chmod(fake_orca, os.stat(fake_orca).st_mode | stat.S_IEXEC)

            bot_cfg = {
                "display_name": "Cola",
                "mode": "orca_agent",
                "session_id": "home",
                "environment": "local",
                "orca_bin": fake_orca,
            }
            reply = bridge.run_orca_agent_bot(bot_cfg, {"bot": "cola", "text": "ping"})
            self.assertEqual("Halo dari Home!", reply)

            with open(log_path, "r", encoding="utf-8") as handle:
                lines = [line.strip() for line in handle if line.strip()]
            self.assertEqual(4, len(lines))
            self.assertIn("bot chats --bot Cola --json --environment local", lines[0])
            self.assertIn("agent send home-99 ping --json --environment local", lines[1])
            self.assertIn("agent wait req-home --timeout 120 --json --environment local", lines[2])
            self.assertIn("agent read home-99 --json --environment local", lines[3])


class MaxReplyCharsTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def _run_and_get_bodies(self, config):
        bridge.process_webhook(config, {
            "bot": "betmen",
            "source": "orca-wear",
            "via": "voice",
            "text": "hi",
        })
        self.assertTrue(MockNtfyHandler.received, "expected an ntfy publish")
        return [message["body"] for message in MockNtfyHandler.received]

    def _assert_within_limits(self, bodies, max_chars):
        for body in bodies:
            self.assertLessEqual(len(body), max_chars)
            self.assertLessEqual(len(body.encode("utf-8")), 3600)

    def test_global_max_reply_chars(self):
        config = make_config(self.ntfy_port, max_reply_chars=60)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        bodies = self._run_and_get_bodies(config)
        self._assert_within_limits(bodies, 60)

    def test_bot_level_max_reply_chars_overrides_global(self):
        config = make_config(self.ntfy_port, max_reply_chars=500)
        config["bots"]["betmen"]["max_reply_chars"] = 40
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        bodies = self._run_and_get_bodies(config)
        self._assert_within_limits(bodies, 40)

    def test_default_max_reply_chars_when_unconfigured(self):
        config = make_config(self.ntfy_port)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 2000)",
        ]
        bodies = self._run_and_get_bodies(config)
        self._assert_within_limits(bodies, bridge.DEFAULT_MAX_CHARS)


# ---------------------------------------------------------------------------
# Chunked publishing end-to-end (process_webhook -> mock ntfy)
# ---------------------------------------------------------------------------

class ChunkedPublishEndToEndTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def _payload(self):
        return {"bot": "betmen", "source": "orca-wear", "via": "voice", "text": "hi"}

    def test_long_reply_publishes_multiple_ordered_chunks(self):
        config = make_config(
            self.ntfy_port, max_reply_chars=200, max_reply_chunks=10
        )
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c",
            "print(('para one ' * 30).strip() + '\\n\\n' + ('para two ' * 30).strip())",
        ]
        bridge.process_webhook(config, self._payload())
        received = MockNtfyHandler.received
        self.assertGreater(len(received), 1)
        total = len(received)
        bodies = []
        for index, message in enumerate(received):
            self.assertEqual("/test-topic", message["path"])
            self.assertEqual("Betmen", message["title"])
            body = message["body"]
            self.assertTrue(body.startswith("[%d/%d]\n" % (index + 1, total)))
            self.assertLessEqual(len(body), 200)
            self.assertLessEqual(len(body.encode("utf-8")), 3600)
            bodies.append(body.split("\n", 1)[1])
        # ordering: every para-one chunk arrives before any para-two chunk
        first_two = next(i for i, body in enumerate(bodies) if "para two" in body)
        self.assertTrue(all("para one" in body for body in bodies[:first_two]))
        # no words lost across the chunk boundaries
        self.assertEqual(120, sum(len(body.split()) for body in bodies))

    def _run_with_mocked_bridge_sleep(self, config):
        """Patch only bridge.time.sleep so stdlib subprocess polling never hits the mock."""
        fake_time = mock.Mock(wraps=time)
        sleep_mock = mock.Mock()
        fake_time.sleep = sleep_mock
        with mock.patch.object(bridge, "time", fake_time):
            bridge.process_webhook(config, self._payload())
        return sleep_mock

    def test_chunk_delay_sec_pauses_between_chunks(self):
        config = make_config(
            self.ntfy_port, max_reply_chars=100, max_reply_chunks=10,
            chunk_delay_sec=0.5,
        )
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        sleep_mock = self._run_with_mocked_bridge_sleep(config)
        received = MockNtfyHandler.received
        self.assertGreater(len(received), 1)
        self.assertEqual(len(received) - 1, sleep_mock.call_count)
        for call in sleep_mock.call_args_list:
            self.assertEqual(0.5, call.args[0])

    def test_zero_chunk_delay_means_no_sleep(self):
        config = make_config(
            self.ntfy_port, max_reply_chars=100, max_reply_chunks=10,
            chunk_delay_sec=0,
        )
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        sleep_mock = self._run_with_mocked_bridge_sleep(config)
        self.assertGreater(len(MockNtfyHandler.received), 1)
        sleep_mock.assert_not_called()

    def test_default_chunk_delay_used_when_unconfigured(self):
        config = make_config(self.ntfy_port, max_reply_chars=100, max_reply_chunks=10)
        config.pop("chunk_delay_sec", None)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        sleep_mock = self._run_with_mocked_bridge_sleep(config)
        received = MockNtfyHandler.received
        self.assertGreater(len(received), 1)
        self.assertEqual(len(received) - 1, sleep_mock.call_count)
        for call in sleep_mock.call_args_list:
            self.assertEqual(0.35, call.args[0])

    def test_max_reply_chunks_config_caps_published_bubbles(self):
        config = make_config(self.ntfy_port, max_reply_chunks=2)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 2000)",
        ]
        bridge.process_webhook(config, self._payload())
        received = MockNtfyHandler.received
        self.assertEqual(2, len(received))
        self.assertTrue(received[0]["body"].startswith("[1/2]\n"))
        self.assertTrue(received[1]["body"].startswith("[2/2]\n"))
        self.assertTrue(received[1]["body"].endswith("… (lanjutan di Orca)"))

    def test_per_bot_max_reply_chunks_overrides_global(self):
        config = make_config(self.ntfy_port, max_reply_chunks=5)
        config["bots"]["betmen"]["max_reply_chunks"] = 2
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 2000)",
        ]
        bridge.process_webhook(config, self._payload())
        self.assertEqual(2, len(MockNtfyHandler.received))

    def test_preserve_inline_markdown_global_config(self):
        config = make_config(self.ntfy_port, preserve_inline_markdown=True)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('**bold** move')",
        ]
        bridge.process_webhook(config, self._payload())
        body = MockNtfyHandler.received[-1]["body"]
        self.assertIn("**bold**", body)

    def test_preserve_inline_markdown_per_bot_overrides_global(self):
        config = make_config(self.ntfy_port, preserve_inline_markdown=True)
        config["bots"]["betmen"]["preserve_inline_markdown"] = False
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('**bold** move')",
        ]
        bridge.process_webhook(config, self._payload())
        body = MockNtfyHandler.received[-1]["body"]
        self.assertNotIn("**", body)
        self.assertIn("bold", body)


# ---------------------------------------------------------------------------
# Audit hardening: bounded pre-auth reads and bounded worker concurrency
# ---------------------------------------------------------------------------

class HandlerReadTimeoutTest(unittest.TestCase):
    """A stalled pre-auth body read must not hold its handler thread forever."""

    def test_stalled_body_connection_is_closed_within_timeout(self):
        class FastTimeoutHandler(bridge.BridgeHandler):
            timeout = 1

        config = make_config(9)  # nothing listens on port 9; no request completes
        server, port = start_server(FastTimeoutHandler, config)
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=5)
            try:
                sock.sendall(
                    b"POST /webhook HTTP/1.1\r\nHost: localhost\r\n"
                    b"Content-Length: 1000000\r\n\r\nx"
                )
                sock.settimeout(10)
                started = time.monotonic()
                closed = False
                while time.monotonic() - started < 8:
                    try:
                        data = sock.recv(64)
                    except socket.timeout:
                        break
                    if data == b"":
                        closed = True
                        break
                self.assertTrue(closed, "server never closed the stalled connection")
                self.assertLess(time.monotonic() - started, 8)
            finally:
                sock.close()
        finally:
            server.shutdown()
            server.server_close()

    def test_well_behaved_request_still_succeeds(self):
        config = make_config(9)
        server, port = start_server(bridge.BridgeHandler, config)
        try:
            status, body = http_get("http://127.0.0.1:%d/health" % port)
            self.assertEqual(200, status)
            self.assertEqual({"ok": True}, body)
        finally:
            server.shutdown()
            server.server_close()


class WorkerConcurrencyTest(unittest.TestCase):
    """Authenticated webhooks must not spawn unbounded concurrent workers."""

    def test_max_concurrent_workers_defaults_and_validation(self):
        self.assertEqual(
            bridge.DEFAULT_MAX_CONCURRENT_WORKERS, bridge.max_concurrent_workers({})
        )
        self.assertEqual(7, bridge.max_concurrent_workers({"max_concurrent_workers": 7}))
        self.assertEqual(
            bridge.DEFAULT_MAX_CONCURRENT_WORKERS,
            bridge.max_concurrent_workers({"max_concurrent_workers": "abc"}),
        )
        self.assertEqual(1, bridge.max_concurrent_workers({"max_concurrent_workers": 0}))
        self.assertEqual(1, bridge.max_concurrent_workers({"max_concurrent_workers": -3}))

    def test_slot_released_when_202_write_fails(self):
        """A client that vanishes before the 202 is written must not leak a slot."""

        class FailFirst202Handler(bridge.BridgeHandler):
            failed = False

            def _send_json(self, status, obj):
                if status == 202 and not FailFirst202Handler.failed:
                    FailFirst202Handler.failed = True
                    raise ConnectionResetError("simulated client disconnect")
                super()._send_json(status, obj)

        MockNtfyHandler.reset()
        ntfy_server, ntfy_port = start_server(MockNtfyHandler)
        config = make_config(
            ntfy_port,
            max_concurrent_workers=1,
            bots={
                "cola": {
                    "display_name": "Cola",
                    "token": "cola-secret",
                    "mode": "command",
                    "argv": [sys.executable, "-c", "pass"],
                }
            },
        )
        server, port = start_server(FailFirst202Handler, config)
        server.handle_error = lambda *args: None  # silence the expected traceback
        base = "http://127.0.0.1:%d" % port
        try:
            # First POST: slot acquired, 202 write "fails", connection drops.
            try:
                http_post(base + "/webhook", {"bot": "cola", "text": "one"}, token="cola-secret")
            except Exception:
                pass
            # Second POST: gets 202 only if the first slot was released.
            status2, _ = http_post(
                base + "/webhook", {"bot": "cola", "text": "two"}, token="cola-secret"
            )
            self.assertEqual(202, status2, "worker slot leaked when the 202 write failed")
        finally:
            server.shutdown()
            server.server_close()
            ntfy_server.shutdown()
            ntfy_server.server_close()

    def test_excess_workers_get_429_and_slot_is_released(self):
        MockNtfyHandler.reset()
        ntfy_server, ntfy_port = start_server(MockNtfyHandler)
        slow_argv = [sys.executable, "-c", "import time; time.sleep(1.5)"]
        config = make_config(
            ntfy_port,
            max_concurrent_workers=1,
            bots={
                "cola": {
                    "display_name": "Cola",
                    "token": "cola-secret",
                    "mode": "command",
                    "argv": slow_argv,
                }
            },
        )
        server, port = start_server(bridge.BridgeHandler, config)
        base = "http://127.0.0.1:%d" % port
        try:
            status1, _ = http_post(
                base + "/webhook", {"bot": "cola", "text": "one"}, token="cola-secret"
            )
            self.assertEqual(202, status1)
            status2, body2 = http_post(
                base + "/webhook", {"bot": "cola", "text": "two"}, token="cola-secret"
            )
            self.assertEqual(429, status2)
            self.assertFalse(body2["ok"])
            deadline = time.monotonic() + 15
            status3 = None
            while time.monotonic() < deadline:
                time.sleep(0.2)
                status3, _ = http_post(
                    base + "/webhook", {"bot": "cola", "text": "three"}, token="cola-secret"
                )
                if status3 == 202:
                    break
            self.assertEqual(202, status3, "worker slot was not released after completion")
        finally:
            server.shutdown()
            server.server_close()
            ntfy_server.shutdown()
            ntfy_server.server_close()


# ---------------------------------------------------------------------------
# Watch action cards: extract_watch_actions
# ---------------------------------------------------------------------------

class ExtractWatchActionsTest(unittest.TestCase):

    def test_fenced_json_block_is_extracted_and_stripped(self):
        text = (
            "Deploy selesai?\n"
            "```orca-actions\n"
            '[{"id": "allow", "label": "Setuju", "payload": "allow", "style": "primary"},'
            ' {"id": "deny", "label": "Tolak", "payload": "deny", "style": "danger"}]\n'
            "```"
        )
        cleaned, actions = bridge.extract_watch_actions(text)
        self.assertEqual("Deploy selesai?", cleaned.strip())
        self.assertNotIn("orca-actions", cleaned)
        self.assertNotIn("allow", cleaned)
        self.assertEqual(2, len(actions))
        self.assertEqual(
            {"id": "allow", "label": "Setuju", "payload": "allow", "style": "primary"},
            actions[0],
        )
        self.assertEqual("deny", actions[1]["id"])
        self.assertEqual("danger", actions[1]["style"])

    def test_compact_action_lines_with_explicit_fields(self):
        text = "OK?\n[action:Setuju|allow|primary]\n[action:Tolak|deny|danger]"
        cleaned, actions = bridge.extract_watch_actions(text)
        self.assertEqual("OK?", cleaned.strip())
        self.assertEqual(2, len(actions))
        self.assertEqual("allow", actions[0]["id"])
        self.assertEqual("allow", actions[0]["payload"])
        self.assertEqual("primary", actions[0]["style"])
        self.assertEqual("deny", actions[1]["id"])
        self.assertEqual("Tolak", actions[1]["label"])

    def test_compact_line_defaults_payload_to_label_and_style_to_default(self):
        cleaned, actions = bridge.extract_watch_actions("[action:Yes]")
        self.assertEqual("", cleaned.strip())
        self.assertEqual(1, len(actions))
        self.assertEqual("Yes", actions[0]["label"])
        self.assertEqual("Yes", actions[0]["payload"])
        self.assertEqual("default", actions[0]["style"])
        self.assertEqual("yes", actions[0]["id"])

    def test_malformed_json_fails_safe(self):
        text = "Halo\n```orca-actions\n{not valid json\n```"
        cleaned, actions = bridge.extract_watch_actions(text)
        self.assertEqual([], actions)
        self.assertIn("Halo", cleaned)
        self.assertNotIn("orca-actions", cleaned)
        self.assertNotIn("{not valid json", cleaned)

    def test_max_three_actions_cap(self):
        items = [{"label": "A%d" % i, "payload": "p%d" % i} for i in range(5)]
        text = "```orca-actions\n%s\n```" % json.dumps(items)
        cleaned, actions = bridge.extract_watch_actions(text)
        self.assertEqual(3, len(actions))
        self.assertEqual(["p0", "p1", "p2"], [a["id"] for a in actions])

    def test_style_normalization(self):
        text = (
            "```orca-actions\n"
            '[{"label": "A", "style": "PRIMARY"}, {"label": "B", "style": "weird"}]\n'
            "```"
        )
        _, actions = bridge.extract_watch_actions(text)
        self.assertEqual("primary", actions[0]["style"])
        self.assertEqual("default", actions[1]["style"])

    def test_both_formats_combined(self):
        text = (
            "[action:One|one|primary]\n"
            "middle\n"
            "```orca-actions\n[{\"label\": \"Two\", \"payload\": \"two\"}]\n```"
        )
        cleaned, actions = bridge.extract_watch_actions(text)
        self.assertEqual("middle", cleaned.strip())
        self.assertEqual(["one", "two"], [a["id"] for a in actions])

    def test_duplicate_derived_ids_get_unique_suffix(self):
        text = "[action:Go|go]\n[action:Go Again|go]\n[action:Go Third|go]"
        _, actions = bridge.extract_watch_actions(text)
        self.assertEqual(3, len(actions))
        self.assertEqual(["go", "go-2", "go-3"], [a["id"] for a in actions])

    def test_duplicate_explicit_ids_and_preexisting_suffix_never_collide(self):
        items = [
            {"id": "go-2", "label": "First", "payload": "one"},
            {"id": "go", "label": "Second", "payload": "two"},
            {"id": "go", "label": "Third", "payload": "three"},
        ]
        text = "```orca-actions\n%s\n```" % json.dumps(items)
        _, actions = bridge.extract_watch_actions(text)
        self.assertEqual(3, len(actions))
        self.assertEqual(["go-2", "go", "go-3"], [a["id"] for a in actions])

    def test_no_markers_returns_text_unchanged(self):
        text = "biasa saja\n[action not a marker] dan ```json biasa```"
        cleaned, actions = bridge.extract_watch_actions(text)
        self.assertEqual(text, cleaned)
        self.assertEqual([], actions)

    def test_none_input(self):
        self.assertEqual(("", []), bridge.extract_watch_actions(None))


# ---------------------------------------------------------------------------
# publish_to_ntfy: Actions / Tags / Priority headers
# ---------------------------------------------------------------------------

class PublishToNtfyHeadersTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()
        self.config = make_config(self.ntfy_port)

    def _last(self):
        self.assertTrue(MockNtfyHandler.received, "nothing published to ntfy")
        return MockNtfyHandler.received[-1]

    def test_backward_compatible_without_extras(self):
        bridge.publish_to_ntfy(self.config, "T", "hello")
        headers = self._last()["headers"]
        self.assertEqual("T", headers.get("Title"))
        self.assertEqual("hello", self._last()["body"])
        self.assertNotIn("Actions", headers)
        self.assertNotIn("Tags", headers)
        self.assertNotIn("Priority", headers)

    def test_actions_header_json_broadcast_format(self):
        actions = [
            {"id": "allow", "label": "Setuju", "payload": "allow", "style": "primary"},
            {"id": "deny", "label": "Tolak", "payload": "deny", "style": "danger"},
        ]
        bridge.publish_to_ntfy(self.config, "T", "m", actions=actions)
        header = self._last()["headers"].get("Actions")
        self.assertIsNotNone(header)
        header.encode("ascii")  # must be pure ASCII for HTTP/1.1 headers
        parsed = json.loads(header)
        self.assertEqual(
            [
                {
                    "action": "broadcast",
                    "label": "Setuju",
                    "extras": {
                        "action_id": "allow",
                        "payload": "allow",
                        "style": "primary",
                    },
                    "clear": True,
                },
                {
                    "action": "broadcast",
                    "label": "Tolak",
                    "extras": {
                        "action_id": "deny",
                        "payload": "deny",
                        "style": "danger",
                    },
                    "clear": True,
                },
            ],
            parsed,
        )

    def test_actions_header_capped_at_three(self):
        actions = [
            {"id": "a%d" % i, "label": "L%d" % i, "payload": "p"} for i in range(5)
        ]
        bridge.publish_to_ntfy(self.config, "T", "m", actions=actions)
        parsed = json.loads(self._last()["headers"].get("Actions"))
        self.assertEqual(3, len(parsed))
        self.assertEqual(["a0", "a1", "a2"], [a["extras"]["action_id"] for a in parsed])

    def test_action_values_preserve_quotes_punctuation_and_prevent_header_injection(self):
        actions = [
            {
                "id": "x,y=z\r\nEvil",
                "label": "Don't deploy \"prod\", now; ok=1\r\n",
                "payload": "p,q;=r's\"t",
            }
        ]
        bridge.publish_to_ntfy(self.config, "T", "m", actions=actions)
        header = self._last()["headers"].get("Actions")
        self.assertIsNotNone(header)
        header.encode("ascii")
        self.assertNotIn("\r", header)
        self.assertNotIn("\n", header)
        parsed = json.loads(header)
        self.assertEqual(1, len(parsed))
        self.assertEqual("Don't deploy \"prod\", now; ok=1", parsed[0]["label"])
        self.assertEqual("x,y=z\r\nEvil", parsed[0]["extras"]["action_id"])
        self.assertEqual("p,q;=r's\"t", parsed[0]["extras"]["payload"])

    def test_action_values_preserve_unicode_and_emoji_as_ascii_json(self):
        actions = [
            {"id": "ok", "label": "✅ Setuju", "payload": "deploy 🚀", "style": "primary"},
            {"id": "no", "label": "❌ Don't run", "payload": "batal — tunda", "style": "danger"},
        ]
        bridge.publish_to_ntfy(self.config, "T", "m", actions=actions)
        header = self._last()["headers"].get("Actions")
        self.assertIsNotNone(header)
        header.encode("ascii")  # pure ASCII escapes, never latin-1 '?' replacement
        self.assertNotIn("?", header)
        parsed = json.loads(header)
        self.assertEqual("✅ Setuju", parsed[0]["label"])
        self.assertEqual("deploy 🚀", parsed[0]["extras"]["payload"])
        self.assertEqual("❌ Don't run", parsed[1]["label"])
        self.assertEqual("batal — tunda", parsed[1]["extras"]["payload"])

    def test_format_actions_header_deduplicates_explicit_and_derived_ids(self):
        actions = [
            {"id": "run-2", "label": "First", "payload": "run"},
            {"id": "run", "label": "Second", "payload": "run"},
            {"label": "Third", "payload": "run"},
        ]
        parsed = json.loads(bridge.format_actions_header(actions))
        self.assertEqual(
            ["run-2", "run", "run-3"],
            [entry["extras"]["action_id"] for entry in parsed],
        )

    def test_tags_header(self):
        bridge.publish_to_ntfy(self.config, "T", "m", tags=["needs-attention", "urgent"])
        self.assertEqual("needs-attention, urgent", self._last()["headers"].get("Tags"))

    def test_tags_sanitized(self):
        bridge.publish_to_ntfy(self.config, "T", "m", tags=["a,b\r\nc"])
        header = self._last()["headers"].get("Tags")
        self.assertEqual("a b c", header)
        self.assertNotIn("\r", header)

    def test_priority_header_accepts_int_and_string(self):
        bridge.publish_to_ntfy(self.config, "T", "m", priority=3)
        self.assertEqual("3", self._last()["headers"].get("Priority"))
        bridge.publish_to_ntfy(self.config, "T", "m", priority="5")
        self.assertEqual("5", self._last()["headers"].get("Priority"))

    def test_priority_out_of_range_or_invalid_ignored(self):
        bridge.publish_to_ntfy(self.config, "T", "m", priority=9)
        self.assertNotIn("Priority", self._last()["headers"])
        bridge.publish_to_ntfy(self.config, "T", "m", priority="high")
        self.assertNotIn("Priority", self._last()["headers"])

    def test_empty_actions_and_tags_emit_no_headers(self):
        bridge.publish_to_ntfy(self.config, "T", "m", actions=[], tags=[])
        headers = self._last()["headers"]
        self.assertNotIn("Actions", headers)
        self.assertNotIn("Tags", headers)


# ---------------------------------------------------------------------------
# process_webhook: actions + needs-attention tag only on the last chunk
# ---------------------------------------------------------------------------

class ProcessWebhookActionsTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def _payload(self):
        return {"bot": "betmen", "source": "orca-wear", "via": "voice", "text": "hi"}

    def _set_reply(self, config, reply):
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print(" + json.dumps(reply) + ")"
        ]

    def test_actions_and_tag_only_on_last_chunk(self):
        actions = [
            {"id": "allow", "label": "Setuju", "payload": "allow", "style": "primary"},
            {"id": "deny", "label": "Tolak", "payload": "deny", "style": "danger"},
        ]
        reply = (
            ("word " * 60).strip()
            + "\n\n```orca-actions\n" + json.dumps(actions) + "\n```"
        )
        config = make_config(self.ntfy_port, max_reply_chars=100, max_reply_chunks=10)
        self._set_reply(config, reply)
        bridge.process_webhook(config, self._payload())
        received = MockNtfyHandler.received
        self.assertGreater(len(received), 1, "expected a multi-chunk reply")
        for index, message in enumerate(received):
            self.assertNotIn("orca-actions", message["body"])
            self.assertNotIn("[action:", message["body"])
            self.assertNotIn("Setuju", message["body"])
            if index < len(received) - 1:
                self.assertNotIn("Actions", message["headers"])
                self.assertNotIn("Tags", message["headers"])
            else:
                parsed_actions = json.loads(message["headers"].get("Actions"))
                self.assertEqual(2, len(parsed_actions))
                self.assertEqual("Setuju", parsed_actions[0]["label"])
                self.assertEqual("allow", parsed_actions[0]["extras"]["action_id"])
                self.assertEqual("deny", parsed_actions[1]["extras"]["action_id"])
                self.assertEqual("needs-attention", message["headers"].get("Tags"))

    def test_single_chunk_reply_carries_actions(self):
        reply = "Deploy OK?\n[action:Setuju|allow|primary]\n[action:Tolak|deny|danger]"
        config = make_config(self.ntfy_port)
        self._set_reply(config, reply)
        bridge.process_webhook(config, self._payload())
        received = MockNtfyHandler.received
        self.assertEqual(1, len(received))
        self.assertEqual("Deploy OK?", received[0]["body"])
        parsed_actions = json.loads(received[0]["headers"].get("Actions"))
        self.assertEqual(2, len(parsed_actions))
        self.assertEqual("broadcast", parsed_actions[0]["action"])
        self.assertEqual("allow", parsed_actions[0]["extras"]["action_id"])
        self.assertEqual("primary", parsed_actions[0]["extras"]["style"])
        self.assertEqual("danger", parsed_actions[1]["extras"]["style"])
        self.assertEqual("needs-attention", received[0]["headers"].get("Tags"))

    def test_reply_without_actions_has_no_action_headers(self):
        config = make_config(self.ntfy_port)
        self._set_reply(config, "plain reply")
        bridge.process_webhook(config, self._payload())
        headers = MockNtfyHandler.received[-1]["headers"]
        self.assertNotIn("Actions", headers)
        self.assertNotIn("Tags", headers)


# ---------------------------------------------------------------------------
# /webhook: actionId -> ORCA_ACTION_ID env for command bots
# ---------------------------------------------------------------------------

class WebhookActionIdTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)
        cls.config = make_config(cls.ntfy_port)
        cls.server, cls.port = start_server(bridge.BridgeHandler, cls.config)
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()
        self.config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c",
            "import os, sys; "
            "sys.stdout.write('[' + (os.environ.get('ORCA_ACTION_ID') or '') + ']')",
        ]

    def _post(self, extra):
        payload = {"bot": "betmen", "source": "orca-wear", "via": "voice", "text": "tap"}
        payload.update(extra)
        status, body = http_post(self.base + "/webhook", payload, token="global-secret")
        self.assertEqual(202, status)
        self.assertTrue(body["queued"])
        self.assertTrue(
            MockNtfyHandler.event.wait(timeout=15),
            "timed out waiting for ntfy publish",
        )
        return MockNtfyHandler.received[-1]["body"]

    def test_action_id_camel_case_forwarded_as_env(self):
        self.assertEqual("[allow-123]", self._post({"actionId": "allow-123"}))

    def test_action_id_snake_case_forwarded_as_env(self):
        self.assertEqual("[deny-9]", self._post({"action_id": "deny-9"}))

    def test_missing_action_id_yields_empty_env(self):
        self.assertEqual("[]", self._post({}))


# ---------------------------------------------------------------------------
# Phase 2: shared any-token auth for host-level endpoints
# ---------------------------------------------------------------------------

def http_get_auth(url, token=None):
    request = urllib.request.Request(url, method="GET")
    if token is not None:
        request.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            return exc.code, json.loads(exc.read().decode("utf-8"))
        finally:
            exc.close()


def write_fake_orca(tmpdir, body):
    path = os.path.join(tmpdir, "orca")
    with open(path, "w", encoding="utf-8") as handle:
        handle.write("#!%s\n%s\n" % (sys.executable, body))
    os.chmod(path, os.stat(path).st_mode | stat.S_IEXEC)
    return path


class AnyTokenAuthTest(unittest.TestCase):

    def _config(self):
        return {
            "webhook_token": "global",
            "bots": {
                "a": {"token": "ta"},
                "b": {"webhook_token": "tb"},
                "c": {"mode": "command"},
            },
        }

    def test_global_token_accepted(self):
        self.assertTrue(bridge.is_authorized_any_token(self._config(), "Bearer global"))

    def test_any_bot_token_accepted(self):
        config = self._config()
        self.assertTrue(bridge.is_authorized_any_token(config, "Bearer ta"))
        self.assertTrue(bridge.is_authorized_any_token(config, "Bearer tb"))

    def test_wrong_or_missing_token_rejected(self):
        config = self._config()
        self.assertFalse(bridge.is_authorized_any_token(config, "Bearer nope"))
        self.assertFalse(bridge.is_authorized_any_token(config, None))
        self.assertFalse(bridge.is_authorized_any_token(config, "Basic global"))
        self.assertFalse(bridge.is_authorized_any_token(config, "Bearer "))

    def test_fails_closed_when_no_tokens_configured(self):
        self.assertFalse(bridge.is_authorized_any_token({}, "Bearer x"))
        self.assertFalse(
            bridge.is_authorized_any_token({"bots": {"a": {}}}, "Bearer x")
        )

    def test_authorize_host_endpoint_per_bot_rule(self):
        config = self._config()
        self.assertTrue(bridge.authorize_host_endpoint(config, "Bearer ta", "a"))
        # host-level global token is also accepted for control-plane clients targeting a bot
        self.assertTrue(bridge.authorize_host_endpoint(config, "Bearer global", "a"))
        # sibling bot's token is still rejected when targeting bot "a"
        self.assertFalse(bridge.authorize_host_endpoint(config, "Bearer tb", "a"))
        self.assertFalse(bridge.authorize_host_endpoint(config, "Bearer nope", "a"))
        self.assertFalse(bridge.authorize_host_endpoint(config, None, "a"))
        # fail-closed when neither bot nor global token is configured
        self.assertFalse(
            bridge.authorize_host_endpoint({"bots": {"a": {}}}, "Bearer x", "a")
        )
        # unknown bot id falls back to any-token
        self.assertTrue(bridge.authorize_host_endpoint(config, "Bearer global", "zzz"))
        self.assertTrue(bridge.authorize_host_endpoint(config, "Bearer tb", "zzz"))
        self.assertFalse(bridge.authorize_host_endpoint(config, "Bearer nope", "zzz"))
        # no bot at all -> any-token
        self.assertTrue(bridge.authorize_host_endpoint(config, "Bearer ta"))
        self.assertFalse(bridge.authorize_host_endpoint(config, "Bearer nope"))


# ---------------------------------------------------------------------------
# Phase 2: POST /notify (proactive push)
# ---------------------------------------------------------------------------

class NotifyEndpointTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)
        cls.config = make_config(cls.ntfy_port, host_label="Test Host")
        cls.config["bots"]["small"] = {
            "display_name": "Small",
            "token": "small-secret",
            "mode": "command",
            "argv": ECHO_ARGV,
            "max_reply_chars": 100,
            "max_reply_chunks": 10,
            "preserve_inline_markdown": True,
        }
        cls.server, cls.port = start_server(bridge.BridgeHandler, cls.config)
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def _post(self, payload, token="global-secret", raw_body=None):
        return http_post(self.base + "/notify", payload, token=token, raw_body=raw_body)

    def test_requires_auth(self):
        status, body = http_post(self.base + "/notify", {"text": "hi"})
        self.assertEqual(401, status)
        self.assertFalse(body["ok"])
        status, _ = http_post(self.base + "/notify", {"text": "hi"}, token="wrong")
        self.assertEqual(401, status)

    def test_accepts_global_and_any_bot_token(self):
        status, body = self._post({"text": "hello"})
        self.assertEqual(200, status)
        self.assertEqual({"ok": True, "chunks": 1}, body)
        self.assertEqual("Orca", MockNtfyHandler.received[0]["title"])
        self.assertEqual("hello", MockNtfyHandler.received[0]["body"])
        status, _ = self._post({"text": "hi"}, token="cola-secret")
        self.assertEqual(200, status)

    def test_bot_field_uses_per_bot_token_and_title(self):
        status, body = self._post({"bot": "cola", "text": "hi"}, token="cola-secret")
        self.assertEqual(200, status)
        self.assertEqual("Cola", MockNtfyHandler.received[-1]["title"])
        # host-level global token is also accepted when targeting a configured bot
        status, _ = self._post({"bot": "cola", "text": "hi"}, token="global-secret")
        self.assertEqual(200, status)
        self.assertEqual("Cola", MockNtfyHandler.received[-1]["title"])
        # sibling bot's token is rejected when targeting "cola"
        status, _ = self._post({"bot": "cola", "text": "hi"}, token="small-secret")
        self.assertEqual(401, status)
        # bot without its own token falls back to the global token rule
        status, _ = self._post({"bot": "betmen", "text": "hi"}, token="global-secret")
        self.assertEqual(200, status)
        # unknown bot id -> any-token rule, default title
        status, _ = self._post({"bot": "ghost", "text": "hi"}, token="global-secret")
        self.assertEqual(200, status)
        self.assertEqual("Orca", MockNtfyHandler.received[-1]["title"])

    def test_title_override(self):
        status, _ = self._post({"text": "hi", "title": "CI"})
        self.assertEqual(200, status)
        self.assertEqual("CI", MockNtfyHandler.received[-1]["title"])

    def test_missing_or_blank_text_400(self):
        for payload in ({}, {"text": ""}, {"text": "   "}, {"text": 123}):
            status, body = self._post(payload)
            self.assertEqual(400, status, "payload=%r" % payload)
            self.assertFalse(body["ok"])
        status, _ = self._post(None, raw_body=b"{ not json")
        self.assertEqual(400, status)
        status, _ = self._post(None, raw_body=b"[1,2]")
        self.assertEqual(400, status)

    def test_process_notify_raises_value_error_on_blank_text(self):
        with self.assertRaises(ValueError):
            bridge.process_notify(self.config, {"text": "  "})
        with self.assertRaises(ValueError):
            bridge.process_notify(self.config, {})

    def test_long_text_is_chunked(self):
        status, body = self._post({"text": "word " * 400})
        self.assertEqual(200, status)
        self.assertGreater(body["chunks"], 1)
        self.assertEqual(body["chunks"], len(MockNtfyHandler.received))
        for index, message in enumerate(MockNtfyHandler.received):
            self.assertTrue(message["body"].startswith("[%d/%d]\n" % (index + 1, body["chunks"])))
            self.assertLessEqual(len(message["body"]), 1200)
            # no actions -> no action/tag headers on any chunk
            self.assertNotIn("Actions", message["headers"])
            self.assertNotIn("Tags", message["headers"])

    def test_per_bot_limits_and_preserve_markdown(self):
        status, body = self._post({"bot": "small", "text": "word " * 200}, token="small-secret")
        self.assertEqual(200, status)
        self.assertEqual(10, body["chunks"])
        self.assertEqual(10, len(MockNtfyHandler.received))
        for message in MockNtfyHandler.received:
            self.assertLessEqual(len(message["body"]), 100)
        self.assertTrue(
            MockNtfyHandler.received[-1]["body"].endswith("… (lanjutan di Orca)")
        )
        self._post({"bot": "small", "text": "**bold** text"}, token="small-secret")
        self.assertEqual("**bold** text", MockNtfyHandler.received[-1]["body"])

    def test_actions_merged_capped_and_tagged(self):
        status, body = self._post({
            "text": "Deploy?\n[action:Setuju|allow|primary]",
            "actions": [
                {"id": "a2", "label": "Buka", "payload": "open"},
                {"id": "a3", "label": "Nope", "payload": "no"},
                {"id": "a4", "label": "Extra", "payload": "x"},  # capped out
                {"label": ""},  # unusable, dropped
            ],
            "tags": ["deploy"],
            "priority": 5,
        })
        self.assertEqual(200, status)
        self.assertEqual(1, body["chunks"])
        message = MockNtfyHandler.received[-1]
        self.assertEqual("Deploy?", message["body"])
        parsed = json.loads(message["headers"]["Actions"])
        self.assertEqual(3, len(parsed))
        self.assertEqual("allow", parsed[0]["extras"]["action_id"])
        self.assertEqual("Setuju", parsed[0]["label"])
        self.assertEqual("primary", parsed[0]["extras"]["style"])
        self.assertEqual("a2", parsed[1]["extras"]["action_id"])
        self.assertEqual("a3", parsed[2]["extras"]["action_id"])
        self.assertIn("deploy", message["headers"]["Tags"])
        self.assertIn("needs-attention", message["headers"]["Tags"])
        self.assertEqual("5", message["headers"]["Priority"])

    def test_needs_attention_not_duplicated(self):
        self._post({
            "text": "x",
            "actions": [{"label": "Go", "payload": "go"}],
            "tags": ["Needs-Attention"],
        })
        self.assertEqual("Needs-Attention", MockNtfyHandler.received[-1]["headers"]["Tags"])

    def test_priority_and_tags_only_on_last_chunk(self):
        status, body = self._post({
            "bot": "small",
            "text": ("word " * 60).strip() + "\n[action:Setuju|allow|primary]",
            "priority": 4,
        }, token="small-secret")
        self.assertEqual(200, status)
        self.assertGreater(len(MockNtfyHandler.received), 1)
        for index, message in enumerate(MockNtfyHandler.received):
            if index < len(MockNtfyHandler.received) - 1:
                self.assertNotIn("Actions", message["headers"])
                self.assertNotIn("Tags", message["headers"])
                self.assertNotIn("Priority", message["headers"])
            else:
                self.assertEqual(1, len(json.loads(message["headers"]["Actions"])))
                self.assertEqual("needs-attention", message["headers"]["Tags"])
                self.assertEqual("4", message["headers"]["Priority"])

    def test_invalid_priority_ignored(self):
        self._post({"text": "hi", "priority": 9})
        self.assertNotIn("Priority", MockNtfyHandler.received[-1]["headers"])
        self._post({"text": "hi", "priority": "high"})
        self.assertNotIn("Priority", MockNtfyHandler.received[-1]["headers"])

    def test_no_actions_means_no_action_headers(self):
        self._post({"text": "plain", "tags": ["info"]})
        headers = MockNtfyHandler.received[-1]["headers"]
        self.assertNotIn("Actions", headers)
        self.assertNotIn("needs-attention", headers.get("Tags", ""))
        self.assertEqual("info", headers.get("Tags"))

    def test_502_when_ntfy_unreachable(self):
        sock = socket.socket()
        sock.bind(("127.0.0.1", 0))
        dead_port = sock.getsockname()[1]
        sock.close()
        server, port = start_server(bridge.BridgeHandler, make_config(dead_port))
        try:
            status, body = http_post(
                "http://127.0.0.1:%d/notify" % port, {"text": "hi"}, token="global-secret"
            )
            self.assertEqual(502, status)
            self.assertFalse(body["ok"])
            self.assertIn("error", body)
        finally:
            server.shutdown()
            server.server_close()


# ---------------------------------------------------------------------------
# Phase 2: GET /status — collect_orca_status normalization & degradation
# ---------------------------------------------------------------------------

class OrcaStatusCollectTest(unittest.TestCase):

    def _config(self, **overrides):
        config = {"orca_bin": "orca", "host_label": "PC-Rumah"}
        config.update(overrides)
        return config

    def test_normalizes_sorts_and_trims(self):
        agents = [
            {"id": "a1", "name": "Alpha", "repo": "r1", "workspace": "/w1",
             "state": "idle", "summary": "old", "updatedAt": 1000},
            {"id": "a2", "name": "Beta", "state": "working",
             "summary": "wip", "updatedAt": 500},
            {"id": "a3", "name": "Gamma", "state": "error",
             "summary": "boom " + "x" * 100, "updatedAt": 900},
            {"id": "a4", "name": "Delta", "state": "waiting", "updatedAt": 800},
            {"id": "a5", "name": "Eps", "state": "working", "updatedAt": 700},
        ]

        def fake_run_orca(argv, timeout=None):
            args = argv[1:]
            if args[:2] == ["agent", "list"]:
                return json.dumps({"ok": True, "result": {"agents": agents}})
            if args[:2] == ["automations", "list"]:
                return json.dumps({"result": {"automations": [
                    {"id": "n1", "name": "Nightly", "schedule": "0 3 * * *",
                     "enabled": True, "lastStatus": "ok"},
                    {"id": "n2", "name": "Hourly", "cron": "@hourly",
                     "active": False, "lastRun": "fail"},
                ]}})
            if args[:2] == ["orchestration", "gate-list"]:
                return json.dumps({"result": {"gates": [
                    {"id": "g1", "title": "Deploy?", "runId": "r1", "state": "pending"},
                    {"id": "g2", "title": "Old", "state": "resolved"},
                    {"id": "g3", "title": "NoState"},
                ]}})
            raise AssertionError("unexpected argv %r" % argv)

        with mock.patch.object(bridge, "_run_orca", side_effect=fake_run_orca):
            status = bridge.collect_orca_status(self._config())
        self.assertTrue(status["ok"])
        self.assertEqual("PC-Rumah", status["host"])
        self.assertIsInstance(status["updatedAtMs"], int)
        self.assertLess(abs(status["updatedAtMs"] - time.time() * 1000), 60000)
        # working first (newest first within a rank), then waiting, error, others
        self.assertEqual(
            ["a5", "a2", "a4", "a3", "a1"], [a["id"] for a in status["agents"]]
        )
        a3 = status["agents"][3]
        self.assertEqual("error", a3["state"])
        self.assertLessEqual(len(a3["summary"]), 80)
        self.assertTrue(a3["summary"].endswith("…"))
        self.assertEqual("r1", status["agents"][4]["repo"])
        self.assertEqual("/w1", status["agents"][4]["workspace"])
        self.assertEqual(["n1", "n2"], [a["id"] for a in status["automations"]])
        self.assertEqual("0 3 * * *", status["automations"][0]["schedule"])
        self.assertTrue(status["automations"][0]["enabled"])
        self.assertEqual("@hourly", status["automations"][1]["schedule"])
        self.assertFalse(status["automations"][1]["enabled"])
        self.assertEqual("fail", status["automations"][1]["lastStatus"])
        self.assertEqual(["g1", "g3"], [g["id"] for g in status["pendingGates"]])
        self.assertEqual("Deploy?", status["pendingGates"][0]["title"])
        self.assertEqual("r1", status["pendingGates"][0]["runId"])

    def test_automations_items_fallback_and_cap(self):
        items = [{"id": "a%02d" % i, "name": "A%d" % i} for i in range(15)]

        def fake_run_orca(argv, timeout=None):
            if argv[1:3] == ["automations", "list"]:
                return json.dumps({"result": {"items": items}})
            return json.dumps({"result": {}})

        with mock.patch.object(bridge, "_run_orca", side_effect=fake_run_orca):
            status = bridge.collect_orca_status(self._config())
        self.assertEqual(12, len(status["automations"]))
        self.assertTrue(all(a["enabled"] for a in status["automations"]))

    def test_agents_capped_at_12_newest_first(self):
        agents = [
            {"id": "a%02d" % i, "state": "idle", "updatedAt": i} for i in range(15)
        ]

        def fake_run_orca(argv, timeout=None):
            if argv[1:3] == ["agent", "list"]:
                return json.dumps({"result": {"agents": agents}})
            return json.dumps({"result": {}})

        with mock.patch.object(bridge, "_run_orca", side_effect=fake_run_orca):
            status = bridge.collect_orca_status(self._config())
        self.assertEqual(12, len(status["agents"]))
        self.assertEqual(
            ["a%02d" % i for i in range(14, 2, -1)], [a["id"] for a in status["agents"]]
        )

    def test_gates_capped_at_10(self):
        gates = [{"id": "g%02d" % i, "state": "pending"} for i in range(12)]

        def fake_run_orca(argv, timeout=None):
            if argv[1:3] == ["orchestration", "gate-list"]:
                return json.dumps({"result": {"gates": gates}})
            return json.dumps({"result": {}})

        with mock.patch.object(bridge, "_run_orca", side_effect=fake_run_orca):
            status = bridge.collect_orca_status(self._config())
        self.assertEqual(10, len(status["pendingGates"]))

    def test_graceful_degradation_when_orca_missing(self):
        status = bridge.collect_orca_status({"orca_bin": "/nonexistent-orca-bin-xyz"})
        self.assertTrue(status["ok"])
        self.assertEqual([], status["agents"])
        self.assertEqual([], status["automations"])
        self.assertEqual([], status["pendingGates"])
        self.assertEqual("Orca Host", status["host"])

    def test_graceful_degradation_on_cli_failure(self):
        with mock.patch.object(bridge, "_run_orca", side_effect=RuntimeError("boom")):
            status = bridge.collect_orca_status(self._config())
        self.assertEqual([], status["agents"])
        self.assertEqual([], status["automations"])
        self.assertEqual([], status["pendingGates"])

    def test_environment_flag_forwarded_to_every_call(self):
        seen = []

        def fake_run_orca(argv, timeout=None):
            seen.append(argv[1:])
            return json.dumps({"result": {}})

        with mock.patch.object(bridge, "_run_orca", side_effect=fake_run_orca):
            bridge.collect_orca_status(self._config(environment="prod"))
        self.assertEqual(3, len(seen))
        for args in seen:
            self.assertEqual(["--environment", "prod"], args[-2:])

    def test_fake_binary_end_to_end_argv(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = os.path.join(tmp, "calls.log")
            fake = write_fake_orca(tmp, "\n".join([
                "import json, sys",
                "with open(%r, 'a', encoding='utf-8') as f:" % log,
                "    f.write(' '.join(sys.argv[1:]) + '\\n')",
                "args = sys.argv[1:]",
                "if args[:2] == ['agent', 'list']:",
                "    print(json.dumps({'ok': True, 'result': {'agents': ["
                "{'id': 'a', 'name': 'A', 'state': 'working', 'updatedAt': 1}]}}))",
                "elif args[:2] == ['automations', 'list']:",
                "    print(json.dumps({'result': {'items': [{'id': 'x'}]}}))",
                "elif args[:2] == ['orchestration', 'gate-list']:",
                "    print(json.dumps({'result': {'gates': [{'id': 'g', 'state': 'pending'}]}}))",
                "else:",
                "    sys.exit(3)",
            ]))
            status = bridge.collect_orca_status({"orca_bin": fake, "host_label": "H"})
            with open(log, "r", encoding="utf-8") as handle:
                lines = [line.strip() for line in handle if line.strip()]
            self.assertEqual(3, len(lines))
            self.assertIn("agent list --json", lines)
            self.assertIn("automations list --json", lines)
            self.assertIn("orchestration gate-list --json", lines)
            self.assertEqual(1, len(status["agents"]))
            self.assertEqual("working", status["agents"][0]["state"])
            self.assertEqual(["x"], [a["id"] for a in status["automations"]])
            self.assertEqual(["g"], [g["id"] for g in status["pendingGates"]])


class StatusAndClientConfigEndpointTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)
        cls.config = make_config(cls.ntfy_port, host_label="Test Host")
        cls.server, cls.port = start_server(bridge.BridgeHandler, cls.config)
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def test_status_requires_auth(self):
        status, body = http_get_auth(self.base + "/status")
        self.assertEqual(401, status)
        self.assertFalse(body["ok"])
        status, _ = http_get_auth(self.base + "/status", token="wrong")
        self.assertEqual(401, status)

    def test_status_accepts_global_and_any_bot_token(self):
        sentinel = {"ok": True, "host": "Test Host", "updatedAtMs": 1,
                    "agents": [], "automations": [], "pendingGates": []}
        with mock.patch.object(bridge, "collect_orca_status", return_value=sentinel):
            status, body = http_get_auth(self.base + "/status", token="global-secret")
            self.assertEqual(200, status)
            self.assertEqual(sentinel, body)
            status, _ = http_get_auth(self.base + "/status", token="cola-secret")
            self.assertEqual(200, status)

    def test_status_bot_query_param_uses_per_bot_token(self):
        sentinel = {"ok": True, "host": "H", "updatedAtMs": 1,
                    "agents": [], "automations": [], "pendingGates": []}
        self.config["bots"]["sibling"] = {
            "display_name": "Sibling",
            "token": "sibling-secret",
            "mode": "command",
            "argv": ECHO_ARGV,
        }
        try:
            with mock.patch.object(bridge, "collect_orca_status", return_value=sentinel):
                status, _ = http_get_auth(self.base + "/status?bot=cola", token="cola-secret")
                self.assertEqual(200, status)
                # host-level global token is also accepted when targeting a configured bot
                status, _ = http_get_auth(self.base + "/status?bot=cola", token="global-secret")
                self.assertEqual(200, status)
                # sibling bot token is rejected (including with whitespace around bot query param)
                status, _ = http_get_auth(self.base + "/status?bot=cola", token="sibling-secret")
                self.assertEqual(401, status)
                status, _ = http_get_auth(self.base + "/status?bot=%20cola%20", token="sibling-secret")
                self.assertEqual(401, status)
                status, _ = http_get_auth(self.base + "/status?bot=%20cola%20", token="cola-secret")
                self.assertEqual(200, status)
        finally:
            self.config["bots"].pop("sibling", None)

    def test_client_config_requires_auth(self):
        status, body = http_get_auth(self.base + "/client-config")
        self.assertEqual(401, status)
        self.assertFalse(body["ok"])
        status, _ = http_get_auth(self.base + "/client-config", token="wrong")
        self.assertEqual(401, status)

    def test_client_config_shape(self):
        status, body = http_get_auth(self.base + "/client-config", token="global-secret")
        self.assertEqual(200, status)
        self.assertTrue(body["ok"])
        cfg = body["config"]
        self.assertEqual("http://127.0.0.1:%d" % self.ntfy_port, cfg["ntfyBaseUrl"])
        self.assertEqual("test-topic", cfg["ntfyTopic"])
        self.assertEqual("", cfg["ntfyToken"])
        self.assertEqual({"cola", "betmen"}, {b["id"] for b in cfg["bots"]})
        # a bot token also authorizes /client-config
        status, _ = http_get_auth(self.base + "/client-config", token="cola-secret")
        self.assertEqual(200, status)

    def test_unknown_get_path_404(self):
        status, body = http_get_auth(self.base + "/nope", token="global-secret")
        self.assertEqual(404, status)
        self.assertFalse(body["ok"])


# ---------------------------------------------------------------------------
# Phase 2: build_client_config — OTA payload, secret hygiene
# ---------------------------------------------------------------------------

class ClientConfigBuildTest(unittest.TestCase):

    def _config(self):
        return {
            "webhook_token": "global-secret",
            "ntfy_base_url": "https://ntfy.example.com",
            "ntfy_topic": "topic-x",
            "ntfy_token": "WRITE-ONLY-NTFY-SECRET",
            "host_label": "PC-Rumah",
            "bots": {
                "cola": {
                    "display_name": "Cola",
                    "token": "cola-secret",
                    "mode": "command",
                    "argv": ["/bin/echo", "hi"],
                    "command": "echo hi",
                    "orca_bin": "/usr/bin/orca",
                    "accent_hex": "#AABBCC",
                    "host": "Local",
                    "public_webhook_url": "https://bridge.example.com/webhook",
                    "quick_replies": ["Hi", "Status?"],
                },
                "betmen": {"display_name": "Betmen", "mode": "command", "command": "echo hi"},
            },
        }

    def test_never_leaks_bridge_ntfy_token(self):
        payload = bridge.build_client_config(self._config())
        self.assertEqual("", payload["ntfyToken"])
        dumped = json.dumps(payload)
        self.assertNotIn("WRITE-ONLY-NTFY-SECRET", dumped)

    def test_bots_derived_and_mapped(self):
        payload = bridge.build_client_config(self._config())
        self.assertEqual("https://ntfy.example.com", payload["ntfyBaseUrl"])
        self.assertEqual("topic-x", payload["ntfyTopic"])
        bots = {b["id"]: b for b in payload["bots"]}
        self.assertEqual({"cola", "betmen"}, set(bots))
        cola = bots["cola"]
        self.assertEqual("Cola", cola["name"])
        self.assertEqual("Local", cola["host"])
        self.assertEqual("#AABBCC", cola["accentHex"])
        self.assertEqual("https://bridge.example.com/webhook", cola["webhookUrl"])
        self.assertEqual("", cola["webhookToken"])  # never leaks sibling/server tokens
        self.assertEqual(["Hi", "Status?"], cola["quickReplies"])
        betmen = bots["betmen"]
        self.assertEqual("PC-Rumah", betmen["host"])  # host_label fallback
        self.assertEqual("", betmen["webhookToken"])  # watch keeps its own token on merge
        self.assertEqual("", betmen["webhookUrl"])
        self.assertEqual("", betmen["accentHex"])
        self.assertNotIn("quickReplies", betmen)
        # server-only fields and server tokens never leave the host when auto-derived
        allowed = {"id", "name", "host", "accentHex", "webhookUrl", "webhookToken", "quickReplies"}
        for bot in payload["bots"]:
            self.assertLessEqual(set(bot), allowed)
        dumped = json.dumps(payload)
        self.assertNotIn("cola-secret", dumped)
        self.assertNotIn("global-secret", dumped)
        self.assertNotIn("/bin/echo", dumped)
        self.assertNotIn("/usr/bin/orca", dumped)

    def test_client_ntfy_token_top_level(self):
        config = self._config()
        config["client_ntfy_token"] = "RO-TOKEN"
        payload = bridge.build_client_config(config)
        self.assertEqual("RO-TOKEN", payload["ntfyToken"])

    def test_client_config_overrides(self):
        config = self._config()
        config["client_config"] = {
            "ntfy_token": "EXPLICIT-RO",
            "ntfy_base_url": "https://other.example.com",
            "ntfy_topic": "other-topic",
            "bots": [
                {"id": "x", "name": "X", "host": "H", "accentHex": "#fff",
                 "webhookUrl": "https://w", "webhookToken": "wt", "quickReplies": ["q"]},
                {"id": "y", "display_name": "Y", "accent_hex": "#123",
                 "webhook_url": "u2", "token": "t2", "quick_replies": ["a"]},
            ],
        }
        payload = bridge.build_client_config(config)
        self.assertEqual("EXPLICIT-RO", payload["ntfyToken"])
        self.assertEqual("https://other.example.com", payload["ntfyBaseUrl"])
        self.assertEqual("other-topic", payload["ntfyTopic"])
        bots = {b["id"]: b for b in payload["bots"]}
        self.assertEqual({"x", "y"}, set(bots))
        self.assertEqual("X", bots["x"]["name"])
        self.assertEqual(["q"], bots["x"]["quickReplies"])
        self.assertEqual("Y", bots["y"]["name"])
        self.assertEqual("#123", bots["y"]["accentHex"])
        self.assertEqual("u2", bots["y"]["webhookUrl"])
        self.assertEqual("t2", bots["y"]["webhookToken"])
        self.assertEqual(["a"], bots["y"]["quickReplies"])
        self.assertNotIn("WRITE-ONLY-NTFY-SECRET", json.dumps(payload))

    def test_client_config_ntfy_token_precedence_over_top_level(self):
        config = self._config()
        config["client_ntfy_token"] = "TOP-RO"
        config["client_config"] = {"ntfy_token": "NESTED-RO"}
        payload = bridge.build_client_config(config)
        self.assertEqual("NESTED-RO", payload["ntfyToken"])

    def test_client_config_empty_nested_ntfy_token_falls_back_to_top_level(self):
        config = self._config()
        config["client_ntfy_token"] = "TOP-RO"
        config["client_config"] = {"ntfy_token": ""}
        payload = bridge.build_client_config(config)
        self.assertEqual("TOP-RO", payload["ntfyToken"])

    def test_filter_client_config_for_auth_scopes_explicit_bot_tokens(self):
        config = self._config()
        config["client_config"] = {
            "bots": [
                {"id": "cola", "name": "Cola", "webhookToken": "cola-secret"},
                {"id": "betmen", "name": "Betmen", "webhookToken": "betmen-secret"},
            ]
        }
        full = bridge.build_client_config(config)
        # Global token receives all configured tokens.
        for_global = bridge.filter_client_config_for_auth(config, full, "Bearer global-secret")
        self.assertEqual(
            {"cola": "cola-secret", "betmen": "betmen-secret"},
            {b["id"]: b["webhookToken"] for b in for_global["bots"]},
        )
        # Per-bot token receives only its own matching token; sibling is blanked.
        for_cola = bridge.filter_client_config_for_auth(config, full, "Bearer cola-secret")
        self.assertEqual(
            {"cola": "cola-secret", "betmen": ""},
            {b["id"]: b["webhookToken"] for b in for_cola["bots"]},
        )

    def test_client_config_http_scopes_explicit_bot_tokens(self):
        config = make_config(0)
        config["client_config"] = {
            "bots": [
                {"id": "cola", "name": "Cola", "webhookToken": "cola-secret"},
                {"id": "betmen", "name": "Betmen", "webhookToken": "betmen-secret"},
            ]
        }
        server, port = start_server(bridge.BridgeHandler, config)
        try:
            status, body = http_get_auth(
                "http://127.0.0.1:%d/client-config" % port, token="cola-secret"
            )
            self.assertEqual(200, status)
            tokens = {b["id"]: b["webhookToken"] for b in body["config"]["bots"]}
            self.assertEqual({"cola": "cola-secret", "betmen": ""}, tokens)
            status, body = http_get_auth(
                "http://127.0.0.1:%d/client-config" % port, token="global-secret"
            )
            self.assertEqual(200, status)
            tokens = {b["id"]: b["webhookToken"] for b in body["config"]["bots"]}
            self.assertEqual({"cola": "cola-secret", "betmen": "betmen-secret"}, tokens)
        finally:
            server.shutdown()
            server.server_close()

    def test_header_safe_strips_crlf(self):
        self.assertEqual("CI Priority: 5", bridge._header_safe("CI\r\nPriority: 5"))
        self.assertEqual("a b", bridge._header_safe("a\nb"))

    def test_oversized_body_returns_413(self):
        import http.client
        server, port = start_server(bridge.BridgeHandler, make_config(0))
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        try:
            conn.putrequest("POST", "/notify")
            conn.putheader("Authorization", "Bearer global-secret")
            conn.putheader("Content-Type", "application/json")
            conn.putheader("Content-Length", str(bridge.MAX_BODY_BYTES + 1))
            conn.endheaders()
            response = conn.getresponse()
            body = json.loads(response.read().decode("utf-8"))
            self.assertEqual(413, response.status)
            self.assertFalse(body["ok"])
            self.assertEqual("close", response.getheader("Connection"))
        finally:
            conn.close()
            server.shutdown()
            server.server_close()

    def test_non_string_bot_rejected_400(self):
        server, port = start_server(bridge.BridgeHandler, make_config(0))
        try:
            status, body = http_post(
                "http://127.0.0.1:%d/notify" % port,
                {"bot": ["cola"], "text": "hi"},
                token="global-secret",
            )
            self.assertEqual(400, status)
            self.assertFalse(body["ok"])
            status, body = http_post(
                "http://127.0.0.1:%d/automations/run" % port,
                {"bot": 123, "id": "nightly"},
                token="global-secret",
            )
            self.assertEqual(400, status)
            self.assertFalse(body["ok"])
        finally:
            server.shutdown()
            server.server_close()

    def test_normalize_agent_blocked_sorted_with_waiting(self):
        agents = [
            {"id": "a1", "state": "error", "updatedAt": 100},
            {"id": "a2", "state": "blocked", "updatedAt": 200},
            {"id": "a3", "state": "working", "updatedAt": 50},
        ]

        def fake_run_orca(argv, timeout=None):
            if argv[1:3] == ["agent", "list"]:
                return json.dumps({"ok": True, "result": {"agents": agents}})
            return json.dumps({"result": {}})

        with mock.patch.object(bridge, "_run_orca", side_effect=fake_run_orca):
            status = bridge.collect_orca_status({"orca_bin": "orca"})
        self.assertEqual(["a3", "a2", "a1"], [a["id"] for a in status["agents"]])

    def test_normalize_agent_supports_live_orca_cli_keys(self):
        agent = bridge._normalize_agent({
            "orcaSessionId": "6f7c1aec-e45e-4998-a1ca-9817bbdfea6c",
            "agent": "antigravity",
            "repo": "orca-wear",
            "workspace": "main",
            "state": "working",
            "title": "Phase 2 sync",
            "lastAssistantMessage": "Running tests now",
        })
        self.assertEqual("6f7c1aec-e45e-4998-a1ca-9817bbdfea6c", agent["id"])
        self.assertEqual("antigravity", agent["name"])
        self.assertEqual("orca-wear", agent["repo"])
        self.assertEqual("Running tests now", agent["summary"])


# ---------------------------------------------------------------------------
# Phase 2: POST /automations/run
# ---------------------------------------------------------------------------

class AutomationIdValidationTest(unittest.TestCase):

    def test_valid_ids(self):
        self.assertTrue(bridge.validate_automation_id("nightly-backup"))
        self.assertTrue(bridge.validate_automation_id("ops:deploy@prod.v2/x_y-z"))
        self.assertTrue(bridge.validate_automation_id("a" * 128))

    def test_invalid_ids(self):
        for bad in ("", None, 123, "a" * 129, "--force", "-x", "bad id",
                    "a\nb", "a;b", "a b", "gate g1"):
            self.assertFalse(bridge.validate_automation_id(bad), "id=%r" % bad)


class AutomationsRunEndpointTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def _start(self, config):
        server, port = start_server(bridge.BridgeHandler, config)
        return server, "http://127.0.0.1:%d" % port

    def test_requires_auth(self):
        server, base = self._start(make_config(self.ntfy_port))
        try:
            status, body = http_post(base + "/automations/run", {"id": "x"})
            self.assertEqual(401, status)
            self.assertFalse(body["ok"])
            status, _ = http_post(base + "/automations/run", {"id": "x"}, token="wrong")
            self.assertEqual(401, status)
        finally:
            server.shutdown()
            server.server_close()

    def test_invalid_ids_rejected_400(self):
        server, base = self._start(make_config(self.ntfy_port))
        try:
            for bad in ("", "--force", "-x", "bad id", "a" * 129, None):
                status, body = http_post(
                    base + "/automations/run", {"id": bad}, token="global-secret"
                )
                self.assertEqual(400, status, "id=%r" % bad)
                self.assertFalse(body["ok"])
        finally:
            server.shutdown()
            server.server_close()

    def test_202_queues_worker_and_publishes_notice(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = os.path.join(tmp, "argv.log")
            fake = write_fake_orca(tmp, "\n".join([
                "import json, sys",
                "with open(%r, 'a', encoding='utf-8') as f:" % log,
                "    f.write(' '.join(sys.argv[1:]) + '\\n')",
                "if sys.argv[1:3] == ['automations', 'run']:",
                "    print(json.dumps({'ok': True, 'result': {'done': True}}))",
                "    sys.exit(0)",
                "sys.exit(1)",
            ]))
            server, base = self._start(make_config(self.ntfy_port, orca_bin=fake))
            try:
                status, body = http_post(
                    base + "/automations/run", {"id": "nightly"}, token="global-secret"
                )
                self.assertEqual(202, status)
                self.assertEqual({"ok": True, "queued": True, "id": "nightly"}, body)
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                notice = MockNtfyHandler.received[-1]
                self.assertIn("Automation nightly selesai.", notice["body"])
                with open(log, "r", encoding="utf-8") as handle:
                    logged = handle.read()
                self.assertIn("automations run nightly --json", logged)
            finally:
                server.shutdown()
                server.server_close()

    def test_worker_error_publishes_gagal_notice(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake = write_fake_orca(tmp, "import sys\nsys.exit(7)\n")
            server, base = self._start(make_config(self.ntfy_port, orca_bin=fake))
            try:
                status, _ = http_post(
                    base + "/automations/run", {"id": "broken"}, token="global-secret"
                )
                self.assertEqual(202, status)
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                body = MockNtfyHandler.received[-1]["body"]
                self.assertIn("Automation broken gagal", body)
            finally:
                server.shutdown()
                server.server_close()

    def test_bot_field_resolves_bot_orca_bin_and_title(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = os.path.join(tmp, "argv.log")
            fake = write_fake_orca(tmp, "\n".join([
                "import sys",
                "with open(%r, 'a', encoding='utf-8') as f:" % log,
                "    f.write(' '.join(sys.argv[1:]) + '\\n')",
                "print('{}')",
            ]))
            config = make_config(self.ntfy_port)
            config["bots"]["cola"]["orca_bin"] = fake
            server, base = self._start(config)
            try:
                status, body = http_post(
                    base + "/automations/run",
                    {"id": "job-1", "bot": "cola"},
                    token="cola-secret",
                )
                self.assertEqual(202, status)
                self.assertEqual("job-1", body["id"])
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                notice = MockNtfyHandler.received[-1]
                self.assertEqual("Cola", notice["title"])
                self.assertIn("Automation job-1 selesai.", notice["body"])
                with open(log, "r", encoding="utf-8") as handle:
                    self.assertIn("automations run job-1 --json", handle.read())
                # host-level global token is also accepted when targeting bot cola
                MockNtfyHandler.reset()
                status, _ = http_post(
                    base + "/automations/run",
                    {"id": "job-2", "bot": "cola"},
                    token="global-secret",
                )
                self.assertEqual(202, status)
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                # sibling bot token is rejected when targeting bot cola
                config["bots"]["sibling"] = {
                    "display_name": "Sibling",
                    "token": "sibling-secret",
                    "mode": "command",
                    "argv": ECHO_ARGV,
                }
                status, _ = http_post(
                    base + "/automations/run",
                    {"id": "job-3", "bot": "cola"},
                    token="sibling-secret",
                )
                self.assertEqual(401, status)
            finally:
                server.shutdown()
                server.server_close()

    def test_429_when_worker_slots_full_then_released(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake = write_fake_orca(tmp, "\n".join([
                "import sys, time",
                "if sys.argv[1:3] == ['automations', 'run']:",
                "    time.sleep(1.5)",
                "    print('{}')",
                "    sys.exit(0)",
                "sys.exit(1)",
            ]))
            config = make_config(self.ntfy_port, orca_bin=fake, max_concurrent_workers=1)
            server, base = self._start(config)
            try:
                status1, _ = http_post(
                    base + "/automations/run", {"id": "one"}, token="global-secret"
                )
                self.assertEqual(202, status1)
                status2, body2 = http_post(
                    base + "/automations/run", {"id": "two"}, token="global-secret"
                )
                self.assertEqual(429, status2)
                self.assertFalse(body2["ok"])
                deadline = time.monotonic() + 15
                status3 = None
                while time.monotonic() < deadline:
                    time.sleep(0.2)
                    status3, _ = http_post(
                        base + "/automations/run", {"id": "three"}, token="global-secret"
                    )
                    if status3 == 202:
                        break
                self.assertEqual(202, status3, "worker slot was not released")
            finally:
                server.shutdown()
                server.server_close()


# ---------------------------------------------------------------------------
# Phase 2: OrcaWatcher
# ---------------------------------------------------------------------------

class OrcaWatcherTest(unittest.TestCase):

    def _watcher(self, statuses, published, config=None):
        config = config or {"watcher": {"title": "Orca", "interval_sec": 30}}
        iterator = iter(statuses)

        def collector(cfg):
            return next(iterator)

        def publisher(title, message, actions=None, tags=None, priority=None):
            published.append({
                "title": title, "message": message,
                "actions": actions, "tags": tags,
            })

        return bridge.OrcaWatcher(config, status_collector=collector, publisher=publisher)

    @staticmethod
    def _status(agents=None, gates=None):
        return {
            "ok": True, "host": "H", "updatedAtMs": 1,
            "agents": agents or [], "automations": [],
            "pendingGates": gates or [],
        }

    def test_first_poll_seeds_baseline_without_spam(self):
        published = []
        watcher = self._watcher([
            self._status(
                agents=[{"id": "a1", "name": "A", "state": "working"}],
                gates=[{"id": "g1", "title": "T", "runId": "r1"}],
            ),
        ], published)
        alerts = watcher.poll_once()
        self.assertEqual([], alerts)
        self.assertEqual([], published)
        self.assertTrue(watcher._seeded)

    def test_agent_working_to_done_alerts_without_tag(self):
        published = []
        watcher = self._watcher([
            self._status(agents=[{"id": "a1", "name": "A", "state": "working"}]),
            self._status(agents=[{"id": "a1", "name": "A", "state": "done",
                                  "summary": "all good"}]),
        ], published)
        watcher.poll_once()
        alerts = watcher.poll_once()
        self.assertEqual(1, len(alerts))
        self.assertEqual(1, len(published))
        self.assertIn("Agent A selesai.", published[0]["message"])
        self.assertIn("all good", published[0]["message"])
        self.assertIsNone(published[0]["tags"])
        self.assertIsNone(published[0]["actions"])
        self.assertEqual("Orca", published[0]["title"])

    def test_agent_working_to_waiting_and_error_get_needs_attention(self):
        for state, fragment in (
            ("waiting", "menunggu"),
            ("blocked", "menunggu"),
            ("error", "error"),
        ):
            published = []
            watcher = self._watcher([
                self._status(agents=[{"id": "a1", "name": "A", "state": "working"}]),
                self._status(agents=[{"id": "a1", "name": "A", "state": state}]),
            ], published)
            watcher.poll_once()
            watcher.poll_once()
            self.assertEqual(1, len(published), "state=%s" % state)
            self.assertIn(fragment, published[0]["message"])
            self.assertEqual(["needs-attention"], published[0]["tags"])

    def test_gate_alert_omits_actions_for_unparseable_gate_id_and_truncates_title(self):
        published = []
        long_title = "G" * 400
        watcher = self._watcher([
            self._status(),
            self._status(gates=[{"id": "bad:id", "title": long_title}]),
        ], published)
        watcher.poll_once()
        alerts = watcher.poll_once()
        self.assertEqual(1, len(alerts))
        self.assertIsNone(published[0]["actions"])
        self.assertLessEqual(len(published[0]["message"]), 300)
        self.assertTrue(published[0]["message"].endswith("…"))

    def test_no_alert_without_working_previous_state(self):
        published = []
        watcher = self._watcher([
            self._status(agents=[{"id": "a1", "name": "A", "state": "idle"}]),
            self._status(agents=[{"id": "a1", "name": "A", "state": "done"}]),
        ], published)
        watcher.poll_once()
        alerts = watcher.poll_once()
        self.assertEqual([], alerts)
        self.assertEqual([], published)

    def test_no_alert_when_state_unchanged(self):
        published = []
        watcher = self._watcher([
            self._status(agents=[{"id": "a1", "state": "working"}]),
            self._status(agents=[{"id": "a1", "state": "working"}]),
        ], published)
        watcher.poll_once()
        self.assertEqual([], watcher.poll_once())
        self.assertEqual([], published)

    def test_new_pending_gate_alerts_with_setuju_tolak_actions(self):
        published = []
        watcher = self._watcher([
            self._status(),
            self._status(gates=[{"id": "g1", "title": "Deploy?", "runId": "r1"}]),
        ], published)
        watcher.poll_once()
        alerts = watcher.poll_once()
        self.assertEqual(1, len(alerts))
        self.assertEqual("gate", alerts[0]["kind"])
        self.assertEqual(1, len(published))
        message = published[0]
        self.assertIn("Gate baru: Deploy? (run r1)", message["message"])
        self.assertEqual(["needs-attention", "approval"], message["tags"])
        self.assertEqual([
            {"id": "approve", "label": "Setuju", "payload": "gate:g1:approve",
             "style": "primary"},
            {"id": "reject", "label": "Tolak", "payload": "gate:g1:reject",
             "style": "danger"},
        ], message["actions"])

    def test_known_gate_does_not_realert(self):
        published = []
        watcher = self._watcher([
            self._status(gates=[{"id": "g1", "title": "T"}]),
            self._status(gates=[{"id": "g1", "title": "T"}]),
            self._status(gates=[{"id": "g1", "title": "T"}]),
        ], published)
        watcher.poll_once()
        self.assertEqual([], watcher.poll_once())
        self.assertEqual([], watcher.poll_once())
        self.assertEqual([], published)

    def test_publisher_failure_does_not_break_poll(self):
        watcher = self._watcher([
            self._status(agents=[{"id": "a1", "name": "A", "state": "working"}]),
            self._status(agents=[{"id": "a1", "name": "A", "state": "done"}]),
        ], [])
        watcher.poll_once()

        def boom(title, message, actions=None, tags=None, priority=None):
            raise RuntimeError("ntfy down")

        watcher.publisher = boom
        alerts = watcher.poll_once()
        self.assertEqual(1, len(alerts))

    def test_start_seeds_baseline_and_stop_sets_event(self):
        published = []
        seeded = threading.Event()
        watcher = self._watcher(
            [self._status(agents=[{"id": "a1", "state": "working"}])],
            published,
            config={"watcher": {"title": "Orca", "interval_sec": 60}},
        )
        orig_poll_once = watcher.poll_once

        def tracked_poll_once():
            try:
                return orig_poll_once()
            finally:
                if watcher._seeded:
                    seeded.set()

        watcher.poll_once = tracked_poll_once
        watcher.start()
        try:
            self.assertTrue(seeded.wait(timeout=5), "watcher did not seed baseline")
            self.assertTrue(watcher._seeded)
            self.assertEqual([], published, "baseline seeding must not publish")
            self.assertTrue(watcher._thread.is_alive())
        finally:
            watcher.stop()
            watcher._thread.join(timeout=5)
        self.assertTrue(watcher._stop_event.is_set())
        self.assertFalse(watcher._thread.is_alive())


# ---------------------------------------------------------------------------
# Phase 2: gate resolve (opt-in via /webhook action payloads)
# ---------------------------------------------------------------------------

class GateResolveTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def test_parse_gate_action(self):
        self.assertEqual(("g1", "approve"), bridge.parse_gate_action("gate:g1:approve"))
        self.assertEqual(("a.b-c_2", "reject"), bridge.parse_gate_action("gate:a.b-c_2:reject"))
        self.assertEqual(("g1", "approve"), bridge.parse_gate_action("  gate:g1:approve  "))
        self.assertIsNone(bridge.parse_gate_action("gate:g1:maybe"))
        self.assertIsNone(bridge.parse_gate_action("xgate:g1:approve"))
        self.assertIsNone(bridge.parse_gate_action("gate::approve"))
        self.assertIsNone(bridge.parse_gate_action("gate:g1:approve extra"))
        self.assertIsNone(bridge.parse_gate_action(""))
        self.assertIsNone(bridge.parse_gate_action(None))

    def test_gate_resolve_enabled_flags(self):
        self.assertFalse(bridge.gate_resolve_enabled({}))
        self.assertFalse(bridge.gate_resolve_enabled({"watcher": {"enabled": True}}))
        self.assertTrue(bridge.gate_resolve_enabled({"allow_gate_resolve": True}))
        self.assertTrue(bridge.gate_resolve_enabled({"allow_gate_resolve": "yes"}))
        self.assertTrue(
            bridge.gate_resolve_enabled(
                {"watcher": {"allow_gate_resolve": False}, "allow_gate_resolve": True}
            )
        )
        self.assertTrue(
            bridge.gate_resolve_enabled({"watcher": {"allow_gate_resolve": True}})
        )
        self.assertFalse(bridge.gate_resolve_enabled({"allow_gate_resolve": "no"}))

    def test_worker_resolves_gate_and_confirms(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = os.path.join(tmp, "argv.log")
            fake = write_fake_orca(tmp, "\n".join([
                "import sys",
                "with open(%r, 'a', encoding='utf-8') as f:" % log,
                "    f.write(' '.join(sys.argv[1:]) + '\\n')",
                "print('{}')",
            ]))
            config = make_config(self.ntfy_port, orca_bin=fake)
            slots = threading.BoundedSemaphore(1)
            self.assertTrue(slots.acquire(blocking=False))
            bridge.run_gate_resolve_worker(config, "g1", "approve", None, slots)
            self.assertTrue(slots.acquire(blocking=False), "slot not released")
            slots.release()
            self.assertTrue(MockNtfyHandler.event.wait(timeout=10))
            message = MockNtfyHandler.received[-1]
            self.assertEqual("Gate g1 disetujui.", message["body"])
            self.assertEqual("Orca", message["title"])
            with open(log, "r", encoding="utf-8") as handle:
                logged = handle.read()
            self.assertIn("orchestration gate-resolve --id g1 --resolution approve --json", logged)

    def test_worker_error_publishes_gagal(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake = write_fake_orca(tmp, "import sys\nsys.exit(9)\n")
            config = make_config(self.ntfy_port, orca_bin=fake)
            slots = threading.BoundedSemaphore(1)
            slots.acquire(blocking=False)
            bridge.run_gate_resolve_worker(config, "g2", "reject", None, slots)
            self.assertTrue(MockNtfyHandler.event.wait(timeout=10))
            body = MockNtfyHandler.received[-1]["body"]
            self.assertIn("Gate g2 gagal", body)

    def test_webhook_action_triggers_gate_resolve_when_enabled(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = os.path.join(tmp, "argv.log")
            fake = write_fake_orca(tmp, "\n".join([
                "import sys",
                "with open(%r, 'a', encoding='utf-8') as f:" % log,
                "    f.write(' '.join(sys.argv[1:]) + '\\n')",
                "print('{}')",
            ]))
            config = make_config(self.ntfy_port, orca_bin=fake, allow_gate_resolve=True)
            server, port = start_server(bridge.BridgeHandler, config)
            try:
                status, body = http_post(
                    "http://127.0.0.1:%d/webhook" % port,
                    {"bot": "betmen", "source": "orca-wear", "via": "action",
                     "actionId": "approve", "text": "gate:g9:approve"},
                    token="global-secret",
                )
                self.assertEqual(202, status)
                self.assertTrue(body["queued"])
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                received = MockNtfyHandler.received
                self.assertEqual(1, len(received), "gate path must not run the bot")
                self.assertIn("Gate g9 disetujui.", received[-1]["body"])
                self.assertEqual("Betmen", received[-1]["title"])
                with open(log, "r", encoding="utf-8") as handle:
                    self.assertIn(
                        "orchestration gate-resolve --id g9 --resolution approve --json",
                        handle.read(),
                    )
            finally:
                server.shutdown()
                server.server_close()

    def test_webhook_action_ignored_when_disabled(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = os.path.join(tmp, "argv.log")
            fake = write_fake_orca(tmp, "import sys\nopen(%r, 'a').write('ran\\n')\n" % log)
            config = make_config(self.ntfy_port, orca_bin=fake)  # no allow_gate_resolve
            server, port = start_server(bridge.BridgeHandler, config)
            try:
                status, _ = http_post(
                    "http://127.0.0.1:%d/webhook" % port,
                    {"bot": "betmen", "source": "orca-wear", "via": "action",
                     "actionId": "approve", "text": "gate:g9:approve"},
                    token="global-secret",
                )
                self.assertEqual(202, status)
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                # normal bot flow ran (echo), gate-resolve never invoked
                self.assertEqual("gate:g9:approve", MockNtfyHandler.received[-1]["body"])
                self.assertFalse(os.path.exists(log) and open(log).read().strip())
            finally:
                server.shutdown()
                server.server_close()


# ---------------------------------------------------------------------------
# Group chat support: config validation, @mention routing, poller, /notify,
# and /client-config
# ---------------------------------------------------------------------------

def make_group_bot_cfg(
    tiko_session="bot-group-member-tiko",
    pixa_session="bot-group-member-pixa",
    orca_bin="orca",
    poll_interval_seconds=0,
    **overrides
):
    cfg = {
        "display_name": "Assembit",
        "kind": "group",
        "token": "assembit-secret",
        "accent_hex": "#A78BFA",
        "public_webhook_url": "https://bridge.example.com/webhook",
        "default_member": "tiko",
        "poll_interval_seconds": poll_interval_seconds,
        "orca_bin": orca_bin,
        "members": [
            {
                "id": "tiko",
                "name": "Tiko",
                "session_id": tiko_session,
                "accent_color": "#38BDF8",
            },
            {
                "id": "pixa",
                "name": "Pixa",
                "session_id": pixa_session,
                "accent_color": "#F472B6",
            },
        ],
    }
    cfg.update(overrides)
    return cfg


class GroupConfigAndRoutingTest(unittest.TestCase):

    def test_is_group_bot_detection(self):
        self.assertTrue(bridge.is_group_bot({"kind": "group"}))
        self.assertTrue(bridge.is_group_bot({"kind": "GROUP"}))
        self.assertTrue(bridge.is_group_bot({"mode": "group"}))
        self.assertTrue(bridge.is_group_bot({"is_group": True}))
        self.assertTrue(bridge.is_group_bot({"isGroup": True}))
        self.assertFalse(bridge.is_group_bot({"mode": "orca_agent"}))
        self.assertFalse(bridge.is_group_bot({"mode": "command"}))
        self.assertFalse(bridge.is_group_bot({}))
        self.assertFalse(bridge.is_group_bot(None))

    def test_validate_group_config_accepts_valid_and_rejects_invalid(self):
        valid = make_group_bot_cfg(poll_interval_seconds=15)
        members = bridge.validate_group_config(valid)
        self.assertEqual(["tiko", "pixa"], [m["id"] for m in members])

        with self.assertRaises(ValueError):
            bridge.validate_group_config("not-a-dict")
        with self.assertRaises(ValueError):
            bridge.validate_group_config({"kind": "group", "members": []})
        with self.assertRaises(ValueError):
            bridge.validate_group_config({"kind": "group", "members": [{"name": "Tiko", "session_id": "s1"}]})
        with self.assertRaises(ValueError):
            bridge.validate_group_config({
                "kind": "group",
                "members": [
                    {"id": "tiko", "session_id": "s1"},
                    {"id": "TIKO", "session_id": "s2"},
                ],
            })
        with self.assertRaises(ValueError):
            bridge.validate_group_config({
                "kind": "group",
                "members": [{"id": "tiko", "name": "Tiko"}],
            })
        with self.assertRaises(ValueError):
            bridge.validate_group_config(make_group_bot_cfg(default_member="ghost"))
        with self.assertRaises(ValueError):
            bridge.validate_group_config(make_group_bot_cfg(poll_interval_seconds=-5))
        with self.assertRaises(ValueError):
            bridge.validate_group_config(make_group_bot_cfg(poll_interval_seconds=True))

    def test_resolve_group_targets_default_single_multi_all_and_emails(self):
        group_cfg = make_group_bot_cfg()

        # No mention -> default_member (tiko)
        targets = bridge.resolve_group_targets("Status sprint hari ini?", group_cfg)
        self.assertEqual(["tiko"], [m["id"] for m in targets])

        # Leading @pixa (case-insensitive)
        targets = bridge.resolve_group_targets("@Pixa cek render video", group_cfg)
        self.assertEqual(["pixa"], [m["id"] for m in targets])

        # Inline @pixa
        targets = bridge.resolve_group_targets("tolong @pixa kirim preview", group_cfg)
        self.assertEqual(["pixa"], [m["id"] for m in targets])

        # Multiple specific mentions (order preserved, deduplicated)
        targets = bridge.resolve_group_targets("@pixa dan @tiko lalu @pixa", group_cfg)
        self.assertEqual(["pixa", "tiko"], [m["id"] for m in targets])

        # @all targets every member in configured order
        targets = bridge.resolve_group_targets("Halo @ALL update ya", group_cfg)
        self.assertEqual(["tiko", "pixa"], [m["id"] for m in targets])

        # Email address must NOT falsely trigger @pixa
        targets = bridge.resolve_group_targets("kirim ke user@pixa.com", group_cfg)
        self.assertEqual(["tiko"], [m["id"] for m in targets])

        # Unknown mention falls back to default_member
        targets = bridge.resolve_group_targets("@nobody cek ini", group_cfg)
        self.assertEqual(["tiko"], [m["id"] for m in targets])

        # No default_member configured -> first member wins
        no_default = make_group_bot_cfg(default_member="")
        targets = bridge.resolve_group_targets("halo", no_default)
        self.assertEqual(["tiko"], [m["id"] for m in targets])


class GroupWebhookEndToEndTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)

    @classmethod
    def tearDownClass(cls):
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def _make_fake_group_orca(self, tmp):
        log_path = os.path.join(tmp, "group_orca.log")
        script = "\n".join([
            "import json, sys",
            "args = sys.argv[1:]",
            "with open(%r, 'a', encoding='utf-8') as f:" % log_path,
            "    f.write(json.dumps(args) + '\\n')",
            "if args[:2] == ['agent', 'send']:",
            "    session_id = args[2]",
            "    print(json.dumps({'ok': True, 'result': {'requestId': 'req-' + session_id}}))",
            "elif args[:2] == ['agent', 'wait']:",
            "    print(json.dumps({'ok': True}))",
            "elif args[:2] == ['agent', 'read']:",
            "    session_id = args[2]",
            "    if 'tiko' in session_id:",
            "        reply = 'Backend siap deploy!'",
            "    elif 'pixa' in session_id:",
            "        reply = '**Pixa:** Render selesai 1080p!'",
            "    else:",
            "        reply = 'Unknown session'",
            "    print(json.dumps({'ok': True, 'result': {'entries': [",
            "        {'id': 'msg-' + session_id, 'kind': 'message', 'role': 'assistant', 'text': reply}",
            "    ]}}))",
            "else:",
            "    sys.exit(1)",
        ])
        return write_fake_orca(tmp, script), log_path

    def test_default_member_and_mention_and_all_dispatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            fake_orca, _ = self._make_fake_group_orca(tmp)
            config = make_config(self.ntfy_port)
            config["bots"]["assembit"] = make_group_bot_cfg(orca_bin=fake_orca)
            server, port = start_server(bridge.BridgeHandler, config)
            base = "http://127.0.0.1:%d" % port
            try:
                # 1. No mention -> default member (Tiko)
                status, _ = http_post(
                    base + "/webhook",
                    {"bot": "assembit", "via": "voice", "text": "Status?"},
                    token="assembit-secret",
                )
                self.assertEqual(202, status)
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                msg = MockNtfyHandler.received[-1]
                self.assertEqual("Assembit", msg["title"])
                self.assertEqual("sender:Tiko", msg["headers"].get("Tags"))
                self.assertEqual("**Tiko:** Backend siap deploy!", msg["body"])

                # 2. @pixa mention -> Pixa (and no double-prefix since reply already had **Pixa:**)
                MockNtfyHandler.reset()
                status, _ = http_post(
                    base + "/webhook",
                    {"bot": "assembit", "via": "keyboard", "text": "@pixa gimana render?"},
                    token="assembit-secret",
                )
                self.assertEqual(202, status)
                self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
                msg = MockNtfyHandler.received[-1]
                self.assertEqual("Assembit", msg["title"])
                self.assertEqual("sender:Pixa", msg["headers"].get("Tags"))
                self.assertEqual("**Pixa:** Render selesai 1080p!", msg["body"])

                # 3. @all -> dispatches to BOTH Tiko and Pixa
                MockNtfyHandler.reset()
                status, _ = http_post(
                    base + "/webhook",
                    {"bot": "assembit", "via": "keyboard", "text": "@all lapor status"},
                    token="assembit-secret",
                )
                self.assertEqual(202, status)
                deadline = time.monotonic() + 15
                while len(MockNtfyHandler.received) < 2 and time.monotonic() < deadline:
                    time.sleep(0.05)
                self.assertEqual(2, len(MockNtfyHandler.received))
                by_tag = {m["headers"].get("Tags"): m for m in MockNtfyHandler.received}
                self.assertIn("sender:Tiko", by_tag)
                self.assertIn("sender:Pixa", by_tag)
                self.assertEqual("Assembit", by_tag["sender:Tiko"]["title"])
                self.assertEqual("**Tiko:** Backend siap deploy!", by_tag["sender:Tiko"]["body"])
                self.assertEqual("**Pixa:** Render selesai 1080p!", by_tag["sender:Pixa"]["body"])
            finally:
                server.shutdown()
                server.server_close()

    def test_group_multichunk_and_actions_tag_every_chunk(self):
        long_script = [
            sys.executable, "-c",
            "print('word ' * 120 + '\\n[action:OK|ok|primary]')",
        ]
        config = make_config(self.ntfy_port)
        config["bots"]["assembit"] = {
            "display_name": "Assembit",
            "kind": "group",
            "max_reply_chars": 200,
            "max_reply_chunks": 6,
            "chunk_delay_sec": 0,
            "members": [
                {"id": "tiko", "name": "Tiko", "mode": "command", "argv": long_script},
            ],
        }
        bridge.process_webhook(config, {"bot": "assembit", "via": "keyboard", "text": "status"})
        self.assertGreater(len(MockNtfyHandler.received), 1)
        for index, msg in enumerate(MockNtfyHandler.received):
            self.assertEqual("Assembit", msg["title"])
            self.assertTrue(msg["body"].startswith("**Tiko:** "))
            self.assertLessEqual(len(msg["body"]), 200)
            tags = msg["headers"].get("Tags") or ""
            self.assertIn("sender:Tiko", tags)
            if index == len(MockNtfyHandler.received) - 1:
                self.assertIn("needs-attention", tags)
                self.assertTrue(msg["headers"].get("Actions"))
            else:
                self.assertIsNone(msg["headers"].get("Actions"))

    def test_group_command_member_env_and_partial_error_isolation(self):
        ok_script = [
            sys.executable, "-c",
            "import os; print(os.environ.get('ORCA_GROUP_MEMBER_ID') + '/' + os.environ.get('ORCA_GROUP_MEMBER_NAME'))",
        ]
        fail_script = [
            sys.executable, "-c",
            "import sys; sys.stderr.write('render crashed'); sys.exit(2)",
        ]
        config = make_config(self.ntfy_port)
        config["bots"]["assembit"] = {
            "display_name": "Assembit",
            "kind": "group",
            "chunk_delay_sec": 0,
            "members": [
                {"id": "tiko", "name": "Tiko", "mode": "command", "argv": ok_script},
                {"id": "pixa", "name": "Pixa", "mode": "command", "argv": fail_script},
            ],
        }
        bridge.process_webhook(config, {"bot": "assembit", "via": "voice", "text": "@all cek"})
        self.assertEqual(2, len(MockNtfyHandler.received))
        by_tag = {m["headers"].get("Tags"): m["body"] for m in MockNtfyHandler.received}
        self.assertEqual("**Tiko:** tiko/Tiko", by_tag["sender:Tiko"])
        self.assertTrue(by_tag["sender:Pixa"].startswith("**Pixa:** Error:"))


class GroupMemberPollerTest(unittest.TestCase):

    def _make_poller_config(self, poll_interval=15):
        return {
            "ntfy_base_url": "http://127.0.0.1:9999",
            "ntfy_topic": "test-topic",
            "chunk_delay_sec": 0,
            "bots": {
                "assembit": make_group_bot_cfg(poll_interval_seconds=poll_interval),
            },
        }

    def test_has_pollable_groups(self):
        self.assertFalse(bridge.has_pollable_groups(self._make_poller_config(poll_interval=0)))
        self.assertTrue(bridge.has_pollable_groups(self._make_poller_config(poll_interval=10)))

    def test_startup_seeding_does_not_spam_and_new_message_publishes(self):
        history = {
            "tiko": [("m1", "Old tiko message"), ("m1", "Old tiko message")],
            "pixa": [("p1", "Old pixa message"), ("p2", "Render baru selesai!")],
        }
        indices = {"tiko": 0, "pixa": 0}
        published = []

        def reader(config, bot_id, bot_cfg, member):
            mid = member["id"]
            seq = history[mid]
            idx = min(indices[mid], len(seq) - 1)
            indices[mid] += 1
            return seq[idx]

        def publisher(title, message, actions=None, tags=None, priority=None):
            published.append({
                "title": title, "message": message, "tags": tags, "actions": actions,
            })

        poller = bridge.GroupMemberPoller(
            self._make_poller_config(poll_interval=10),
            reader=reader,
            publisher=publisher,
        )

        # First poll: seeds baseline only, zero publishes
        events1 = poller.poll_once(now=100.0)
        self.assertEqual([], events1)
        self.assertEqual([], published)

        # Too early (before interval elapsed): skipped
        events_early = poller.poll_once(now=105.0)
        self.assertEqual([], events_early)
        self.assertEqual([], published)

        # Next due poll: Pixa has a genuinely new message, Tiko unchanged
        events2 = poller.poll_once(now=111.0)
        self.assertEqual(1, len(events2))
        self.assertEqual("Pixa", events2[0]["sender"])
        self.assertEqual(1, len(published))
        self.assertEqual("Assembit", published[0]["title"])
        self.assertEqual(["sender:Pixa"], published[0]["tags"])
        self.assertEqual("**Pixa:** Render baru selesai!", published[0]["message"])

    def test_deduplicates_watch_triggered_direct_reply_and_respects_in_flight(self):
        current = {
            "tiko": ("m1", "Initial"),
            "pixa": ("p1", "Initial pixa"),
        }
        published = []

        def reader(config, bot_id, bot_cfg, member):
            return current[member["id"]]

        def publisher(title, message, actions=None, tags=None, priority=None):
            published.append({"title": title, "message": message, "tags": tags})

        poller = bridge.GroupMemberPoller(
            self._make_poller_config(poll_interval=10),
            reader=reader,
            publisher=publisher,
        )
        # Seed baseline
        self.assertEqual([], poller.poll_once(force=True))

        # Watch triggers a turn on Tiko; while in-flight, poller skips Tiko
        poller.begin_turn("assembit", "tiko")
        current["tiko"] = ("m2", "Direct reply from Tiko")
        self.assertEqual([], poller.poll_once(force=True))
        self.assertEqual([], published)

        # Direct turn records its published reply and finishes
        poller.record_direct_reply("assembit", "tiko", "Direct reply from Tiko")
        poller.end_turn("assembit", "tiko")

        # Next poll sees ("m2", "Direct reply from Tiko") -> deduplicated!
        self.assertEqual([], poller.poll_once(force=True))
        self.assertEqual([], published)

        # Subsequent autonomous reply from Tiko -> published!
        current["tiko"] = ("m3", "Follow-up otonom dari Tiko")
        events = poller.poll_once(force=True)
        self.assertEqual(1, len(events))
        self.assertEqual("**Tiko:** Follow-up otonom dari Tiko", published[-1]["message"])

    def test_transient_cli_error_before_and_after_seeding_is_safe(self):
        calls = {"tiko": 0}
        published = []

        def reader(config, bot_id, bot_cfg, member):
            if member["id"] == "pixa":
                return None
            calls["tiko"] += 1
            if calls["tiko"] == 1:
                raise RuntimeError("orca cli timeout")
            if calls["tiko"] == 2:
                return ("m1", "Old history before start")
            if calls["tiko"] == 3:
                raise RuntimeError("transient network hiccup")
            return ("m2", "Brand new update")

        def publisher(title, message, actions=None, tags=None, priority=None):
            published.append(message)

        poller = bridge.GroupMemberPoller(
            self._make_poller_config(poll_interval=5),
            reader=reader,
            publisher=publisher,
        )
        # Tick 1: CLI error before seeding -> stays unseeded, no crash
        self.assertEqual([], poller.poll_once(force=True))
        # Tick 2: First successful read -> seeds baseline, no old-history spam
        self.assertEqual([], poller.poll_once(force=True))
        # Tick 3: Transient error after seeding -> no crash, keeps baseline
        self.assertEqual([], poller.poll_once(force=True))
        # Tick 4: Genuine new message -> published
        events = poller.poll_once(force=True)
        self.assertEqual(1, len(events))
        self.assertEqual(["**Tiko:** Brand new update"], published)

    def test_poller_start_stop_and_end_to_end_webhook_dedupe(self):
        MockNtfyHandler.reset()
        ntfy_server, ntfy_port = start_server(MockNtfyHandler)
        try:
            with tempfile.TemporaryDirectory() as tmp:
                reply_file = os.path.join(tmp, "tiko_reply.txt")
                with open(reply_file, "w", encoding="utf-8") as handle:
                    handle.write("m0|Old baseline")
                fake_orca = write_fake_orca(tmp, "\n".join([
                    "import json, sys",
                    "args = sys.argv[1:]",
                    "if args[:2] == ['agent', 'send']:",
                    "    with open(%r, 'w', encoding='utf-8') as f:" % reply_file,
                    "        f.write('m1|Balasan langsung watch')",
                    "    print(json.dumps({'ok': True, 'result': {'requestId': 'req-1'}}))",
                    "elif args[:2] == ['agent', 'wait']:",
                    "    print(json.dumps({'ok': True}))",
                    "elif args[:2] == ['agent', 'read']:",
                    "    if 'tiko' in args[2]:",
                    "        raw = open(%r, encoding='utf-8').read()" % reply_file,
                    "        mid, txt = raw.split('|', 1)",
                    "        print(json.dumps({'ok': True, 'result': {'entries': [{'id': mid, 'kind': 'message', 'role': 'assistant', 'text': txt}]}}))",
                    "    else:",
                    "        print(json.dumps({'ok': True, 'result': {'entries': []}}))",
                ]))
                config = make_config(ntfy_port)
                config["bots"]["assembit"] = make_group_bot_cfg(
                    orca_bin=fake_orca, poll_interval_seconds=60
                )
                poller = bridge.GroupMemberPoller(config)
                # Seed baseline
                self.assertEqual([], poller.poll_once(force=True))
                self.assertEqual(0, len(MockNtfyHandler.received))

                # Watch sends webhook with poller wired in
                bridge.process_webhook(
                    config,
                    {"bot": "assembit", "via": "voice", "text": "halo"},
                    group_poller=poller,
                )
                self.assertEqual(1, len(MockNtfyHandler.received))
                self.assertEqual("**Tiko:** Balasan langsung watch", MockNtfyHandler.received[0]["body"])

                # Poller runs right after -> MUST NOT double-post
                self.assertEqual([], poller.poll_once(force=True))
                self.assertEqual(1, len(MockNtfyHandler.received))

                # Now an autonomous message appears -> poller publishes it
                with open(reply_file, "w", encoding="utf-8") as handle:
                    handle.write("m2|Update otonom dari Tiko")
                events = poller.poll_once(force=True)
                self.assertEqual(1, len(events))
                self.assertEqual(2, len(MockNtfyHandler.received))
                self.assertEqual("**Tiko:** Update otonom dari Tiko", MockNtfyHandler.received[1]["body"])

                # Daemon start/stop lifecycle
                poller.start()
                self.assertTrue(poller._thread.is_alive())
                poller.stop()
                poller._thread.join(timeout=6)
                self.assertFalse(poller._thread.is_alive())
        finally:
            ntfy_server.shutdown()
            ntfy_server.server_close()


class GroupNotifyAndClientConfigTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        MockNtfyHandler.reset()
        cls.ntfy_server, cls.ntfy_port = start_server(MockNtfyHandler)
        cls.config = make_config(cls.ntfy_port)
        cls.config["bots"]["assembit"] = make_group_bot_cfg()
        cls.server, cls.port = start_server(bridge.BridgeHandler, cls.config)
        cls.base = "http://127.0.0.1:%d" % cls.port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.ntfy_server.shutdown()
        cls.ntfy_server.server_close()

    def setUp(self):
        MockNtfyHandler.reset()

    def test_notify_with_sender_variants_and_no_double_prefix(self):
        for key, sender_val, text_val, expected_tag, expected_body in (
            ("sender", "tiko", "Build hijau!", "sender:Tiko", "**Tiko:** Build hijau!"),
            ("sender_name", "Pixa", "**Pixa:** Render selesai", "sender:Pixa", "**Pixa:** Render selesai"),
            ("senderName", "pixa", "Pixa: Preview siap", "sender:Pixa", "**Pixa:** Preview siap"),
        ):
            MockNtfyHandler.reset()
            status, body = http_post(
                self.base + "/notify",
                {"bot": "assembit", key: sender_val, "text": text_val, "tags": ["ci"]},
                token="assembit-secret",
            )
            self.assertEqual(200, status)
            self.assertEqual(1, body["chunks"])
            msg = MockNtfyHandler.received[-1]
            self.assertEqual("Assembit", msg["title"])
            self.assertEqual(expected_body, msg["body"])
            self.assertEqual(expected_tag + ", ci", msg["headers"].get("Tags"))

    def test_notify_sanitizes_sender_commas_and_rejects_non_string_sender(self):
        status, _ = http_post(
            self.base + "/notify",
            {"bot": "assembit", "sender": "Tiko, Lead\nBot", "text": "Halo"},
            token="global-secret",
        )
        self.assertEqual(200, status)
        msg = MockNtfyHandler.received[-1]
        self.assertEqual("sender:Tiko Lead Bot", msg["headers"].get("Tags"))
        self.assertEqual("**Tiko Lead Bot:** Halo", msg["body"])

        status, body = http_post(
            self.base + "/notify",
            {"bot": "assembit", "sender": 123, "text": "Halo"},
            token="global-secret",
        )
        self.assertEqual(400, status)
        self.assertFalse(body["ok"])

    def test_client_config_exposes_group_fields_and_hides_server_secrets(self):
        req = urllib.request.Request(self.base + "/client-config", method="GET")
        req.add_header("Authorization", "Bearer global-secret")
        with urllib.request.urlopen(req, timeout=10) as resp:
            status = resp.status
            body = json.loads(resp.read().decode("utf-8"))
        self.assertEqual(200, status)
        bots_by_id = {b["id"]: b for b in body["config"]["bots"]}

        # 1-to-1 bots remain unchanged (no group fields)
        cola = bots_by_id["cola"]
        self.assertNotIn("isGroup", cola)
        self.assertNotIn("members", cola)
        self.assertNotIn("defaultMember", cola)

        # Group bot includes contract fields and strips server-only session_id/orca_bin
        assembit = bots_by_id["assembit"]
        self.assertTrue(assembit["isGroup"])
        self.assertEqual("tiko", assembit["defaultMember"])
        self.assertEqual(
            [
                {"id": "tiko", "name": "Tiko", "accentColor": "#38BDF8"},
                {"id": "pixa", "name": "Pixa", "accentColor": "#F472B6"},
            ],
            assembit["members"],
        )
        serialized = json.dumps(assembit)
        self.assertNotIn("session_id", serialized)
        self.assertNotIn("bot-group-member", serialized)
        self.assertNotIn("orca_bin", serialized)


class GroupBotAgentUnavailableFallbackTest(unittest.TestCase):

    def test_is_bot_group_send_error_matching(self):
        exact_orca_error = (
            'orca exited 1: {"ok": false, "error": {"code": "agent_unavailable", '
            '"message": "Agent bot-group-member-a8098a6a belongs to a bot group. '
            'The CLI can\'t send to bot group conversations."}}'
        )
        self.assertTrue(bridge._is_bot_group_send_error(exact_orca_error))
        self.assertTrue(
            bridge._is_bot_group_send_error(
                'orca exited 1: {"error": {"code": "agent_unavailable"}}',
                session_id="bot-group-member-1234",
            )
        )
        self.assertFalse(
            bridge._is_bot_group_send_error(
                'orca exited 1: {"error": {"code": "agent_unavailable", "message": "not open"}}',
                session_id="regular-session-1234",
            )
        )
        self.assertFalse(
            bridge._is_bot_group_send_error(
                "orca exited 1: connection refused",
                session_id="bot-group-member-1234",
            )
        )

    def test_bot_group_agent_unavailable_falls_back_to_home_chat_and_preserves_poller(self):
        MockNtfyHandler.reset()
        ntfy_server, ntfy_port = start_server(MockNtfyHandler)
        try:
            with tempfile.TemporaryDirectory() as tmp:
                calls_log = os.path.join(tmp, "calls.jsonl")
                fake_orca = write_fake_orca(tmp, "\n".join([
                    "import json, sys",
                    "args = sys.argv[1:]",
                    "with open(%r, 'a', encoding='utf-8') as f:" % calls_log,
                    "    f.write(json.dumps(args) + '\\n')",
                    "if args[:2] == ['agent', 'send']:",
                    "    sid = args[2]",
                    "    if sid.startswith('bot-group-member-'):",
                    "        print(json.dumps({",
                    "            'ok': False,",
                    "            'error': {",
                    "                'code': 'agent_unavailable',",
                    "                'message': 'Agent ' + sid + ' belongs to a bot group. The CLI can\\'t send to bot group conversations.',",
                    "            },",
                    "        }))",
                    "        sys.exit(1)",
                    "    print(json.dumps({'ok': True, 'result': {'requestId': 'req-' + sid}}))",
                    "elif args[:2] == ['bot', 'chats']:",
                    "    bot_name = args[args.index('--bot') + 1]",
                    "    home_id = 'home-' + bot_name.lower()",
                    "    print(json.dumps({'ok': True, 'result': {'chats': [",
                    "        {'id': 'bot-group-member-' + bot_name.lower(), 'title': 'Assembit', 'home': False, 'closed': False},",
                    "        {'id': home_id, 'title': 'Home', 'home': True, 'homeOf': 'owner', 'closed': False},",
                    "    ]}}))",
                    "elif args[:2] == ['agent', 'wait']:",
                    "    print(json.dumps({'ok': True}))",
                    "elif args[:2] == ['agent', 'read']:",
                    "    sid = args[2]",
                    "    if sid.startswith('bot-group-member-'):",
                    "        print(json.dumps({'ok': True, 'result': {'entries': [",
                    "            {'id': 'grp-old', 'kind': 'message', 'role': 'assistant', 'text': 'Old desktop group msg'}",
                    "        ]}}))",
                    "    elif sid == 'home-tiko':",
                    "        print(json.dumps({'ok': True, 'result': {'entries': [",
                    "            {'id': 'h1', 'kind': 'message', 'role': 'assistant', 'text': 'Siap dari Tiko Home!'}",
                    "        ]}}))",
                    "    elif sid == 'home-pixa':",
                    "        print(json.dumps({'ok': True, 'result': {'entries': [",
                    "            {'id': 'h2', 'kind': 'message', 'role': 'assistant', 'text': 'Siap dari Pixa Home!'}",
                    "        ]}}))",
                ]))

                config = make_config(ntfy_port)
                config["bots"]["assembit"] = make_group_bot_cfg(
                    orca_bin=fake_orca, poll_interval_seconds=60
                )
                poller = bridge.GroupMemberPoller(config)
                # Seed baseline from bot-group-member-* (zero spam)
                self.assertEqual([], poller.poll_once(force=True))
                self.assertEqual(0, len(MockNtfyHandler.received))

                # 1) Direct @Tiko message triggers fallback to Tiko's Home Chat
                bridge.process_webhook(
                    config,
                    {"bot": "assembit", "via": "voice", "text": "@Tiko cek backlog"},
                    group_poller=poller,
                )
                self.assertEqual(1, len(MockNtfyHandler.received))
                msg = MockNtfyHandler.received[0]
                self.assertEqual("Assembit", msg["title"])
                self.assertEqual("**Tiko:** Siap dari Tiko Home!", msg["body"])
                self.assertEqual("sender:Tiko", msg["headers"].get("Tags"))

                # Poller next sweep MUST NOT re-publish 'Old desktop group msg'
                self.assertEqual([], poller.poll_once(force=True))
                self.assertEqual(1, len(MockNtfyHandler.received))

                # 2) @all fans out to both Tiko and Pixa via Home Chat fallback
                MockNtfyHandler.reset()
                bridge.process_webhook(
                    config,
                    {"bot": "assembit", "via": "voice", "text": "@all laporan cepat"},
                    group_poller=poller,
                )
                self.assertEqual(2, len(MockNtfyHandler.received))
                bodies = sorted(m["body"] for m in MockNtfyHandler.received)
                self.assertEqual(
                    ["**Pixa:** Siap dari Pixa Home!", "**Tiko:** Siap dari Tiko Home!"],
                    bodies,
                )

                # Verify the fallback prompt carried group context
                with open(calls_log, encoding="utf-8") as handle:
                    logged = [json.loads(line) for line in handle if line.strip()]
                home_sends = [
                    c for c in logged
                    if c[:2] == ["agent", "send"] and c[2].startswith("home-")
                ]
                self.assertEqual(3, len(home_sends))
                self.assertTrue(
                    all("[Grup Assembit via Orca Wear]" in c[3] for c in home_sends)
                )
        finally:
            ntfy_server.shutdown()
            ntfy_server.server_close()

    def test_explicit_send_session_id_skips_group_send_and_stays_hidden_in_client_config(self):
        MockNtfyHandler.reset()
        ntfy_server, ntfy_port = start_server(MockNtfyHandler)
        try:
            with tempfile.TemporaryDirectory() as tmp:
                calls_log = os.path.join(tmp, "calls.jsonl")
                fake_orca = write_fake_orca(tmp, "\n".join([
                    "import json, sys",
                    "args = sys.argv[1:]",
                    "with open(%r, 'a', encoding='utf-8') as f:" % calls_log,
                    "    f.write(json.dumps(args) + '\\n')",
                    "if args[:2] == ['bot', 'chats']:",
                    "    print(json.dumps({'ok': True, 'result': {'chats': [",
                    "        {'id': 'home-tiko', 'home': True, 'homeOf': 'owner', 'closed': False}",
                    "    ]}}))",
                    "elif args[:2] == ['agent', 'send']:",
                    "    print(json.dumps({'ok': True, 'result': {'requestId': 'req-1'}}))",
                    "elif args[:2] == ['agent', 'wait']:",
                    "    print(json.dumps({'ok': True}))",
                    "elif args[:2] == ['agent', 'read']:",
                    "    print(json.dumps({'ok': True, 'result': {'entries': [",
                    "        {'id': 'h1', 'kind': 'message', 'role': 'assistant', 'text': 'Langsung Home!'}",
                    "    ]}}))",
                ]))
                config = make_config(ntfy_port)
                group_cfg = make_group_bot_cfg(orca_bin=fake_orca)
                group_cfg["members"][0]["send_session_id"] = "home"
                config["bots"]["assembit"] = group_cfg

                # /client-config must never expose send_session_id
                client_cfg = bridge.build_client_config(config)
                self.assertNotIn("send_session_id", json.dumps(client_cfg))

                bridge.process_webhook(
                    config,
                    {"bot": "assembit", "via": "voice", "text": "@Tiko halo"},
                )
                self.assertEqual(1, len(MockNtfyHandler.received))
                self.assertEqual("**Tiko:** Langsung Home!", MockNtfyHandler.received[0]["body"])

                with open(calls_log, encoding="utf-8") as handle:
                    logged = [json.loads(line) for line in handle if line.strip()]
                # Never attempted agent send to bot-group-member-*
                self.assertFalse(
                    any(
                        c[:2] == ["agent", "send"] and c[2].startswith("bot-group-member-")
                        for c in logged
                    )
                )
        finally:
            ntfy_server.shutdown()
            ntfy_server.server_close()

    def test_poller_ignores_no_reply_sentinel(self):
        current = {"tiko": ("m1", "Initial"), "pixa": ("p1", "Initial")}
        published = []

        def reader(config, bot_id, bot_cfg, member):
            return current[member["id"]]

        def publisher(title, message, actions=None, tags=None, priority=None):
            published.append(message)

        config = make_config(19999)
        config["bots"]["assembit"] = make_group_bot_cfg(poll_interval_seconds=5)
        poller = bridge.GroupMemberPoller(config, reader=reader, publisher=publisher)
        self.assertEqual([], poller.poll_once(force=True))

        # Pixa emits Orca group silence sentinel NO_REPLY -> must not spam watch
        current["pixa"] = ("p2", "NO_REPLY")
        self.assertEqual([], poller.poll_once(force=True))
        self.assertEqual([], published)

        # Next real reply from Pixa -> published normally
        current["pixa"] = ("p3", "Render selesai!")
        events = poller.poll_once(force=True)
        self.assertEqual(1, len(events))
        self.assertEqual(["**Pixa:** Render selesai!"], published)


# ---------------------------------------------------------------------------
# OTA push and one-time pairing endpoints
# ---------------------------------------------------------------------------

class ClientConfigPutEndpointTest(unittest.TestCase):

    def setUp(self):
        self.config = make_config(
            0,
            ntfy_token="WRITE-ONLY-NTFY",
            client_config={
                "ntfy_token": "RO-OLD",
                "bots": [
                    {"id": "Cola", "name": "Old Cola", "webhookToken": "BOT-OLD"},
                    {"id": "betmen", "name": "Old Betmen", "webhook_token": "BET-OLD"},
                ],
            },
        )
        self.server, self.port = start_server(bridge.BridgeHandler, self.config)
        self.base = "http://127.0.0.1:%d" % self.port

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def _payload(self):
        return {
            "ntfyBaseUrl": "https://ntfy.example.com",
            "ntfyTopic": "new-topic",
            "ntfyToken": "",
            "bots": [
                {
                    "id": "cola",
                    "name": "  New Cola  ",
                    "host": " PC ",
                    "accentHex": " #AABBCC ",
                    "webhookUrl": "https://bridge.example.com/webhook",
                    "webhookToken": "",
                    "quickReplies": [
                        " one ", "", "two", "one", "x" * 40,
                        "3", "4", "5", "6", "7",
                    ],
                    "command": "must-not-be-copied",
                    "session_id": "must-not-be-copied",
                },
                {
                    "id": "betmen",
                    "name": "New Betmen",
                    "webhook_url": "http://localhost:10000/webhook",
                    "webhook_token": "NEW-BOT",
                    "quick_replies": [],
                },
            ],
        }

    def test_put_requires_only_global_token_and_fails_closed(self):
        for token in (None, "wrong", "cola-secret"):
            with self.subTest(token=token):
                status, body = http_put(
                    self.base + "/client-config", self._payload(), token=token
                )
                self.assertEqual(401, status)
                self.assertEqual("unauthorized", body["error"])
        self.config["webhook_token"] = ""
        status, _ = http_put(
            self.base + "/client-config", self._payload(), token="global-secret"
        )
        self.assertEqual(401, status)

    def test_put_normalizes_preserves_secrets_hots_reload_and_preserves_server_config(self):
        server_before = json.loads(json.dumps({
            key: value for key, value in self.config.items() if key != "client_config"
        }))
        status, body = http_put(
            self.base + "/client-config", self._payload(), token="global-secret"
        )
        self.assertEqual(200, status)
        self.assertTrue(body["ok"])
        self.assertEqual(2, body["botCount"])
        self.assertFalse(body["persisted"])
        self.assertIn("warning", body)
        cfg = body["config"]
        self.assertEqual("RO-OLD", cfg["ntfyToken"])
        cola, betmen = cfg["bots"]
        self.assertEqual("New Cola", cola["name"])
        self.assertEqual("BOT-OLD", cola["webhookToken"])
        self.assertEqual("NEW-BOT", betmen["webhookToken"])
        self.assertEqual("#AABBCC", cola["accentHex"])
        self.assertEqual(6, len(cola["quickReplies"]))
        self.assertEqual(["one", "two"], cola["quickReplies"][:2])
        self.assertTrue(all(len(reply) <= 32 for reply in cola["quickReplies"]))
        dumped = json.dumps(body)
        for secret in ("WRITE-ONLY-NTFY", "global-secret", "must-not-be-copied"):
            self.assertNotIn(secret, dumped)
        server_after = {
            key: value for key, value in self.config.items() if key != "client_config"
        }
        self.assertEqual(server_before, server_after)

        get_status, get_body = http_get_auth(
            self.base + "/client-config", token="global-secret"
        )
        self.assertEqual(200, get_status)
        self.assertEqual("New Cola", get_body["config"]["bots"][0]["name"])

    def test_put_accepts_wrapper_snake_case_and_normalizes_groups(self):
        payload = {
            "config": {
                "ntfy_base_url": "https://ntfy.example.com",
                "ntfy_topic": "group-topic",
                "ntfy_token": "RO-NEW",
                "bots": [{
                    "id": "group",
                    "name": "Group",
                    "webhook_url": "http://localhost:10000/webhook",
                    "isGroup": True,
                    "members": [
                        {"id": "tiko", "name": " Tiko ", "accentColor": "#fff"},
                        {"id": "pixa", "name": ""},
                    ],
                    "defaultMember": "PIXA",
                    "quickReplies": [],
                }],
            }
        }
        status, body = http_put(
            self.base + "/client-config", payload, token="global-secret"
        )
        self.assertEqual(200, status)
        cfg = body["config"]
        self.assertEqual("RO-NEW", cfg["ntfyToken"])
        group = cfg["bots"][0]
        self.assertTrue(group["isGroup"])
        self.assertEqual("pixa", group["defaultMember"])
        self.assertEqual(["tiko", "pixa"], [m["id"] for m in group["members"]])
        self.assertEqual("pixa", group["members"][1]["name"])
        self.assertEqual([], group["quickReplies"])

    def test_put_preserves_explicit_non_group_flag(self):
        status, body = http_put(
            self.base + "/client-config",
            {"bots": [{"id": "group", "name": "Group", "isGroup": False, "members": []}]},
            token="global-secret",
        )
        self.assertEqual(200, status)
        self.assertIs(False, body["config"]["bots"][0]["isGroup"])

    def test_put_rejects_malformed_and_invalid_payloads(self):
        too_many = [
            {"id": "bot%d" % index, "name": "Bot"}
            for index in range(51)
        ]
        cases = [
            (None, b"{"),
            ([], None),
            ({"bots": {}}, None),
            ({"bots": too_many}, None),
            ({"ntfyBaseUrl": "ftp://bad", "bots": []}, None),
            ({"bots": [{"id": "-bad", "name": "Bad"}]}, None),
            ({"bots": [{"id": "good", "name": " "}]}, None),
            ({"bots": [{"id": "good", "name": "Good", "webhookUrl": "file:///tmp/x"}]}, None),
            ({"bots": [{"id": "good", "name": "Good", "quickReplies": "bad"}]}, None),
            ({"bots": [{"id": "good", "name": "Good", "isGroup": True,
                        "members": [{"id": "bad id", "name": "Bad"}]}]}, None),
            ({"bots": [{"id": "good", "name": "Good", "isGroup": True,
                        "members": [{"id": "tiko", "name": "Tiko"}],
                        "defaultMember": "missing"}]}, None),
        ]
        for payload, raw in cases:
            with self.subTest(payload=payload, raw=raw):
                status, body = http_put(
                    self.base + "/client-config", payload,
                    token="global-secret", raw_body=raw,
                )
                self.assertEqual(400, status)
                self.assertFalse(body["ok"])

    def test_sidecar_persistence_mode_and_startup_reload(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "bridge.config.json")
            base_config = make_config(0, ntfy_token="WRITE-ONLY-NTFY")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump(base_config, handle)
            config = bridge.load_config(path)
            server, port = start_server(bridge.BridgeHandler, config)
            server.config_path = path
            try:
                status, body = http_put(
                    "http://127.0.0.1:%d/client-config" % port,
                    self._payload(), token="global-secret",
                )
                self.assertEqual(200, status)
                self.assertTrue(body["persisted"])
                self.assertNotIn("warning", body)
                sidecar = os.path.join(tmp, "client_config.override.json")
                self.assertTrue(os.path.isfile(sidecar))
                self.assertEqual(0o600, stat.S_IMODE(os.stat(sidecar).st_mode))
                with open(sidecar, encoding="utf-8") as handle:
                    saved = json.load(handle)
                self.assertEqual("new-topic", saved["ntfyTopic"])
                self.assertNotIn("webhook_token", saved)
                self.assertNotIn("WRITE-ONLY-NTFY", json.dumps(saved))
                with open(path, encoding="utf-8") as handle:
                    self.assertNotIn("client_config", json.load(handle))

                reloaded = bridge.load_config(path)
                self.assertEqual(saved, reloaded["client_config"])
                self.assertEqual(
                    "new-topic", bridge.build_client_config(reloaded)["ntfyTopic"]
                )
            finally:
                server.shutdown()
                server.server_close()

    def test_unreadable_sidecar_warns_and_keeps_base_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "bridge.config.json")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump(make_config(0), handle)
            with open(os.path.join(tmp, "client_config.override.json"), "w") as handle:
                handle.write("not-json")
            with mock.patch.object(bridge.sys, "stderr") as stderr:
                loaded = bridge.load_config(path)
            self.assertNotIn("client_config", loaded)
            self.assertTrue(stderr.write.called)

    def test_sidecar_write_failure_keeps_memory_update(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.server.config_path = os.path.join(tmp, "bridge.config.json")
            with mock.patch.object(bridge.os, "replace", side_effect=OSError("read-only")):
                status, body = http_put(
                    self.base + "/client-config", self._payload(), token="global-secret"
                )
            self.assertEqual(200, status)
            self.assertFalse(body["persisted"])
            self.assertIn("read-only", body["warning"])
            self.assertEqual("New Cola", self.config["client_config"]["bots"][0]["name"])
            self.assertFalse(
                os.path.exists(os.path.join(tmp, "client_config.override.json.tmp"))
            )


class PairingEndpointTest(unittest.TestCase):

    def setUp(self):
        self.config = make_config(
            0,
            ntfy_token="WRITE-ONLY-NTFY",
            client_config={
                "ntfy_base_url": "https://ntfy.example.com",
                "ntfy_topic": "paired-topic",
                "ntfy_token": "RO-TOKEN",
                "bots": [{
                    "id": "cola",
                    "name": "Cola",
                    "webhookUrl": "https://bridge.example.com/webhook",
                    "webhookToken": "BOT-TOKEN",
                    "command": "never-copy-this",
                }],
            },
        )
        self.server, self.port = start_server(bridge.BridgeHandler, self.config)
        self.base = "http://127.0.0.1:%d" % self.port

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def _create(self, payload=None, token="global-secret", code=482917):
        with mock.patch.object(bridge.secrets, "randbelow", return_value=code):
            return http_post(
                self.base + "/pair/create", payload or {}, token=token
            )

    def test_create_auth_claim_normalization_single_use_and_secret_hygiene(self):
        for token in (None, "cola-secret"):
            status, _ = self._create(token=token)
            self.assertEqual(401, status)
        before_ms = int(time.time() * 1000)
        status, created = self._create()
        self.assertEqual(200, status)
        self.assertEqual("482917", created["code"])
        self.assertEqual(180, created["ttlSeconds"])
        self.assertGreaterEqual(created["expiresAtMs"], before_ms + 179_000)
        self.assertLessEqual(created["expiresAtMs"], int(time.time() * 1000) + 181_000)

        status, claimed = http_post(
            self.base + "/pair/claim", {"code": "482-917"}, token=None
        )
        self.assertEqual(200, status)
        self.assertEqual("RO-TOKEN", claimed["config"]["ntfyToken"])
        self.assertEqual("BOT-TOKEN", claimed["config"]["bots"][0]["webhookToken"])
        dumped = json.dumps(claimed)
        self.assertNotIn("WRITE-ONLY-NTFY", dumped)
        self.assertNotIn("never-copy-this", dumped)
        status, _ = http_post(self.base + "/pair/claim", {"code": "482917"})
        self.assertEqual(404, status)

        status, _ = self._create(code=482917)
        self.assertEqual(200, status)
        status, _ = http_post(self.base + "/pair/claim", {"code": "482 917"})
        self.assertEqual(200, status)

    def test_create_accepts_empty_body_and_rejects_non_finite_ttl(self):
        with mock.patch.object(bridge.secrets, "randbelow", return_value=555555):
            status, body = http_post(
                self.base + "/pair/create", None,
                token="global-secret", raw_body=b"",
            )
        self.assertEqual(200, status)
        self.assertEqual("555555", body["code"])
        status, _ = http_post(
            self.base + "/pair/create", {"ttlSeconds": float("inf")},
            token="global-secret",
        )
        self.assertEqual(400, status)

    def test_claim_rejects_missing_malformed_and_unknown_codes(self):
        for payload in ({}, {"code": "12345"}, {"code": "abcdef"}, {"code": 482917}):
            with self.subTest(payload=payload):
                status, _ = http_post(self.base + "/pair/claim", payload)
                self.assertEqual(400, status)
        status, body = http_post(self.base + "/pair/claim", {"code": "000000"})
        self.assertEqual(404, status)
        self.assertEqual("invalid or expired pairing code", body["error"])

    def test_create_validates_supplied_config_preserves_secrets_and_clamps_ttl(self):
        status, _ = self._create({
            "config": {"ntfy_base_url": "ftp://bad", "bots": []}
        })
        self.assertEqual(400, status)
        status, created = self._create({
            "ttlSeconds": 1,
            "config": {
                "ntfy_base_url": "https://ntfy.example.com",
                "ntfy_topic": "paired-topic",
                "ntfy_token": "",
                "bots": [{"id": "COLA", "name": "Cola", "webhookToken": ""}],
            },
        }, code=222222)
        self.assertEqual(200, status)
        self.assertEqual(60, created["ttlSeconds"])
        status, claimed = http_post(self.base + "/pair/claim", {"code": "222222"})
        self.assertEqual(200, status)
        self.assertEqual("RO-TOKEN", claimed["config"]["ntfyToken"])
        self.assertEqual("BOT-TOKEN", claimed["config"]["bots"][0]["webhookToken"])
        status, created = self._create({"ttlSeconds": 999}, code=333333)
        self.assertEqual(200, status)
        self.assertEqual(600, created["ttlSeconds"])

    def test_five_failed_claims_wipe_sessions_and_lock_out(self):
        with mock.patch.object(bridge.secrets, "randbelow", side_effect=[111111, 222222]):
            for _ in range(2):
                status, _ = http_post(
                    self.base + "/pair/create", {}, token="global-secret"
                )
                self.assertEqual(200, status)
        body = {}
        for attempt in range(1, 6):
            status, body = http_post(self.base + "/pair/claim", {"code": "999999"})
            self.assertEqual(429 if attempt == 5 else 404, status)
        self.assertEqual(bridge.PAIRING_LOCKOUT_ERROR, body["error"])
        for code in ("111111", "222222"):
            status, body = http_post(self.base + "/pair/claim", {"code": code})
            self.assertEqual(429, status)
            self.assertEqual(bridge.PAIRING_LOCKOUT_ERROR, body["error"])

    def test_pairing_sessions_are_never_written_to_disk(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.server.config_path = os.path.join(tmp, "bridge.config.json")
            status, created = self._create(code=444444)
            self.assertEqual(200, status)
            status, _ = http_post(
                self.base + "/pair/claim", {"code": created["code"]}
            )
            self.assertEqual(200, status)
            self.assertEqual([], os.listdir(tmp))


class PairingStoreTest(unittest.TestCase):

    def test_ttl_expiry_and_cap_evicts_oldest(self):
        now = [1000.0]
        store = bridge.PairingStore(clock=lambda: now[0])
        with mock.patch.object(bridge.secrets, "randbelow", return_value=42):
            created = store.create({"bots": []}, ttl_seconds=1)
        self.assertEqual(60, created["ttlSeconds"])
        now[0] += 61
        self.assertEqual(("invalid", None), store.claim("000042"))

        store = bridge.PairingStore(clock=lambda: 1000.0)
        with mock.patch.object(
            bridge.secrets, "randbelow", side_effect=[1, 2, 3, 4]
        ):
            for value in range(4):
                store.create({"value": value})
        self.assertEqual("invalid", store.claim("000001")[0])
        status, config = store.claim("000004")
        self.assertEqual("ok", status)
        self.assertEqual({"value": 3}, config)

    def test_success_resets_failures_and_lockout_expires_after_wipe(self):
        now = [1000.0]
        store = bridge.PairingStore(clock=lambda: now[0])
        with mock.patch.object(
            bridge.secrets, "randbelow", side_effect=[333333, 444444]
        ):
            store.create({"name": "target"})
            store.create({"name": "other"})
        for _ in range(4):
            self.assertEqual("invalid", store.claim("999999")[0])
        self.assertEqual("ok", store.claim("333333")[0])
        for attempt in range(1, 6):
            status, _ = store.claim("999999")
            self.assertEqual("lockout" if attempt == 5 else "invalid", status)
        now[0] += 59
        self.assertEqual("lockout", store.claim("444444")[0])
        now[0] += 1
        self.assertEqual("invalid", store.claim("444444")[0])

    def test_claim_compares_every_active_code_without_early_exit(self):
        store = bridge.PairingStore(clock=lambda: 1000.0)
        with mock.patch.object(bridge.secrets, "randbelow", side_effect=[1, 2, 3]):
            for _ in range(3):
                store.create({"bots": []})
        with mock.patch.object(
            bridge.hmac, "compare_digest", side_effect=lambda left, right: left == right
        ) as compare:
            self.assertEqual("invalid", store.claim("999999")[0])
        self.assertEqual(3, compare.call_count)


if __name__ == "__main__":
    unittest.main()
