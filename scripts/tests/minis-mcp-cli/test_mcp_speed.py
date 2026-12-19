#!/usr/bin/env python3
"""[T-mcp-speed] MCP connect-speed regressions.

Run: python3 test_mcp_speed.py   (stdlib unittest + httpx MockTransport)

Device verdict (2026-12-19): adding https://mcp.context7.com/mcp over HTTP
took >12s. Root causes pinned here:

  * every HTTP request built a throwaway httpx client (fresh DNS+TCP+TLS
    per JSON-RPC call) -> one pooled client per transport, reused;
  * a connect error on a stale keep-alive socket surfaced immediately ->
    one retry on a fresh pool (request never reached the server);
  * tools/list ignored nextCursor -> pagination followed;
  * MCPPool.get() created sessions inside the pool lock, so one slow
    STDIO start blocked every other server -> creation outside the lock,
    parallel connects really are parallel;
  * tools cache had no age -> stale-while-revalidate can serve + refresh.
"""

import json
import os
import sys
import threading
import time
import unittest

_PKG = os.environ.get("MINIS_MCP_CLI_DIR") or os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
    "src", "android", "app", "src", "main", "assets", "default_mount",
    "usr", "local", "lib", "minis-mcp-cli")
sys.path.insert(0, os.path.abspath(_PKG))

import httpx  # noqa: E402

import transport.http as http_mod  # noqa: E402
from transport.http import HTTPTransport  # noqa: E402


class CountingClientFactory:
    """Swap httpx.Client for a MockTransport-bound factory, counting builds."""

    def __init__(self, handler):
        self.handler = handler
        self.created = 0
        self._orig = httpx.Client

    def __enter__(self):
        orig, handler, outer = self._orig, self.handler, self

        def factory(**kwargs):
            outer.created += 1
            kwargs.pop("proxy", None)
            kwargs.pop("proxies", None)
            return orig(transport=httpx.MockTransport(handler), **kwargs)

        http_mod.httpx = httpx
        httpx.Client = factory
        return self

    def __exit__(self, *exc):
        httpx.Client = self._orig
        return False


def rpc_result(body, result):
    return httpx.Response(
        200, headers={"content-type": "application/json"},
        text=json.dumps({"jsonrpc": "2.0", "id": body.get("id"),
                         "result": result}))


class PooledClientTests(unittest.TestCase):
    def test_one_client_for_whole_handshake_and_calls(self):
        calls = []

        def handler(request):
            body = json.loads(request.content.decode())
            calls.append(body["method"])
            if body["method"] == "notifications/initialized":
                return httpx.Response(202, text="")
            if body["method"] == "tools/list":
                return rpc_result(body, {"tools": [{"name": "a"}]})
            return rpc_result(body, {"ok": True})

        with CountingClientFactory(handler) as factory:
            t = HTTPTransport({"url": "https://example.test/mcp"}, "s")
            t.list_tools()
            t.call_tool("a", {})
            t.ping()
            self.assertEqual(factory.created, 1,
                             "pooled client must be built once, got %d"
                             % factory.created)
            t.close()
            t.list_tools()  # after close, a fresh pool is built
            self.assertEqual(factory.created, 2)
        self.assertEqual(calls.count("initialize"), 1)

    def test_connect_error_retries_once_on_fresh_pool(self):
        attempts = {"n": 0}

        def handler(request):
            body = json.loads(request.content.decode())
            if body["method"] == "initialize":
                attempts["n"] += 1
                if attempts["n"] == 1:
                    raise httpx.ConnectError("stale socket", request=request)
                return rpc_result(body, {"protocolVersion": "2025-06-18"})
            if body["method"] == "notifications/initialized":
                return httpx.Response(202, text="")
            return rpc_result(body, {"tools": []})

        with CountingClientFactory(handler) as factory:
            t = HTTPTransport({"url": "https://example.test/mcp"}, "s")
            self.assertEqual(t.list_tools(), [])
            # First pool dropped after the connect error, second built.
            self.assertEqual(factory.created, 2)

    def test_tools_list_follows_next_cursor(self):
        pages = {
            None: ([{"name": "a"}], "c1"),
            "c1": ([{"name": "b"}], "c2"),
            "c2": ([{"name": "c"}], None),
        }

        def handler(request):
            body = json.loads(request.content.decode())
            if body["method"] == "notifications/initialized":
                return httpx.Response(202, text="")
            if body["method"] == "tools/list":
                cursor = (body.get("params") or {}).get("cursor")
                tools, nxt = pages[cursor]
                result = {"tools": tools}
                if nxt:
                    result["nextCursor"] = nxt
                return rpc_result(body, result)
            return rpc_result(body, {})

        with CountingClientFactory(handler):
            t = HTTPTransport({"url": "https://example.test/mcp"}, "s")
            names = [tool["name"] for tool in t.list_tools()]
        self.assertEqual(names, ["a", "b", "c"])

    def test_httpx_not_imported_at_module_load(self):
        # The CLI imports transport.http for MCPError on every invocation;
        # httpx itself must stay unloaded until first HTTP use. (In this
        # process httpx IS loaded by the test, so pin the mechanism: the
        # module global starts as the lazy sentinel in a fresh interpreter
        # is covered by test_httpx_late_install on the iOS copy; here we
        # pin that _load_httpx is the only loader and is idempotent.)
        self.assertIs(http_mod._load_httpx(), httpx)
        self.assertIs(http_mod._load_httpx(), httpx)


