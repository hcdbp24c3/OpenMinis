#!/usr/bin/env python3
"""[T-coding-m13-mcp-test] Tests for probe.py, the one-shot MCP server test
behind Settings > MCP Integrations > Test.

Run: python3 test_probe.py   (stdlib unittest; the HTTP cases need httpx and
are skipped without it)

The probe is run the way the app runs it: as its own process, with the request
in MINIS_MCP_PROBE_REQUEST, and its marked stdout lines are parsed. STDIO
servers are small Python scripts; HTTP servers are a local http.server.
"""

import http.server
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest

_PKG = os.path.abspath(os.environ.get("MINIS_MCP_CLI_DIR") or os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
    "src", "android", "app", "src", "main", "assets", "default_mount",
    "usr", "local", "lib", "minis-mcp-cli"))

MARK = "@@MINIS-MCP-PROBE@@"

try:
    import httpx  # noqa: F401
    HAVE_HTTPX = True
except ImportError:
    HAVE_HTTPX = False

# Runs probe.main() with servers.json and the OAuth bridge dir redirected.
_LAUNCH = """
import sys
sys.path.insert(0, %(pkg)r)
from utils import config
config.CONFIG_DIR = %(dir)r
config.CONFIG_PATH = %(path)r
import transport.http as http_mod
http_mod.OAUTH_DIR = %(oauth)r
import probe
probe.main()
"""

GOOD_SERVER = r'''
import json, sys
for line in sys.stdin:
    msg = json.loads(line)
    method = msg.get("method")
    if "id" not in msg:
        continue
    if method == "initialize":
        result = {"protocolVersion": "2025-06-18",
                  "serverInfo": {"name": "fake", "version": "1.2.3"},
                  "capabilities": {"tools": {}, "prompts": {}, "resources": {}},
                  "instructions": "be nice"}
    elif method == "tools/list":
        result = {"tools": [{"name": "echo", "description": "Echo text",
                             "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}}}]}
    elif method == "prompts/list":
        result = {"prompts": [{"name": "p1", "description": "d", "arguments": [{"name": "a", "required": True}]}]}
    elif method == "resources/list":
        print(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32601, "message": "Method not found"}}), flush=True)
        continue
    elif method == "tools/call":
        import os
        text = msg["params"]["arguments"].get("text", "") + " " + os.environ.get("FAKE_KEY", "")
        result = {"content": [{"type": "text", "text": text}], "isError": False}
    else:
        result = {}
    print(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": result}), flush=True)
'''

CRASH_SERVER = r'''
import sys
sys.stderr.write("boom: missing API key sk-secret-12345678\n")
sys.stderr.flush()
sys.exit(3)
'''

SILENT_SERVER = r'''
import time
time.sleep(600)
'''


