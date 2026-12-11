#!/usr/bin/env python3
"""Tests for the compact, low-token output [T-coding-m15-mcp-tokens].

Run: python3 test_compact_output.py  (stdlib unittest, no deps)

Three layers:
  * utils/compact.py, pure: catalogue, schema minification, JSON whitespace
    stripping, result rendering, the output cap, key=value coercion;
  * utils/toolcache.py against a temp directory: tools cache (config key, TTL,
    drop), tool switches, result files;
  * the daemon's request handler and the CLI commands against a real fake
    STDIO server: `tools` is answered from the cache without re-listing or
    restarting the server, notifications/tools/list_changed drops it,
    key=value arguments reach the server typed, a switched-off tool is neither
    listed nor callable, and --json still prints what the commands printed
    before.
"""

import io
import json
import os
import shutil
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

_PKG = os.environ.get("MINIS_MCP_CLI_DIR") or os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
    "src", "android", "app", "src", "main", "assets", "default_mount",
    "usr", "local", "lib", "minis-mcp-cli")
sys.path.insert(0, os.path.abspath(_PKG))

from utils import config  # noqa: E402
from utils import compact  # noqa: E402
from utils import toolcache  # noqa: E402
import daemon  # noqa: E402
import main  # noqa: E402

FAKE_SERVER = r'''
import json, sys
rpc_log = sys.argv[1]
tools = [
    {"name": "get_item", "title": "Get item", "description": "Get one item by number. Second sentence.",
     "inputSchema": {"$schema": "http://json-schema.org/draft-07/schema#", "type": "object",
                     "properties": {"number": {"type": "integer", "description": "Item number"},
                                    "deep": {"type": "boolean"}, "tags": {"type": "array", "items": {"type": "string"}},
                                    "note": {"type": "string"}},
                     "required": ["number"], "additionalProperties": False}},
    {"name": "delete_item", "description": "Delete one item.",
     "inputSchema": {"type": "object", "properties": {"number": {"type": "integer"}}, "required": ["number"]}},
]
for line in sys.stdin:
    msg = json.loads(line)
    if "id" not in msg:
        continue
    method = msg.get("method")
    with open(rpc_log, "a") as f:
        f.write(method + "\n")
    if method == "initialize":
        result = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {"listChanged": True}},
                  "serverInfo": {"name": "fake"}}
    elif method == "tools/list":
        result = {"tools": tools}
    elif method == "tools/call":
        params = msg["params"]
        args = params["arguments"]
        if params["name"] == "grow":
            tools.append({"name": "new_tool", "description": "Added later."})
            sys.stdout.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/tools/list_changed"}) + "\n")
            result = {"content": [{"type": "text", "text": "grown"}]}
        elif params["name"] == "get_item":
            result = {"content": [{"type": "text", "text": json.dumps({"args": args}, indent=2)}]}
        elif params["name"] == "fail":
            result = {"content": [{"type": "text", "text": "it broke"}], "isError": True}
        else:
            sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": msg["id"],
                                         "error": {"code": -32602, "message": "Unknown tool: " + params["name"]}}) + "\n")
            sys.stdout.flush()
            continue
    else:
        result = {}
    sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": result}) + "\n")
    sys.stdout.flush()
'''


def tool(name, desc="", props=None, required=None):
    return {"name": name, "description": desc,
            "inputSchema": {"type": "object", "properties": props or {}, "required": required or []}}


