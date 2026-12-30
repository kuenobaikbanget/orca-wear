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

    def test_chunk_delay_sec_pauses_between_chunks(self):
        config = make_config(
            self.ntfy_port, max_reply_chars=100, max_reply_chunks=10,
            chunk_delay_sec=0.5,
        )
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        with mock.patch.object(bridge.time, "sleep") as sleep_mock:
            bridge.process_webhook(config, self._payload())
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
        with mock.patch.object(bridge.time, "sleep") as sleep_mock:
            bridge.process_webhook(config, self._payload())
        self.assertGreater(len(MockNtfyHandler.received), 1)
        sleep_mock.assert_not_called()

    def test_default_chunk_delay_used_when_unconfigured(self):
        config = make_config(self.ntfy_port, max_reply_chars=100, max_reply_chunks=10)
        config.pop("chunk_delay_sec", None)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        with mock.patch.object(bridge.time, "sleep") as sleep_mock:
            bridge.process_webhook(config, self._payload())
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


if __name__ == "__main__":
    unittest.main()