class ParallelPoolCreationTests(unittest.TestCase):
    def test_slow_stdio_start_does_not_block_other_server(self):
        import daemon as daemon_mod
        from utils import config

        pool = daemon_mod.MCPPool(on_empty=lambda: None)
        started = threading.Event()
        release = threading.Event()

        class SlowSession:
            inflight = 0
            tools_changed = False

            def __init__(self):
                self.last_activity = time.time()

            def is_alive(self):
                return True

            def stop(self):
                pass

        def fake_make(name, cfg):
            if name == "slow":
                started.set()
                release.wait(5)
            return SlowSession()

        orig_make = pool._make_session
        orig_get_server = config.get_server
        orig_is_stdio = config.is_stdio
        pool._make_session = fake_make
        config.get_server = lambda name: {"command": "x", "enabled": True}
        config.is_stdio = lambda cfg: True
        try:
            slow_thread = threading.Thread(
                target=lambda: pool.get("slow"), daemon=True)
            slow_thread.start()
            self.assertTrue(started.wait(2), "slow creation never started")
            # While "slow" is still starting, another server must connect
            # without waiting for it (the old pool-lock creation blocked).
            t0 = time.time()
            fast = pool.get("fast")
            self.assertIsNotNone(fast)
            self.assertLess(time.time() - t0, 1.0)
            # A warm-server lookup is also unblocked.
            self.assertIs(pool.get("fast"), fast)
        finally:
            release.set()
            slow_thread.join(2)
            pool._make_session = orig_make
            config.get_server = orig_get_server
            config.is_stdio = orig_is_stdio


class ToolcacheAgeTests(unittest.TestCase):
    def test_load_with_age(self):
        import tempfile
        from utils import config, toolcache
        tmp = tempfile.mkdtemp(prefix="mcp-speed-cache-")
        saved = config.CONFIG_DIR
        config.CONFIG_DIR = tmp
        self.addCleanup(setattr, config, "CONFIG_DIR", saved)
        cfg = {"url": "https://example.test/mcp"}
        now = time.time()
        self.assertTrue(toolcache.save_tools("speed-test", cfg,
                                             [{"name": "a"}], now=now - 7200))
        try:
            tools, age = toolcache.load_tools_with_age(
                "speed-test", cfg, now=now)
            self.assertEqual(tools, [{"name": "a"}])
            self.assertAlmostEqual(age, 7200, delta=2)
            # Past the hard TTL: a miss, as before.
            tools, age = toolcache.load_tools_with_age(
                "speed-test", cfg, now=now + toolcache.ttl_seconds())
            self.assertIsNone(tools)
        finally:
            toolcache.drop_tools("speed-test")


if __name__ == "__main__":
    unittest.main(verbosity=2)