class CatalogueTests(unittest.TestCase):
    def test_one_line_per_tool_sorted_with_required_marks(self):
        tools = [tool("zeta", "Last one."),
                 tool("alpha", "Find things by name. More detail that is not needed here.",
                      {"q": {"type": "string"}, "page": {"type": "number"}}, ["q"])]
        text = compact.catalogue("srv", tools)
        lines = text.split("\n")
        self.assertEqual(3, len(lines))
        self.assertTrue(lines[0].startswith("srv: 2 tools."))
        self.assertIn("minis-mcp-cli schema srv <tool>", lines[0])
        self.assertEqual("alpha(q*, page) - Find things by name.", lines[1])
        self.assertEqual("zeta() - Last one.", lines[2])

    def test_same_tools_in_another_order_give_the_same_bytes(self):
        tools = [tool("b", "B."), tool("a", "A."), tool("c", "C.")]
        self.assertEqual(compact.catalogue("s", tools), compact.catalogue("s", list(reversed(tools))))

    def test_required_arguments_come_first_and_long_lists_are_counted(self):
        props = {("p%d" % i): {"type": "string"} for i in range(12)}
        sig = compact.signature(tool("t", "", props, ["p11"]))
        self.assertTrue(sig.startswith("t(p11*, p0, "))
        self.assertTrue(sig.endswith(", +4)"))

    def test_description_is_capped(self):
        text = compact.catalogue("s", [tool("t", "x" * 500)])
        self.assertLessEqual(len(text.split("\n")[1]), len("t() - ") + compact.DESC_CAP)
        self.assertTrue(text.endswith("…"))

    def test_hard_cap_lists_the_rest_by_name(self):
        tools = [tool("tool_%03d" % i, "Does thing number %d with a fairly long summary sentence" % i,
                      {"a": {}, "b": {}}, ["a"]) for i in range(300)]
        text = compact.catalogue("big", tools)
        self.assertLessEqual(len(text), compact.CATALOGUE_MAX_CHARS + 300 * 10 + 200)
        self.assertIn("More (names only): ", text)
        self.assertIn("tool_299", text)
        self.assertIn("Filter: minis-mcp-cli tools big <keyword>", text)
        for i in range(300):
            self.assertIn("tool_%03d" % i, text)

    def test_keyword_filter_ranks_name_hits_first(self):
        tools = [tool("list_issues", "List issues."), tool("get_file", "Read a file, e.g. an issue template."),
                 tool("create_branch", "Create a branch.")]
        text = compact.catalogue("s", tools, ["issue"])
        lines = text.split("\n")
        self.assertIn("2 match issue", lines[0])
        self.assertTrue(lines[1].startswith("list_issues("))
        self.assertTrue(lines[2].startswith("get_file("))
        self.assertNotIn("create_branch", text)

    def test_filter_without_hits_says_so(self):
        text = compact.catalogue("s", [tool("a", "A.")], ["zzz"])
        self.assertIn("No tool matches", text)

    def test_hidden_count_is_reported(self):
        visible, hidden = compact.without_disabled([tool("a"), tool("b"), tool("c")], {"b", "x"})
        self.assertEqual((["a", "c"], 1), ([t["name"] for t in visible], hidden))
        self.assertIn("(1 switched off in Settings)", compact.catalogue("s", visible, None, hidden))

    def test_tools_without_a_name_or_schema_do_not_break_it(self):
        text = compact.catalogue("s", [{"description": "no name"}, {"name": "bare"}, "junk"])
        self.assertEqual(["s: 1 tool. * = required. Arguments: minis-mcp-cli schema s <tool>", "bare()"],
                         text.split("\n"))


class MinifyTests(unittest.TestCase):
    SCHEMA = {
        "$schema": "http://json-schema.org/draft-07/schema#",
        "type": "object",
        "title": "Args",
        "additionalProperties": False,
        "required": ["owner"],
        "properties": {
            "owner": {"type": "string", "title": "Owner", "description": "Repo   owner\n (user or org)"},
            "state": {"type": "string", "enum": ["open", "closed"], "default": "open", "examples": ["open"]},
            "title": {"type": "string", "title": "Issue headline", "minLength": 1},
            "examples": {"type": "array", "items": {"type": "integer", "minimum": 0, "$comment": "x"}},
            "extra": {"type": "object", "additionalProperties": {"type": "string"}},
            "limit": {"anyOf": [{"type": "integer", "maximum": 100}, {"type": "null"}], "required": []},
            "meta": {"const": {"title": "keep", "examples": [1]}, "default": {"$schema": "keep"}},
        },
    }

    def test_noise_goes_meaning_stays(self):
        out = compact.minify_schema(self.SCHEMA)
        self.assertNotIn("$schema", out)
        self.assertNotIn("additionalProperties", out)
        self.assertEqual(["owner"], out["required"])
        self.assertEqual("object", out["type"])
        props = out["properties"]
        self.assertEqual(["owner", "state", "title", "examples", "extra", "limit", "meta"], list(props.keys()))
        self.assertEqual({"type": "string", "description": "Repo owner (user or org)"}, props["owner"])
        self.assertEqual({"type": "string", "enum": ["open", "closed"], "default": "open"}, props["state"])
        # A property NAMED title / examples is data, not an annotation.
        self.assertEqual({"type": "string", "title": "Issue headline", "minLength": 1}, props["title"])
        self.assertEqual({"type": "array", "items": {"type": "integer", "minimum": 0}}, props["examples"])
        # additionalProperties with a schema is a real constraint.
        self.assertEqual({"type": "object", "additionalProperties": {"type": "string"}}, props["extra"])
        self.assertEqual({"anyOf": [{"type": "integer", "maximum": 100}, {"type": "null"}]}, props["limit"])
        # Values of const / default are never rewritten.
        self.assertEqual({"const": {"title": "keep", "examples": [1]}, "default": {"$schema": "keep"}}, props["meta"])

    def test_input_is_not_modified(self):
        before = json.dumps(self.SCHEMA, sort_keys=True)
        compact.minify_schema(self.SCHEMA)
        self.assertEqual(before, json.dumps(self.SCHEMA, sort_keys=True))

    def test_describe_tool_is_two_lines(self):
        text = compact.describe_tool({"name": "t", "description": "Line one.\nLine two.",
                                      "inputSchema": {"type": "object", "properties": {"a": {"type": "string"}}}})
        self.assertEqual('t - Line one. Line two.\nargs: {"type":"object","properties":{"a":{"type":"string"}}}', text)
        self.assertEqual("t\nargs: (none declared)", compact.describe_tool({"name": "t"}))


