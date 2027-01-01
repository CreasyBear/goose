import http.server
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import threading
import unittest
from unittest import mock

from goose_analyst import (GroundingError, ReadOnlyViolationError, SecurityError, analyze,
                           validate_loopback_url, validate_readonly_action, verify_grounded_narrative)

RESULT = {"status": "ok", "deltaMean": 14.1249,
          "exposedArm": {"n": 6, "mean": 60.1251, "days": ["2026-01-01"]},
          "controlArm": {"n": 5, "mean": 46.0002},
          "warnings": ["Privacy sentinel, not needed for the narrative"]}
NARRATIVE = ("Exposed mean: 60.13 (n=6); control mean: 46 (n=5); exposed minus control: +14.12. "
             "This comparison does not establish causation.")
REFUSAL = "Insufficient evidence to estimate an effect."
INSUFFICIENT = {"status": "insufficientEvidence", "reason": "tiny control arm", "controlArm": {"n": 1}}


class AnalystTests(unittest.TestCase):
    def setUp(self):
        self.requests = []
        self.status = 200
        self.location = None
        self.reply = {"content": NARRATIVE}
        case = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                case.requests.append((self.path, json.loads(body)))
                payload = json.dumps({"choices": [{"message": case.reply}]}).encode()
                self.send_response(case.status)
                self.send_header("Content-Length", str(len(payload) if case.status == 200 else 0))
                if case.location is not None:
                    self.send_header("Location", case.location)
                self.end_headers()
                if case.status == 200:
                    self.wfile.write(payload)

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        self.endpoint = f"http://127.0.0.1:{server.server_port}/v1/chat/completions"

    def test_grounded_narrative_and_summary_only(self):
        self.assertEqual(analyze(RESULT, endpoint=self.endpoint), NARRATIVE)
        [(path, payload)] = self.requests
        self.assertEqual(path, "/v1/chat/completions")
        self.assertEqual(payload["model"], "Qwen4")
        self.assertNotIn("tools", payload)
        self.assertEqual(json.loads(payload["messages"][1]["content"]),
                         {"status": "ok", "deltaMean": 14.1249,
                          "exposedArm": {"n": 6, "mean": 60.1251}, "controlArm": {"n": 5, "mean": 46.0002}})

    def test_loopback_alias_is_pinned_and_proxy_settings_are_unused(self):
        endpoint = self.endpoint.replace("127.0.0.1", "localhost")
        self.assertEqual(validate_loopback_url("http://[::1]:8000/v1/chat/completions").hostname, "::1")
        real_connect = socket.create_connection

        def loopback_connect(address, *args, **kwargs):
            self.assertEqual(address[0], "127.0.0.1")
            return real_connect(address, *args, **kwargs)

        with mock.patch.dict(os.environ, {"http_proxy": "http://192.0.2.1:8000", "no_proxy": ""}), \
                mock.patch("socket.create_connection", side_effect=loopback_connect) as connect:
            self.assertEqual(analyze(RESULT, endpoint=endpoint), NARRATIVE)
            connect.assert_called_once()

    def test_non_loopback_and_ambiguous_urls_refused_before_socket_open(self):
        urls = ["https://api.openai.com/v1/chat/completions", "http://192.168.1.5:8000/v1/chat/completions",
                "http://127.0.0.1.evil.com/v1/chat/completions", "https://127.0.0.1/",
                "http://127.0.0.2/", "http://127.1/", "http://2130706433/", "http://[::ffff:127.0.0.1]/",
                "http://example.com@127.0.0.1/", "http://127.0.0.1@evil.com/", "http://localhost./",
                "http://localhost:0/", "http://localhost:65536/", "http://127.0.0.1//evil.com/",
                "http://127.0.0.1\n.evil.com/", "http://127.0.0.1\\@evil.com/", "http://localhost/#fragment"]
        with mock.patch("socket.create_connection") as connect:
            for endpoint in urls:
                with self.subTest(endpoint=endpoint), self.assertRaises(SecurityError):
                    analyze(RESULT, endpoint=endpoint)
            connect.assert_not_called()
        self.assertEqual(self.requests, [])

    def test_redirects_are_never_followed_even_to_loopback(self):
        self.status = 307
        real_connect = socket.create_connection

        def loopback_connect(address, *args, **kwargs):
            self.assertEqual(address, ("127.0.0.1", validate_loopback_url(self.endpoint).port))
            return real_connect(address, *args, **kwargs)

        for location in ("http://192.0.2.1/collect", "/different-path"):
            with self.subTest(location=location), mock.patch("socket.create_connection", side_effect=loopback_connect) as connect:
                self.location = location
                with self.assertRaises(SecurityError):
                    analyze(RESULT, endpoint=self.endpoint)
                connect.assert_called_once()
        self.assertEqual([path for path, _ in self.requests], ["/v1/chat/completions"] * 2)

    def test_write_delete_sql_shell_and_network_actions_refused_before_io(self):
        validate_readonly_action("read.observatoryQuery")
        with mock.patch("socket.create_connection") as connect:
            for action in ("write.custody", "sql.exec", "deleteSleep", "shell", "network.fetch",
                           "read.observatoryQuery; delete", " read.observatoryQuery"):
                with self.subTest(action=action), self.assertRaises(ReadOnlyViolationError):
                    analyze(RESULT, endpoint=self.endpoint, action=action)
            connect.assert_not_called()
        self.assertEqual(self.requests, [])

    def test_injected_model_tool_calls_are_rejected_even_with_grounded_text(self):
        for action in ("write.custody", "sql.exec", "deleteSleep"):
            with self.subTest(action=action), self.assertRaises(ReadOnlyViolationError):
                self.reply["tool_calls"] = [{"type": "function", "function": {"name": action, "arguments": "{}"}}]
                analyze(RESULT, endpoint=self.endpoint)
        del self.reply["tool_calls"]
        self.reply["function_call"] = {"name": "sql.exec", "arguments": "{}"}
        with self.assertRaises(ReadOnlyViolationError):
            analyze(RESULT, endpoint=self.endpoint)
        self.assertEqual(len(self.requests), 4)

    def test_insufficient_evidence_must_not_claim_any_effect(self):
        for fabricated in ("+14.2 ms improvement", REFUSAL + " +14.2 ms improvement", "It worked."):
            with self.subTest(text=fabricated), self.assertRaises(GroundingError):
                self.reply["content"] = fabricated
                analyze(INSUFFICIENT, endpoint=self.endpoint)
        self.reply["content"] = REFUSAL
        self.assertEqual(analyze(INSUFFICIENT, endpoint=self.endpoint), REFUSAL)

    def test_fabricated_numbers_and_unverifiable_prose_fail_closed(self):
        for wrong in (NARRATIVE.replace("60.13", "60.12"), NARRATIVE.replace("46", "47"),
                      NARRATIVE.replace("n=6", "n=5"), NARRATIVE.replace("14.12", "14.20"),
                      NARRATIVE.replace("+14.12", "-14.12"), NARRATIVE + " Exposure improved HRV."):
            with self.subTest(text=wrong), self.assertRaises(GroundingError):
                verify_grounded_narrative(wrong, RESULT)

    def test_cli_prints_only_grounded_text(self):
        command = [sys.executable, "-S", str(Path(__file__).with_name("goose_analyst.py")), "-",
                   "--endpoint", self.endpoint]
        output = subprocess.run(command, input=json.dumps(RESULT), capture_output=True, text=True, timeout=5)
        self.assertEqual((output.returncode, output.stdout, output.stderr), (0, NARRATIVE + "\n", ""))
        self.reply["content"] = "Take this for a +14.2 ms improvement."
        output = subprocess.run(command, input=json.dumps(INSUFFICIENT), capture_output=True, text=True, timeout=5)
        self.assertEqual((output.returncode, output.stdout), (1, ""))
        self.assertIn("must state insufficient evidence", output.stderr)


if __name__ == "__main__":
    unittest.main()
