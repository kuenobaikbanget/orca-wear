#!/usr/bin/env python3
"""Unit tests for orca_wear_bridge (Python 3 stdlib only)."""

import json
import os
import shlex
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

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
            self.assertTrue(MockNtfyHandler.event.wait(timeout=15))
            published = MockNtfyHandler.received[-1]
            self.assertLessEqual(len(published["body"]), 1200)
            self.assertNotIn("##", published["body"])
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

    def _run_and_get_body(self, config):
        bridge.process_webhook(config, {
            "bot": "betmen",
            "source": "orca-wear",
            "via": "voice",
            "text": "hi",
        })
        self.assertTrue(MockNtfyHandler.received, "expected an ntfy publish")
        return MockNtfyHandler.received[-1]["body"]

    def test_global_max_reply_chars(self):
        config = make_config(self.ntfy_port, max_reply_chars=60)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        body = self._run_and_get_body(config)
        self.assertLessEqual(len(body), 60)

    def test_bot_level_max_reply_chars_overrides_global(self):
        config = make_config(self.ntfy_port, max_reply_chars=500)
        config["bots"]["betmen"]["max_reply_chars"] = 40
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 100)",
        ]
        body = self._run_and_get_body(config)
        self.assertLessEqual(len(body), 40)

    def test_default_max_reply_chars_when_unconfigured(self):
        config = make_config(self.ntfy_port)
        config["bots"]["betmen"]["argv"] = [
            sys.executable, "-c", "print('word ' * 2000)",
        ]
        body = self._run_and_get_body(config)
        self.assertLessEqual(len(body), bridge.DEFAULT_MAX_CHARS)


if __name__ == "__main__":
    unittest.main()