class JsonWhitespaceTests(unittest.TestCase):
    def test_only_whitespace_between_tokens_is_removed(self):
        text = '{\n  "a": "x  y\\n \\" z",\n  "n": 1.50,\n  "big": 12345678901234567890,\n  "e": 1E5,\n  "l": [ 1, 2 ]\n}'
        self.assertEqual('{"a":"x  y\\n \\" z","n":1.50,"big":12345678901234567890,"e":1E5,"l":[1,2]}',
                         compact.strip_json_whitespace(text))

    def test_result_parses_to_the_same_value(self):
        value = {"k": [1, {"s": "a\tb \\ \" c", "u": "é ✓"}, None, True], "t": "  spaced  "}
        pretty = json.dumps(value, indent=4, ensure_ascii=False)
        out = compact.strip_json_whitespace(pretty)
        self.assertEqual(value, json.loads(out))
        self.assertLess(len(out), len(pretty))

    def test_non_json_is_left_alone(self):
        for text in ("plain text", "{not json}", "[1, 2", "42", '"str"', "", "{"):
            self.assertIsNone(compact.strip_json_whitespace(text), text)


class RenderTests(unittest.TestCase):
    def test_text_is_printed_as_sent_not_escaped(self):
        text, err = compact.render_result({"content": [{"type": "text", "text": 'say "hi"\nline 2'}]})
        self.assertEqual(('say "hi"\nline 2', False), (text, err))

    def test_json_text_loses_indentation_unless_raw(self):
        pretty = json.dumps({"a": [1, 2]}, indent=2)
        self.assertEqual('{"a":[1,2]}', compact.render_result({"content": [{"type": "text", "text": pretty}]})[0])
        self.assertEqual(pretty, compact.render_result({"content": [{"type": "text", "text": pretty}]}, raw=True)[0])

    def test_tool_error_is_marked(self):
        text, err = compact.render_result({"content": [{"type": "text", "text": "nope"}], "isError": True})
        self.assertEqual(("ERROR: nope", True), (text, err))

    def test_image_is_saved_not_printed(self):
        saved = []
        text, _ = compact.render_result(
            {"content": [{"type": "image", "mimeType": "image/png", "data": "QUJD" * 100},
                         {"type": "text", "text": "caption"}]},
            save_blob=lambda kind, mime, data: saved.append((kind, mime, len(data))) or "/tmp/x.png")
        self.assertEqual([("image", "image/png", 400)], saved)
        self.assertEqual("[image image/png, about 300 bytes, saved to /tmp/x.png]\ncaption", text)
        self.assertNotIn("QUJD", text)

    def test_image_without_a_saver_is_still_not_printed(self):
        text, _ = compact.render_result({"content": [{"type": "image", "mimeType": "image/png", "data": "QUJD"}]})
        self.assertEqual("[image image/png, about 3 bytes, not shown]", text)

    def test_structured_content_only_when_there_is_no_text(self):
        both = {"content": [{"type": "text", "text": '{"a":1}'}], "structuredContent": {"a": 1}}
        self.assertEqual('{"a":1}', compact.render_result(both)[0])
        only = {"content": [], "structuredContent": {"a": 1}}
        self.assertEqual('{"a":1}', compact.render_result(only)[0])

    def test_resources_and_unknown_parts(self):
        text, _ = compact.render_result({"content": [
            {"type": "resource", "resource": {"uri": "file:///a", "text": "body"}},
            {"type": "resource_link", "uri": "file:///b", "name": "b"},
            {"type": "odd", "x": 1}]})
        self.assertEqual('body\n[resource link file:///b b]\n{"type":"odd","x":1}', text)

    def test_empty_and_missing_results(self):
        self.assertEqual(("(no content)", False), compact.render_result(None))
        self.assertEqual(("(no content)", False), compact.render_result({"content": []}))
        self.assertEqual(("(no content)", False), compact.render_result({}))