class ProbeHarness(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = self.tmp.name
        self.config_path = os.path.join(self.dir, "servers.json")
        self.servers = {}

    def tearDown(self):
        self.tmp.cleanup()

    def script(self, name, body):
        path = os.path.join(self.dir, name)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(body)
        return path

    def write_config(self):
        with open(self.config_path, "w", encoding="utf-8") as handle:
            json.dump({"mcpServers": self.servers}, handle)

    def start(self, request, extra_env=None):
        self.write_config()
        env = dict(os.environ)
        env["MINIS_MCP_PROBE_REQUEST"] = json.dumps(request)
        # The machine's own proxy settings must not decide a test's outcome.
        for key in list(env):
            if key.lower() in ("minis_mcp_proxy", "http_proxy", "https_proxy", "all_proxy", "no_proxy"):
                del env[key]
        env.update(extra_env or {})
        code = _LAUNCH % {"pkg": _PKG, "dir": self.dir, "path": self.config_path,
                          "oauth": os.path.join(self.dir, "oauth")}
        return subprocess.Popen([sys.executable, "-c", code], env=env, stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)

    def run_probe(self, request, extra_env=None, timeout=60):
        proc = self.start(request, extra_env)
        out, _ = proc.communicate(timeout=timeout)
        return self.parse(out)

    def parse(self, out):
        progress = []
        results = []
        for line in out.splitlines():
            if not line.startswith(MARK + " "):
                continue
            kind, payload = line[len(MARK) + 1:].split(" ", 1)
            if kind == "P":
                progress.append(json.loads(payload)["step"])
            elif kind == "R":
                results.append(json.loads(payload))
        self.assertEqual(1, len(results), "exactly one result line, got: %r" % out)
        return results[0], progress

    def steps(self, result):
        return [(s["id"], s["ok"]) for s in result["steps"]]


class StdioProbeTest(ProbeHarness):
    def test_full_test_run(self):
        self.servers["fake"] = {"command": sys.executable, "args": [self.script("good.py", GOOD_SERVER)]}
        result, progress = self.run_probe({"server": "fake", "mode": "test"})
        self.assertEqual("ok", result["status"])
        self.assertEqual("stdio", result["transport"])
        self.assertTrue(result["enabled"])
        self.assertEqual([("start", True), ("initialize", True), ("tools", True),
                          ("resources", False), ("prompts", True)], self.steps(result))
        self.assertTrue(result["partial"], "an optional step failed")
        self.assertEqual("fake", result["init"]["server_name"])
        self.assertEqual("1.2.3", result["init"]["server_version"])
        self.assertEqual("2025-06-18", result["init"]["protocol_version"])
        self.assertEqual(["prompts", "resources", "tools"], result["init"]["capabilities"])
        self.assertEqual("be nice", result["init"]["instructions"])
        self.assertEqual(1, result["tools_total"])
        self.assertEqual("echo", result["tools"][0]["name"])
        self.assertEqual("object", result["tools"][0]["input_schema"]["type"])
        self.assertEqual("p1", result["prompts"][0]["name"])
        self.assertEqual([{"name": "a", "required": True}], result["prompts"][0]["arguments"])
        self.assertEqual("MCP_ERROR", result["steps"][3]["error"]["code"])
        self.assertEqual(60, result["startup_timeout"])
        self.assertIn("initialize", progress)
        self.assertIn("tools", progress)

    def test_disabled_server_is_still_tested_and_reported(self):
        self.servers["fake"] = {"command": sys.executable, "args": [self.script("good.py", GOOD_SERVER)],
                                "enabled": False}
        result, _ = self.run_probe({"server": "fake"})
        self.assertEqual("ok", result["status"])
        self.assertFalse(result["enabled"])

    def test_call_mode_and_secret_scrubbing(self):
        self.servers["fake"] = {"command": sys.executable, "args": [self.script("good.py", GOOD_SERVER)],
                                "env": {"FAKE_KEY": "$$REAL_KEY"}}
        result, _ = self.run_probe(
            {"server": "fake", "mode": "call", "tool": "echo", "args": {"text": "hi"}},
            extra_env={"REAL_KEY": "sk-secret-12345678"})
        self.assertEqual("ok", result["status"])
        self.assertEqual([("start", True), ("initialize", True), ("call", True)], self.steps(result))
        self.assertEqual("echo", result["call"]["tool"])
        self.assertFalse(result["call"]["is_error"])
        self.assertEqual("hi [redacted]", result["call"]["text"])
        self.assertNotIn("sk-secret-12345678", json.dumps(result))

    def test_process_exit_reports_code_and_scrubbed_stderr_tail(self):
        self.servers["bad"] = {"command": sys.executable, "args": [self.script("crash.py", CRASH_SERVER)],
                               "env": {"KEY": "sk-secret-12345678"}}
        result, _ = self.run_probe({"server": "bad"})
        self.assertEqual("failed", result["status"])
        self.assertEqual([("start", True), ("initialize", False)], self.steps(result))
        error = result["steps"][1]["error"]
        self.assertEqual("STDIO_CRASH", error["code"])
        self.assertEqual("exit", error["kind"])
        self.assertEqual(3, error["exit_code"])
        self.assertIn("boom: missing API key", result["stderr_tail"])
        self.assertIn("[redacted]", result["stderr_tail"])
        self.assertNotIn("sk-secret-12345678", json.dumps(result))

    def test_command_not_found(self):
        self.servers["nope"] = {"command": "/definitely/not/here-xyz"}
        result, _ = self.run_probe({"server": "nope"})
        self.assertEqual("failed", result["status"])
        self.assertEqual([("start", False)], self.steps(result))
        self.assertEqual("CONNECTION_ERROR", result["steps"][0]["error"]["code"])
        self.assertIn("command not found", result["steps"][0]["error"]["message"])

    def test_startup_timeout_is_the_servers_own(self):
        self.servers["slow"] = {"command": sys.executable, "args": [self.script("silent.py", SILENT_SERVER)],
                                "startupTimeoutSeconds": 1}
        started = time.time()
        result, _ = self.run_probe({"server": "slow"})
        self.assertEqual("failed", result["status"])
        error = result["steps"][-1]["error"]
        self.assertEqual("initialize", result["steps"][-1]["id"])
        self.assertEqual("TIMEOUT", error["code"])
        self.assertEqual(1, result["startup_timeout"])
        self.assertLess(time.time() - started, 40)

    def test_deadline_ends_a_hung_test(self):
        self.servers["slow"] = {"command": sys.executable, "args": [self.script("silent.py", SILENT_SERVER)]}
        result, _ = self.run_probe({"server": "slow", "deadline": 5})
        self.assertEqual("timeout", result["status"])
        self.assertEqual("TIMEOUT", result["steps"][-1]["error"]["code"])
        self.assertFalse(result["steps"][-1]["ok"])

    def test_cancel_file_ends_the_test(self):
        self.servers["slow"] = {"command": sys.executable, "args": [self.script("silent.py", SILENT_SERVER)]}
        cancel = os.path.join(self.dir, "cancel")
        proc = self.start({"server": "slow", "cancel_path": cancel})
        time.sleep(1.5)
        with open(cancel, "w") as handle:
            handle.write("x")
        out, _ = proc.communicate(timeout=40)
        result, _ = self.parse(out)
        self.assertEqual("cancelled", result["status"])

    def test_unknown_server(self):
        result, _ = self.run_probe({"server": "ghost"})
        self.assertEqual("failed", result["status"])
        self.assertEqual("NOT_FOUND", result["steps"][0]["error"]["code"])

    def test_missing_request(self):
        result, _ = self.run_probe({})
        self.assertEqual("failed", result["status"])
        self.assertEqual("PARSE_ERROR", result["steps"][0]["error"]["code"])


class _Handler(http.server.BaseHTTPRequestHandler):
    behaviour = "ok"
    seen_auth = []

    def log_message(self, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(length) or b"{}")
        type(self).seen_auth.append(self.headers.get("Authorization"))
        mode = type(self).behaviour
        if mode == "401":
            return self._send(401, "text/plain", b"token abc-secret-token-123 rejected")
        if mode == "html":
            return self._send(200, "text/html", b"<html>login</html>")
        if "id" not in body:
            return self._send(202, "application/json", b"")
        method = body.get("method")
        if method == "initialize":
            result = {"protocolVersion": "2025-03-26", "serverInfo": {"name": "web", "version": "9"},
                      "capabilities": {"tools": {}}}
        elif method == "tools/list":
            result = {"tools": [{"name": "t1", "description": "one"}, {"name": "t2"}], "nextCursor": "more"}
        else:
            result = {}
        payload = json.dumps({"jsonrpc": "2.0", "id": body["id"], "result": result})
        if mode == "sse":
            return self._send(200, "text/event-stream", ("event: message\ndata: %s\n\n" % payload).encode())
        return self._send(200, "application/json", payload.encode())

    def _send(self, status, ctype, data):
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


@unittest.skipUnless(HAVE_HTTPX, "httpx is not installed")
class HttpProbeTest(ProbeHarness):
    def setUp(self):
        super().setUp()
        _Handler.behaviour = "ok"
        _Handler.seen_auth = []
        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.servers["web"] = {"url": "http://127.0.0.1:%d/mcp" % self.port,
                               "headers": {"Authorization": "Bearer $$WEB_TOKEN"}}
        self.env = {"WEB_TOKEN": "abc-secret-token-123"}

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        super().tearDown()

    def test_json_server(self):
        result, _ = self.run_probe({"server": "web"}, self.env)
        self.assertEqual("ok", result["status"])
        self.assertEqual("http", result["transport"])
        self.assertEqual([("initialize", True), ("tools", True)], self.steps(result))
        self.assertEqual("web", result["init"]["server_name"])
        self.assertEqual(2, result["tools_total"])
        self.assertTrue(result["tools_more"])
        self.assertFalse(result["via_proxy"])
        self.assertFalse(result["oauth"])
        self.assertEqual("Bearer abc-secret-token-123", _Handler.seen_auth[0], "the real header is sent")
        self.assertNotIn("abc-secret-token-123", json.dumps(result))

    def test_sse_framed_server(self):
        _Handler.behaviour = "sse"
        result, _ = self.run_probe({"server": "web"}, self.env)
        self.assertEqual("ok", result["status"])
        self.assertEqual(2, result["tools_total"])

    def test_401_is_reported_with_status_and_without_the_token(self):
        _Handler.behaviour = "401"
        result, _ = self.run_probe({"server": "web"}, self.env)
        self.assertEqual("failed", result["status"])
        error = result["steps"][0]["error"]
        self.assertEqual("CONNECTION_ERROR", error["code"])
        self.assertEqual(401, error["http_status"])
        self.assertIn("[redacted]", error["message"])
        self.assertNotIn("abc-secret-token-123", json.dumps(result))

    def test_html_instead_of_json(self):
        _Handler.behaviour = "html"
        result, _ = self.run_probe({"server": "web"}, self.env)
        self.assertEqual("failed", result["status"])
        self.assertEqual("PARSE_ERROR", result["steps"][0]["error"]["code"])

    def test_connection_refused(self):
        self.servers["web"]["url"] = "http://127.0.0.1:1/mcp"
        result, _ = self.run_probe({"server": "web"}, self.env)
        error = result["steps"][0]["error"]
        self.assertEqual("failed", result["status"])
        self.assertEqual("CONNECTION_ERROR", error["code"])
        self.assertEqual("refused", error["kind"])

    def test_oauth_server_without_a_token(self):
        self.servers["web"]["oauth"] = {"clientId": "c"}
        result, _ = self.run_probe({"server": "web"}, self.env)
        self.assertEqual("failed", result["status"])
        self.assertTrue(result["oauth"])
        self.assertEqual("AUTH_REQUIRED", result["steps"][0]["error"]["code"])
        self.assertEqual([], _Handler.seen_auth, "nothing is sent without a token")

    def test_unset_variable_is_a_warning(self):
        # Whatever the server then makes of an empty credential, the cause is named.
        result, _ = self.run_probe({"server": "web"}, {})
        self.assertTrue(any("WEB_TOKEN" in line for line in result.get("warnings", [])))


class ErrorKindTest(unittest.TestCase):
    """The hint the app's classifier gets, from the exception chain the client
    code flattens into one CONNECTION_ERROR string."""

    @classmethod
    def setUpClass(cls):
        sys.path.insert(0, _PKG)
        import probe
        cls.probe = probe

    def wrapped(self, inner):
        try:
            try:
                raise inner
            except Exception as exc:
                raise RuntimeError("ConnectError") from exc
        except RuntimeError as outer:
            try:
                raise self.probe.ProbeFailure("CONNECTION_ERROR", str(outer))
            except self.probe.ProbeFailure as top:
                return top

    def test_kinds(self):
        import socket
        import ssl
        kind = self.probe._kind_of
        self.assertEqual("dns", kind(self.wrapped(socket.gaierror(-2, "Name does not resolve"))))
        self.assertEqual("refused", kind(self.wrapped(ConnectionRefusedError(111, "Connection refused"))))
        self.assertEqual("reset", kind(self.wrapped(ConnectionResetError(104, "Connection reset by peer"))))
        self.assertEqual("tls", kind(self.wrapped(ssl.SSLCertVerificationError("certificate verify failed"))))
        self.assertEqual("unreachable", kind(self.wrapped(OSError(101, "Network unreachable"))))
        self.assertEqual("timeout", kind(self.wrapped(socket.timeout("timed out"))))
        self.assertIsNone(kind(self.probe.ProbeFailure("MCP_ERROR", "Method not found")))

    def test_describe_reads_the_http_status(self):
        error = self.probe._describe(self.probe.ProbeFailure("CONNECTION_ERROR", "HTTP 403: nope"))
        self.assertEqual(403, error["http_status"])
        self.assertEqual("CONNECTION_ERROR", error["code"])
        plain = self.probe._describe(ValueError("x"))
        self.assertEqual("PROBE_ERROR", plain["code"])
        self.assertNotIn("http_status", plain)

    def test_scrub_only_touches_strings(self):
        scrubbed = self.probe._scrub(
            {"a": ["x secret-value-1 y", 5, True, None], "secret-value-1": {"b": "secret-value-1"}},
            ["secret-value-1"])
        self.assertEqual({"a": ["x [redacted] y", 5, True, None], "secret-value-1": {"b": "[redacted]"}}, scrubbed)


if __name__ == "__main__":
    unittest.main()