class CapTests(unittest.TestCase):
    def test_short_text_is_untouched(self):
        self.assertEqual("abc", compact.cap_output("abc", 10, lambda t: self.fail("must not save")))
        self.assertEqual("x" * 50, compact.cap_output("x" * 50, 0))

    def test_long_text_is_cut_at_a_line_and_saved_whole(self):
        text = "\n".join("line %04d" % i for i in range(1000))
        saved = []
        out = compact.cap_output(text, 2000, lambda t: saved.append(t) or "/tmp/full.txt")
        self.assertEqual([text], saved)
        head, marker = out.rsplit("\n", 1)
        self.assertTrue(text.startswith(head))
        self.assertTrue(head.endswith("line %04d" % (len(head.split("\n")) - 1)))
        self.assertLessEqual(len(head), 2000)
        self.assertIn("[cut: %d of %d characters shown. Full result: /tmp/full.txt" % (len(head), len(text)), marker)

    def test_marker_when_the_file_could_not_be_written(self):
        out = compact.cap_output("y" * 5000, 1000, lambda t: None)
        self.assertIn("[cut: 1000 of 5000 characters shown. Narrow the request", out)

    def test_limit_resolution(self):
        self.assertEqual(compact.DEFAULT_MAX_OUTPUT_CHARS, compact.resolve_max_output(None, {}))
        self.assertEqual(500, compact.resolve_max_output("500", {compact.MAX_OUTPUT_ENV: "9"}))
        self.assertEqual(9, compact.resolve_max_output(None, {compact.MAX_OUTPUT_ENV: "9"}))
        self.assertEqual(0, compact.resolve_max_output("0", {}))
        self.assertEqual(compact.DEFAULT_MAX_OUTPUT_CHARS, compact.resolve_max_output("abc", {compact.MAX_OUTPUT_ENV: "-4"}))


class CoerceTests(unittest.TestCase):
    TOOL = {"name": "t", "inputSchema": {"type": "object", "properties": {
        "n": {"type": "integer"}, "f": {"type": "number"}, "b": {"type": "boolean"},
        "s": {"type": "string"}, "tags": {"type": "array", "items": {"type": "string"}},
        "ids": {"type": "array", "items": {"type": "integer"}}, "o": {"type": "object"},
        "maybe": {"type": ["integer", "null"]}, "any": {}}}}

    def coerce(self, **kv):
        return compact.coerce_args(dict(kv), list(kv.keys()), self.TOOL)

    def test_values_take_the_declared_type(self):
        self.assertEqual({"n": 7, "f": 1.5, "b": True, "s": "7", "tags": ["a", "b"], "ids": [1, 2],
                          "o": {"k": 1}, "maybe": None, "any": "5"},
                         self.coerce(n="7", f="1.5", b="TRUE", s="7", tags="a, b", ids="[1, 2]",
                                     o='{"k": 1}', maybe="null", any="5"))

    def test_number_keeps_integers_whole(self):
        self.assertEqual({"f": 3}, self.coerce(f="3"))
        self.assertIsInstance(self.coerce(f="3")["f"], int)

    def test_unparseable_values_stay_strings(self):
        self.assertEqual({"n": "seven", "b": "yes", "o": "{bad", "f": "nan"},
                         self.coerce(n="seven", b="yes", o="{bad", f="nan"))

    def test_only_key_value_keys_are_touched(self):
        out = compact.coerce_args({"n": "7", "f": "2"}, ["f"], self.TOOL)
        self.assertEqual({"n": "7", "f": 2}, out)

    def test_unknown_argument_and_missing_schema(self):
        self.assertEqual({"zzz": "1"}, self.coerce(zzz="1"))
        self.assertEqual({"n": "1"}, compact.coerce_args({"n": "1"}, ["n"], {"name": "t"}))
        self.assertEqual({"n": "1"}, compact.coerce_args({"n": "1"}, ["n"], None))

    def test_closest_names(self):
        tools = [tool("get_issue"), tool("list_issues"), tool("create_branch")]
        self.assertEqual("get_issue", compact.closest_names("get_isue", tools)[0])
        self.assertEqual([], compact.closest_names("zzzzzz", tools))


class _TempConfig(unittest.TestCase):
    """servers.json and the cache under a temp dir; a real fake STDIO server."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="mcp-compact-")
        self._saved = (config.CONFIG_DIR, config.CONFIG_PATH, toolcache.RESULTS_DIR)
        config.CONFIG_DIR = self.tmp
        config.CONFIG_PATH = os.path.join(self.tmp, "servers.json")
        toolcache.RESULTS_DIR = os.path.join(self.tmp, "results")
        self.script = os.path.join(self.tmp, "fake_server.py")
        with open(self.script, "w") as f:
            f.write(FAKE_SERVER)
        self.rpc_log = os.path.join(self.tmp, "rpc.log")
        self.cfg = {"command": sys.executable, "args": [self.script, self.rpc_log],
                    "env": {"TOKEN": "not-a-real-value"}, "enabled": True}
        config.save_config({"mcpServers": {"fake": self.cfg}})

    def tearDown(self):
        config.CONFIG_DIR, config.CONFIG_PATH, toolcache.RESULTS_DIR = self._saved
        shutil.rmtree(self.tmp, ignore_errors=True)

    def rpcs(self):
        try:
            with open(self.rpc_log) as f:
                return f.read().split()
        except OSError:
            return []

    def write_prefs(self, data):
        with open(toolcache.prefs_path(), "w") as f:
            f.write(data if isinstance(data, str) else json.dumps(data))


class ToolCacheTests(_TempConfig):
    def test_round_trip_and_config_key(self):
        tools = [{"name": "a"}]
        self.assertIsNone(toolcache.load_tools("fake", self.cfg))
        self.assertTrue(toolcache.save_tools("fake", self.cfg, tools))
        self.assertEqual(tools, toolcache.load_tools("fake", self.cfg))
        changed = dict(self.cfg, args=["other"])
        self.assertIsNone(toolcache.load_tools("fake", changed))
        # A changed secret VALUE is not a different server; a new env NAME is.
        self.assertEqual(tools, toolcache.load_tools("fake", dict(self.cfg, env={"TOKEN": "another"})))
        self.assertIsNone(toolcache.load_tools("fake", dict(self.cfg, env={"OTHER": "x"})))

    def test_no_secret_value_is_written(self):
        toolcache.save_tools("fake", self.cfg, [{"name": "a"}])
        for name in os.listdir(toolcache.cache_dir()):
            with open(os.path.join(toolcache.cache_dir(), name)) as f:
                self.assertNotIn("not-a-real-value", f.read())

    def test_ttl_and_drop(self):
        toolcache.save_tools("fake", self.cfg, [{"name": "a"}], now=1000.0)
        self.assertIsNotNone(toolcache.load_tools("fake", self.cfg, now=1000.0 + toolcache.TOOLS_TTL_SECONDS - 1))
        self.assertIsNone(toolcache.load_tools("fake", self.cfg, now=1000.0 + toolcache.TOOLS_TTL_SECONDS + 1))
        toolcache.save_tools("fake", self.cfg, [{"name": "a"}])
        toolcache.drop_tools("fake")
        self.assertIsNone(toolcache.load_tools("fake", self.cfg))
        toolcache.drop_tools("fake")  # dropping twice is fine

    def test_names_that_sanitise_alike_do_not_collide(self):
        toolcache.save_tools("a/b", self.cfg, [{"name": "one"}])
        toolcache.save_tools("a_b", self.cfg, [{"name": "two"}])
        self.assertEqual([{"name": "one"}], toolcache.load_tools("a/b", self.cfg))
        self.assertEqual([{"name": "two"}], toolcache.load_tools("a_b", self.cfg))
        for name in os.listdir(toolcache.cache_dir()):
            self.assertNotIn("/", name)

    def test_broken_cache_file_is_a_miss(self):
        toolcache.save_tools("fake", self.cfg, [{"name": "a"}])
        path = os.path.join(toolcache.cache_dir(), os.listdir(toolcache.cache_dir())[0])
        with open(path, "w") as f:
            f.write("{broken")
        self.assertIsNone(toolcache.load_tools("fake", self.cfg))

    def test_disabled_tools(self):
        self.assertEqual(set(), toolcache.disabled_tools("fake"))
        self.write_prefs({"disabled": {"fake": ["b", "a", 5], "other": ["z"]}})
        self.assertEqual({"a", "b"}, toolcache.disabled_tools("fake"))
        self.assertEqual(set(), toolcache.disabled_tools("unknown"))
        for broken in ("{broken", "[]", '{"disabled": []}', '{"disabled": {"fake": "a"}}'):
            self.write_prefs(broken)
            self.assertEqual(set(), toolcache.disabled_tools("fake"), broken)

    def test_result_files_are_pruned(self):
        paths = [toolcache.save_result_text("s", "t", "body %d" % i) for i in range(toolcache.RESULTS_KEEP + 5)]
        self.assertTrue(all(paths))
        self.assertLessEqual(len(os.listdir(toolcache.RESULTS_DIR)), toolcache.RESULTS_KEEP)
        with open(paths[-1]) as f:
            self.assertEqual("body %d" % (toolcache.RESULTS_KEEP + 4), f.read())
        blob = toolcache.save_result_blob("s/x", "t", "image", "image/png", "QUJD")
        self.assertTrue(blob.endswith(".png"))
        with open(blob, "rb") as f:
            self.assertEqual(b"ABC", f.read())


class DaemonTests(_TempConfig):
    def setUp(self):
        super().setUp()
        self.server = daemon.DaemonServer(os.path.join(self.tmp, "d.port"), os.path.join(self.tmp, "d.pid"))

    def tearDown(self):
        self.server.pool.shutdown()
        super().tearDown()

    def req(self, **data):
        return self.server.handle_request(data)

    def test_tools_envelope_is_unchanged(self):
        resp = self.req(cmd="tools", server="fake")
        self.assertTrue(resp["ok"])
        self.assertEqual(["server", "tools", "count"], list(resp["result"].keys()))
        self.assertEqual(2, resp["result"]["count"])
        self.assertEqual("get_item", resp["result"]["tools"][0]["name"])
        self.assertIn("$schema", resp["result"]["tools"][0]["inputSchema"])  # raw, as the server sent it

    def test_tools_is_listed_once_per_session(self):
        for _ in range(3):
            self.assertTrue(self.req(cmd="tools", server="fake")["ok"])
        self.assertEqual(["initialize", "tools/list"], self.rpcs())

    def test_refresh_reconnects_and_relists(self):
        self.req(cmd="tools", server="fake")
        self.req(cmd="tools", server="fake", refresh=True)
        self.assertEqual(["initialize", "tools/list", "initialize", "tools/list"], self.rpcs())

    def test_disk_cache_answers_without_starting_the_server(self):
        self.req(cmd="tools", server="fake")
        self.server.pool.shutdown()
        other = daemon.DaemonServer(os.path.join(self.tmp, "d2.port"), os.path.join(self.tmp, "d2.pid"))
        try:
            resp = other.handle_request({"cmd": "tools", "server": "fake"})
            self.assertEqual(2, resp["result"]["count"])
            self.assertEqual([], other.pool.alive_servers())
        finally:
            other.pool.shutdown()
        self.assertEqual(["initialize", "tools/list"], self.rpcs())

    def test_list_changed_notification_drops_the_cache(self):
        self.assertEqual(2, self.req(cmd="tools", server="fake")["result"]["count"])
        self.assertTrue(self.req(cmd="call", server="fake", tool="grow", args={})["ok"])
        self.assertIsNone(toolcache.load_tools("fake", self.cfg))
        resp = self.req(cmd="tools", server="fake")
        self.assertEqual(3, resp["result"]["count"])
        self.assertEqual(["initialize", "tools/list", "tools/call", "tools/list"], self.rpcs())
        self.req(cmd="tools", server="fake")
        self.assertEqual(4, len(self.rpcs()))

    def test_key_value_arguments_reach_the_server_typed(self):
        resp = self.req(cmd="call", server="fake", tool="get_item",
                        args={"number": "7", "deep": "true", "tags": "a,b", "note": "5"},
                        kv=["number", "deep", "tags", "note"])
        sent = json.loads(resp["result"]["result"]["content"][0]["text"])["args"]
        self.assertEqual({"number": 7, "deep": True, "tags": ["a", "b"], "note": "5"}, sent)

    def test_json_arguments_are_never_retyped(self):
        resp = self.req(cmd="call", server="fake", tool="get_item", args={"number": "7"})
        sent = json.loads(resp["result"]["result"]["content"][0]["text"])["args"]
        self.assertEqual({"number": "7"}, sent)
        self.assertNotIn("tools/list", self.rpcs())  # a JSON call needs no listing

    def test_unknown_tool_names_the_close_ones(self):
        self.req(cmd="tools", server="fake")
        resp = self.req(cmd="call", server="fake", tool="get_itm", args={})
        self.assertFalse(resp["ok"])
        self.assertEqual("TOOL_NOT_FOUND", resp["code"])
        self.assertIn("Did you mean: get_item", resp["error"])

    def test_unknown_tool_with_no_close_name_keeps_the_server_message(self):
        resp = self.req(cmd="call", server="fake", tool="nope", args={})
        self.assertEqual((False, "TOOL_NOT_FOUND", "Unknown tool: nope"), (resp["ok"], resp["code"], resp["error"]))

    def test_missing_and_disabled_servers_keep_their_errors(self):
        resp = self.req(cmd="tools", server="nosuch")
        self.assertEqual(("NOT_FOUND", "server 'nosuch' not found"), (resp["code"], resp["error"]))
        config.set_enabled("fake", False)
        resp = self.req(cmd="tools", server="fake")
        self.assertEqual(("DISABLED", "server 'fake' is disabled"), (resp["code"], resp["error"]))


class CliTests(_TempConfig):
    """main.cmd_* with call_daemon routed straight into a DaemonServer."""

    def setUp(self):
        super().setUp()
        self.server = daemon.DaemonServer(os.path.join(self.tmp, "d.port"), os.path.join(self.tmp, "d.pid"))
        self._orig = (main.call_daemon, main._log)
        main._log = lambda msg: None

        def call_daemon(request, pretty):
            resp = self.server.handle_request(request)
            if not resp.get("ok"):
                main._fail(resp.get("error"), resp.get("code"), request.get("server"), pretty)
            return resp.get("result")
        main.call_daemon = call_daemon

    def tearDown(self):
        main.call_daemon, main._log = self._orig
        self.server.pool.shutdown()
        super().tearDown()

    def run_cmd(self, fn, *argv, pretty=False):
        out = io.StringIO()
        code = 0
        with redirect_stdout(out):
            try:
                fn(list(argv), pretty)
            except SystemExit as exc:
                code = exc.code
        return out.getvalue().rstrip("\n"), code

    def test_tools_prints_the_catalogue(self):
        out, code = self.run_cmd(main.cmd_tools, "fake")
        self.assertEqual(0, code)
        self.assertEqual([
            "fake: 2 tools. * = required. Arguments: minis-mcp-cli schema fake <tool>",
            "delete_item(number*) - Delete one item.",
            "get_item(number*, deep, tags, note) - Get one item by number.",
        ], out.split("\n"))

    def test_tools_json_and_pretty_print_the_old_envelope(self):
        out, _ = self.run_cmd(main.cmd_tools, "fake", "--json")
        data = json.loads(out)
        self.assertEqual(["server", "tools", "count"], list(data.keys()))
        self.assertEqual(("fake", 2), (data["server"], data["count"]))
        self.assertIn("inputSchema", data["tools"][0])
        self.assertEqual(1, len(out.split("\n")))
        pretty, _ = self.run_cmd(main.cmd_tools, "fake", pretty=True)
        self.assertEqual(data, json.loads(pretty))
        self.assertGreater(len(pretty.split("\n")), 10)

    def test_tools_keyword(self):
        out, _ = self.run_cmd(main.cmd_tools, "fake", "delete")
        self.assertIn("1 match delete", out)
        self.assertNotIn("get_item", out)

    def test_schema_prints_only_the_named_tool_minified(self):
        out, code = self.run_cmd(main.cmd_schema, "fake", "get_item")
        self.assertEqual(0, code)
        head, args = out.split("\n")
        self.assertEqual("get_item - Get one item by number. Second sentence.", head)
        schema = json.loads(args[len("args: "):])
        self.assertEqual(["number"], schema["required"])
        self.assertEqual({"type": "integer", "description": "Item number"}, schema["properties"]["number"])
        self.assertNotIn("$schema", schema)
        self.assertNotIn("additionalProperties", schema)
        self.assertNotIn("delete_item", out)

    def test_schema_errors(self):
        out, code = self.run_cmd(main.cmd_schema, "fake")
        self.assertNotEqual(0, code)
        self.assertEqual("PARSE_ERROR", json.loads(out)["code"])
        out, code = self.run_cmd(main.cmd_schema, "fake", "get_itm")
        err = json.loads(out)
        self.assertEqual("TOOL_NOT_FOUND", err["code"])
        self.assertIn("Did you mean: get_item", err["error"])

    def test_switched_off_tool_is_not_listed_and_cannot_be_called(self):
        self.write_prefs({"disabled": {"fake": ["delete_item"]}})
        out, _ = self.run_cmd(main.cmd_tools, "fake")
        self.assertNotIn("delete_item", out)
        self.assertIn("fake: 1 tool (1 switched off in Settings).", out)
        out, _ = self.run_cmd(main.cmd_tools, "fake", "--json")
        self.assertEqual(["get_item"], [t["name"] for t in json.loads(out)["tools"]])
        out, code = self.run_cmd(main.cmd_schema, "fake", "delete_item")
        self.assertEqual("TOOL_DISABLED", json.loads(out)["code"])
        before = len(self.rpcs())
        out, code = self.run_cmd(main.cmd_call, "fake", "delete_item", "number=1")
        self.assertNotEqual(0, code)
        self.assertEqual("TOOL_DISABLED", json.loads(out)["code"])
        self.assertEqual(before, len(self.rpcs()), "nothing may reach the server")

    def test_call_prints_the_text_and_types_key_values(self):
        out, code = self.run_cmd(main.cmd_call, "fake", "get_item", "number=7", "deep=false")
        self.assertEqual(0, code)
        self.assertEqual('{"args":{"number":7,"deep":false}}', out)

    def test_call_raw_keeps_indentation(self):
        out, _ = self.run_cmd(main.cmd_call, "fake", "get_item", '{"number": 7}', "--raw")
        self.assertEqual(json.dumps({"args": {"number": 7}}, indent=2), out)

    def test_call_json_prints_the_old_envelope(self):
        out, code = self.run_cmd(main.cmd_call, "fake", "get_item", '{"number": 7}', "--json")
        self.assertEqual(0, code)
        data = json.loads(out)
        self.assertEqual(["server", "tool", "result"], list(data.keys()))
        self.assertEqual("text", data["result"]["content"][0]["type"])

    def test_call_tool_error_exits_non_zero(self):
        out, code = self.run_cmd(main.cmd_call, "fake", "fail")
        self.assertEqual(("ERROR: it broke", 1), (out, code))

    def test_call_cap_saves_the_whole_result(self):
        out, code = self.run_cmd(main.cmd_call, "fake", "get_item",
                                 json.dumps({"number": 1, "note": "word " * 2000}), "--max-chars", "500")
        self.assertEqual(0, code)
        head, marker = out.rsplit("\n", 1)
        self.assertEqual(500, len(head))
        self.assertIn("[cut: 500 of ", marker)
        path = marker.split("Full result: ")[1].split(" - ")[0]
        with open(path) as f:
            full = f.read()
        self.assertTrue(full.startswith(head))
        self.assertEqual("word " * 2000, json.loads(full)["args"]["note"])
        out, _ = self.run_cmd(main.cmd_call, "fake", "get_item",
                              json.dumps({"number": 1, "note": "word " * 2000}), "--max-chars", "0")
        self.assertNotIn("[cut:", out)

    def test_short_help_is_short_and_full_help_is_still_there(self):
        self.assertLess(len(main.SHORT_USAGE), 1200)
        for word in ("tools <server>", "schema <server> <tool>", "call <server> <tool>", "help all"):
            self.assertIn(word, main.SHORT_USAGE)
        self.assertIn("--oauth-client-id", main.USAGE)
        self.assertIn("schema <server> <tool>", main.USAGE)


if __name__ == "__main__":
    unittest.main(verbosity=2)
