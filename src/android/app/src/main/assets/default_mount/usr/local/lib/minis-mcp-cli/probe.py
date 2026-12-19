#!/usr/bin/env python3
"""probe.py - one-shot connection test for ONE MCP server. [T-coding-m13-mcp-test]

Started by the app (Settings > MCP Integrations > Test), not by the agent and
not through main.py. It answers "what would the agent get from this server
right now?" and reports it step by step:

    start (STDIO only) -> initialize -> tools/list
        -> resources/list, prompts/list   (only when the server advertises them)
    or, in "call" mode:  ... initialize -> tools/call

It deliberately drives the SAME client code the agent's calls go through, so a
test cannot pass where a real call would fail (or the other way round):

  * HTTP: transport.http.HTTPTransport - same header / $VAR expansion, same
    Accept and Content-Type, same OAuth token bridge and refresh, same
    Settings > Network "MCP" route (MINIS_MCP_PROXY), same response parsing.
  * STDIO: daemon.MCPServerProcess - same spawn (deps auto-install, env
    expansion, own process group), same handshake and startup timeout, same
    stop() that reaps the whole process group.

What it does NOT touch: the background daemon. It never connects to it, never
starts it, and never reads or changes its pool, so servers the agent has warm
keep their sessions and nothing the daemon holds is refreshed or evicted. The
price is that a STDIO test starts a second, short-lived copy of the server.

Protocol with the app. The request is one JSON object in the environment
variable MINIS_MCP_PROBE_REQUEST (no shell quoting of names or arguments):

    {"server": "...", "mode": "test" | "call", "tool": "...", "args": {...},
     "step_timeout": 30, "call_timeout": 120, "deadline": 180,
     "cancel_path": "/tmp/..."}

Output is line based on stdout, every line starting with MARK:

    @@MINIS-MCP-PROBE@@ P {"step": "initialize"}        progress, one per step
    @@MINIS-MCP-PROBE@@ R {...}                         the result, exactly once

Anything else on stdout/stderr is noise the app ignores. Secrets never go into
the result: header values, env values, $VAR values and OAuth tokens are never
copied into it on purpose, and every string in it is scrubbed of them before
it is printed in case a server or a child process echoed one back.
"""

import errno
import json
import os
import re
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _HERE)

from utils import config  # noqa: E402  (no third-party imports)

MARK = "@@MINIS-MCP-PROBE@@"
REQUEST_ENV = "MINIS_MCP_PROBE_REQUEST"
WRAPPER = "/usr/local/bin/minis-mcp-cli"
VERSION = 1

REDACTED = "[redacted]"
MIN_SECRET_LEN = 8
# Header names whose values are never credentials.
_PLAIN_HEADERS = ("accept", "content-type", "user-agent")

MAX_TOOLS = 500
MAX_LISTED = 200            # resources / prompts
MAX_DESCRIPTION = 4000
MAX_SCHEMA_CHARS = 20000
MAX_INSTRUCTIONS = 2000
MAX_CALL_CHARS = 100000
MAX_STDERR_TAIL_CHARS = 2000
MAX_STDERR_TAIL_LINES = 15
MAX_WARNINGS = 20
MAX_MESSAGE = 1200

_out_lock = threading.Lock()
_real_stdout = sys.stdout


def _emit(kind, obj):
    line = "%s %s %s\n" % (MARK, kind, json.dumps(obj, ensure_ascii=True, separators=(",", ":")))
    with _out_lock:
        try:
            _real_stdout.write(line)
            _real_stdout.flush()
        except (OSError, ValueError):
            pass


class _StderrCapture:
    """Collects what the client code writes to sys.stderr (unset $VAR warnings,
    OAuth bridge diagnostics) so the app can show it as warnings."""

    def __init__(self):
        self.lines = []
        self._partial = ""

    def write(self, text):
        if not isinstance(text, str):
            return 0
        self._partial += text
        while "\n" in self._partial:
            line, self._partial = self._partial.split("\n", 1)
            line = line.strip()
            if line and len(self.lines) < MAX_WARNINGS:
                self.lines.append(line[:400])
        return len(text)

    def flush(self):
        pass


def _clamp_int(value, default, low, high):
    if isinstance(value, bool):
        return default
    try:
        number = int(value)
    except (TypeError, ValueError):
        return default
    return max(low, min(high, number))


def _cut(text, limit):
    if not isinstance(text, str):
        return text
    return text if len(text) <= limit else text[:limit] + "..."


# --- error description --------------------------------------------------------

def _chain(exc, depth=8):
    """exc and what caused it (explicit cause first, else implicit context)."""
    seen = []
    while exc is not None and len(seen) < depth and exc not in seen:
        seen.append(exc)
        exc = exc.__cause__ or exc.__context__
    return seen


def _kind_of(exc):
    """A structural hint for the app's classifier, from the exception chain
    (the client code flattens network errors to one CONNECTION_ERROR string).
    None when nothing more specific than the code is known."""
    import ssl
    chain = _chain(exc)
    names = [type(e).__name__ for e in chain]
    for e in chain:
        if isinstance(e, ssl.SSLError):
            return "tls"
    for e in chain:
        if isinstance(e, socket.gaierror):
            return "dns"
    for e in chain:
        if isinstance(e, ConnectionRefusedError):
            return "refused"
        if isinstance(e, ConnectionResetError):
            return "reset"
        if isinstance(e, OSError) and getattr(e, "errno", None) in (
                errno.ENETUNREACH, errno.EHOSTUNREACH, errno.ENETDOWN):
            return "unreachable"
    for name in names:
        if "Proxy" in name:
            return "proxy"
    for e in chain:
        if isinstance(e, (socket.timeout, TimeoutError)):
            return "timeout"
    for name in names:
        if "Timeout" in name:
            return "timeout"
    for name in names:
        if name in ("ConnectError", "ConnectionError"):
            return "connect"
    return None


_HTTP_STATUS_RE = re.compile(r"^HTTP (\d{3})\b")


def _describe(exc):
    """{"code","message"[,"kind","http_status"]} for anything the steps raise."""
    code = getattr(exc, "code", None)
    message = getattr(exc, "message", None)
    if not isinstance(code, str) or not isinstance(message, str):
        code = "PROBE_ERROR"
        message = "%s: %s" % (type(exc).__name__, exc)
    out = {"code": code, "message": _cut(message, MAX_MESSAGE)}
    match = _HTTP_STATUS_RE.match(message)
    if match:
        out["http_status"] = int(match.group(1))
    kind = _kind_of(exc)
    if kind:
        out["kind"] = kind
    return out


class ProbeFailure(Exception):
    """A failure the probe itself detects (same shape as the client's MCPError)."""

    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message


# --- secrets -------------------------------------------------------------------

def _collect_secrets(cfg, name, expand_env, env_re, oauth_path):
    found = set()

    def add(value):
        if isinstance(value, str) and len(value) >= MIN_SECRET_LEN:
            found.add(value)

    for key, value in (cfg.get("headers") or {}).items():
        if str(key).lower() in _PLAIN_HEADERS:
            continue
        expanded = expand_env(value)
        add(expanded)
        if isinstance(expanded, str):
            parts = expanded.split()
            if len(parts) > 1:
                add(parts[-1])       # "Bearer <token>" -> the token alone too
    for value in (cfg.get("env") or {}).values():
        add(expand_env(value))
    url = cfg.get("url")
    if isinstance(url, str):
        for ref in env_re.findall(url):
            add(os.environ.get(ref))
    try:
        with open(oauth_path, "r", encoding="utf-8") as handle:
            tokens = json.load(handle)
        if isinstance(tokens, dict):
            for key in ("access_token", "refresh_token", "client_secret", "id_token"):
                add(tokens.get(key))
    except (OSError, ValueError):
        pass
    return sorted(found, key=len, reverse=True)


def _scrub(value, secrets):
    """Recursively replace every known secret inside every string of `value`."""
    if isinstance(value, str):
        for secret in secrets:
            if secret in value:
                value = value.replace(secret, REDACTED)
        return value
    if isinstance(value, list):
        return [_scrub(item, secrets) for item in value]
    if isinstance(value, dict):
        return {key: _scrub(item, secrets) for key, item in value.items()}
    return value


# --- result shaping -------------------------------------------------------------

def _shape_init(init):
    if not isinstance(init, dict):
        raise ProbeFailure("BAD_RESPONSE", "initialize returned no result object")
    info = init.get("serverInfo") if isinstance(init.get("serverInfo"), dict) else {}
    caps = init.get("capabilities") if isinstance(init.get("capabilities"), dict) else {}
    out = {
        "protocol_version": _cut(str(init.get("protocolVersion") or ""), 60),
        "server_name": _cut(str(info.get("name") or ""), 200),
        "server_version": _cut(str(info.get("version") or ""), 100),
        "server_title": _cut(str(info.get("title") or ""), 200),
        "capabilities": sorted(str(key) for key in caps.keys())[:40],
    }
    instructions = init.get("instructions")
    if isinstance(instructions, str) and instructions.strip():
        out["instructions"] = _cut(instructions.strip(), MAX_INSTRUCTIONS)
    return out, caps


def _list_of(result, key, method):
    if not isinstance(result, dict) or not isinstance(result.get(key), list):
        raise ProbeFailure("BAD_RESPONSE", "%s returned no '%s' list" % (method, key))
    return result[key], bool(result.get("nextCursor"))


def _shape_tools(items):
    out = []
    for item in items[:MAX_TOOLS]:
        if not isinstance(item, dict):
            continue
        tool = {
            "name": _cut(str(item.get("name") or ""), 300),
            "description": _cut(str(item.get("description") or ""), MAX_DESCRIPTION),
        }
        title = item.get("title")
        if isinstance(title, str) and title:
            tool["title"] = _cut(title, 300)
        schema = item.get("inputSchema")
        if isinstance(schema, dict):
            try:
                size = len(json.dumps(schema))
            except (TypeError, ValueError):
                size = MAX_SCHEMA_CHARS + 1
            if size <= MAX_SCHEMA_CHARS:
                tool["input_schema"] = schema
            else:
                tool["schema_too_large"] = True
        out.append(tool)
    return out


def _shape_resources(items):
    out = []
    for item in items[:MAX_LISTED]:
        if not isinstance(item, dict):
            continue
        out.append({
            "uri": _cut(str(item.get("uri") or ""), 500),
            "name": _cut(str(item.get("name") or ""), 300),
            "description": _cut(str(item.get("description") or ""), 1000),
            "mime_type": _cut(str(item.get("mimeType") or ""), 100),
        })
    return out


def _shape_prompts(items):
    out = []
    for item in items[:MAX_LISTED]:
        if not isinstance(item, dict):
            continue
        args = []
        declared = item.get("arguments")
        for arg in (declared[:30] if isinstance(declared, list) else []):
            if isinstance(arg, dict):
                args.append({"name": _cut(str(arg.get("name") or ""), 200),
                             "required": bool(arg.get("required"))})
        out.append({
            "name": _cut(str(item.get("name") or ""), 300),
            "description": _cut(str(item.get("description") or ""), 1000),
            "arguments": args,
        })
    return out


def _shape_call(tool, result):
    texts = []
    other = 0
    is_error = False
    if isinstance(result, dict):
        is_error = bool(result.get("isError"))
        content = result.get("content")
        if isinstance(content, list):
            for part in content:
                if isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str):
                    texts.append(part["text"])
                else:
                    other += 1
    try:
        raw = json.dumps(result, ensure_ascii=False, indent=2)
    except (TypeError, ValueError):
        raw = str(result)
    text = "\n\n".join(texts)
    return {
        "tool": tool,
        "is_error": is_error,
        "text": text[:MAX_CALL_CHARS],
        "text_truncated": len(text) > MAX_CALL_CHARS,
        "other_parts": other,
        "raw": raw[:MAX_CALL_CHARS],
        "raw_truncated": len(raw) > MAX_CALL_CHARS,
    }


def _stderr_tail(handle):
    if handle is None:
        return ""
    try:
        handle.flush()
        size = handle.seek(0, os.SEEK_END)
        handle.seek(max(0, size - 4 * MAX_STDERR_TAIL_CHARS))
        data = handle.read().decode("utf-8", "replace")
    except (OSError, ValueError):
        return ""
    lines = [line.rstrip() for line in data.splitlines() if line.strip()]
    tail = "\n".join(lines[-MAX_STDERR_TAIL_LINES:])
    return tail[-MAX_STDERR_TAIL_CHARS:]


# --- the run ---------------------------------------------------------------------

class Probe:
    def __init__(self, request):
        self.request = request
        self.name = request.get("server") if isinstance(request.get("server"), str) else ""
        self.mode = "call" if request.get("mode") == "call" else "test"
        self.step_timeout = _clamp_int(request.get("step_timeout"), 30, 1, 600)
        self.call_timeout = _clamp_int(request.get("call_timeout"), 120, 1, 900)
        self.deadline = _clamp_int(request.get("deadline"), 180, 5, 1800)
        self.cancel_path = request.get("cancel_path") if isinstance(request.get("cancel_path"), str) else None
        self.started = time.time()
        self.steps = []
        self.result = {"v": VERSION, "server": self.name, "mode": self.mode}
        self.secrets = []
        self.session = None          # STDIO session to reap
        self.stderr_file = None
        self.capture = _StderrCapture()
        self._lock = threading.Lock()
        self._finished = False

    # -- steps --

    def begin(self, step_id):
        if self._finished:
            return
        with self._lock:
            self.steps.append({"id": step_id, "state": "running", "t0": time.time()})
        _emit("P", {"step": step_id})

    def _close(self, state, error=None, force=False, step_id=None):
        # [T-mcp-speed] step_id closes a NAMED running step: the HTTP list
        # calls now run in parallel, so "the last step" is ambiguous.
        if self._finished and not force:
            return
        step = None
        for candidate in reversed(self.steps):
            if candidate["state"] != "running":
                continue
            if step_id is None or candidate["id"] == step_id:
                step = candidate
                break
        if step is None:
            return
        step["state"] = state
        step["ms"] = int((time.time() - step["t0"]) * 1000)
        if error is not None:
            step["error"] = error

    def end_ok(self, step_id=None):
        self._close("ok", step_id=step_id)

    def fail(self, exc, step_id=None):
        error = _describe(exc)
        if self.session is not None:
            crashed = error.get("code") == "STDIO_CRASH"
            if crashed:
                error["kind"] = "exit"
            self._add_process_state(error, wait=crashed)
        self._close("failed", error, step_id=step_id)

    def _add_process_state(self, error, wait):
        """The server's exit status, when it has exited. After a crash the
        pipe closes a moment before the status is collectable, so wait briefly."""
        proc = getattr(self.session, "proc", None)
        if proc is None:
            return
        code = None
        try:
            code = proc.wait(timeout=1) if wait else proc.poll()
        except Exception:  # noqa: BLE001 - still running, or not waitable
            code = None
        if code is not None:
            error["exit_code"] = code

    # -- finishing (exactly once, from whichever thread gets there first) --

    def finish(self, status=None, error=None):
        with self._lock:
            if self._finished:
                # Another thread is already finishing; it ends the process.
                while True:
                    time.sleep(3600)
            self._finished = True
        if error is not None:
            self._close("failed", error, force=True)
        steps = []
        for step in self.steps:
            row = {"id": step["id"], "ok": step["state"] == "ok",
                   "ms": step.get("ms", int((time.time() - step["t0"]) * 1000))}
            if step.get("error"):
                row["error"] = step["error"]
            steps.append(row)
        failed = any(not row["ok"] for row in steps)
        optional = ("resources", "prompts")
        hard_failed = any(not row["ok"] and row["id"] not in optional for row in steps)
        self.result["steps"] = steps
        self.result["status"] = status or ("failed" if hard_failed or not steps else "ok")
        self.result["partial"] = bool(failed and not hard_failed and status is None)
        self.result["total_ms"] = int((time.time() - self.started) * 1000)
        if hard_failed or status in ("timeout", "cancelled"):
            tail = _stderr_tail(self.stderr_file)
            if tail:
                self.result["stderr_tail"] = tail
        if self.capture.lines:
            self.result["warnings"] = list(self.capture.lines)
        try:
            payload = _scrub(self.result, self.secrets)
        except Exception:  # noqa: BLE001 - never lose the result to the scrubber
            payload = {"v": VERSION, "server": self.name, "mode": self.mode, "status": "failed",
                       "steps": [], "total_ms": self.result.get("total_ms", 0),
                       "fatal": "result could not be prepared"}
        _emit("R", payload)
        self._cleanup()
        os._exit(0)

    def _cleanup(self):
        session = self.session
        if session is not None:
            try:
                session.stop()
            except Exception:  # noqa: BLE001 - best effort; the process is ending
                pass
        if self.stderr_file is not None:
            try:
                self.stderr_file.close()
            except OSError:
                pass

    # -- watchers --

    def _watch(self):
        limit = self.started + self.deadline
        while True:
            time.sleep(0.2)
            if self.cancel_path and os.path.exists(self.cancel_path):
                self.finish("cancelled", {"code": "CANCELLED", "message": "cancelled"})
            if time.time() >= limit:
                self.finish("timeout", {
                    "code": "TIMEOUT", "kind": "timeout",
                    "message": "the test did not finish within %ds" % self.deadline})

    def _on_signal(self, *_):
        self.finish("cancelled", {"code": "CANCELLED", "message": "cancelled"})

    # -- flows --

    def run(self):
        sys.stderr = self.capture
        watcher = threading.Thread(target=self._watch, daemon=True)
        watcher.start()
        try:
            signal.signal(signal.SIGTERM, self._on_signal)
        except (ValueError, OSError):
            pass
        try:
            self._run()
        except BaseException as exc:  # noqa: BLE001 - every failure becomes a result
            if isinstance(exc, SystemExit):
                raise
            if self.steps and self.steps[-1]["state"] == "running":
                self.fail(exc)
            else:
                self.begin("probe")
                self.fail(exc)
        self.finish()

    def _run(self):
        self.begin("config")
        if not self.name:
            raise ProbeFailure("PARSE_ERROR", "no server name in the request")
        cfg = config.get_server(self.name)
        if not isinstance(cfg, dict):
            raise ProbeFailure("NOT_FOUND", "server '%s' is not in servers.json" % self.name)
        stdio = config.is_stdio(cfg)
        if not stdio and not config.is_http(cfg):
            raise ProbeFailure("BAD_CONFIG", "server '%s' has neither a url nor a command" % self.name)
        self.result["transport"] = "stdio" if stdio else "http"
        self.result["enabled"] = bool(cfg.get("enabled", True))
        # config is not a step the user needs to see when it worked.
        self.steps.pop()

        if not stdio:
            self._ensure_http_runtime()
        import transport.http as http_mod
        self.secrets = _collect_secrets(
            cfg, self.name, http_mod.expand_env, http_mod._ENV_RE,
            http_mod._oauth_token_path(self.name))
        if stdio:
            self._run_stdio(cfg)
        else:
            self._run_http(cfg, http_mod)

    def _ensure_http_runtime(self):
        """The sh wrapper installs httpx on first use; a server tested before
        the agent ever ran minis-mcp-cli needs the same."""
        try:
            import httpx  # noqa: F401
            return
        except ImportError:
            pass
        self.begin("prepare")
        try:
            subprocess.run([WRAPPER, "--help"], stdin=subprocess.DEVNULL,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           timeout=max(5, self.deadline - 10))
        except (OSError, subprocess.SubprocessError) as exc:
            raise ProbeFailure("CONNECTION_ERROR", "could not install the HTTP runtime (httpx): %s" % exc)
        import importlib
        importlib.invalidate_caches()
        try:
            import httpx  # noqa: F401
        except ImportError:
            raise ProbeFailure("CONNECTION_ERROR", "the HTTP runtime (httpx) is not installed and could not be installed")
        self.end_ok()

    def _after_init(self, init, list_call, call_tool, parallel_lists=False):
        """Everything after a successful initialize; the two transports only
        differ in how one request is sent."""
        shaped, caps = _shape_init(init)
        self.result["init"] = shaped
        self.end_ok()

        if self.mode == "call":
            tool = self.request.get("tool")
            args = self.request.get("args")
            if not isinstance(tool, str) or not tool:
                self.begin("call")
                raise ProbeFailure("PARSE_ERROR", "no tool name in the request")
            if not isinstance(args, dict):
                args = {}
            self.begin("call")
            self.result["call"] = _shape_call(tool, call_tool(tool, args))
            self.end_ok()
            return

        # [T-mcp-speed] tools/resources/prompts are independent reads. Over
        # HTTP they run in parallel on the transport's pooled connection
        # (Context7 advertises all three: sequential lists were 3 of the 5
        # round trips in a test). STDIO stays sequential -- one pipe, one
        # lock, replies are matched by id but the server may not pipeline.
        jobs = [("tools", "tools/list", "tools", _shape_tools, True)]
        for step_id, method, key, shape in (
                ("resources", "resources/list", "resources", _shape_resources),
                ("prompts", "prompts/list", "prompts", _shape_prompts)):
            if key in caps:
                jobs.append((step_id, method, key, shape, False))

        def run_job(job):
            step_id, method, key, shape, required = job
            self.begin(step_id)
            try:
                items, more = _list_of(list_call(method), key, method)
            except Exception as exc:  # noqa: BLE001 - recorded per step
                self.fail(exc, step_id=step_id)
                if required:
                    raise
                return
            self.result[key] = shape(items)
            self.result[key + "_total"] = len(items)
            self.result[key + "_more"] = more
            self.end_ok(step_id=step_id)

        if parallel_lists and len(jobs) > 1:
            errors = []

            def guarded(job):
                try:
                    run_job(job)
                except Exception as exc:  # noqa: BLE001 - re-raised below
                    errors.append(exc)

            threads = [threading.Thread(target=guarded, args=(job,), daemon=True)
                       for job in jobs]
            for thread in threads:
                thread.start()
            for thread in threads:
                thread.join()
            if errors:
                raise errors[0]
        else:
            for job in jobs:
                run_job(job)

    def _run_http(self, cfg, http_mod):
        route = http_mod.proxy_kwargs(http_mod.expand_env(cfg.get("url", "")))
        self.result["via_proxy"] = bool(route.get("proxy") or route.get("proxies"))
        self.result["oauth"] = isinstance(cfg.get("oauth"), dict)
        # This process only: the agent's calls keep their own 300s.
        http_mod.TIMEOUT_SECONDS = self.step_timeout
        transport = http_mod.HTTPTransport(cfg, self.name)

        def list_call(method):
            return transport._call_with_reconnect(lambda: transport._post(method))

        def call_tool(tool, args):
            http_mod.TIMEOUT_SECONDS = self.call_timeout
            return transport.call_tool(tool, args)

        self.begin("initialize")
        init = transport.initialize()
        self._after_init(init, list_call, call_tool, parallel_lists=True)

    def _run_stdio(self, cfg):
        import daemon as daemon_mod
        probe = self
        timeout, warning = config.resolve_startup_timeout(cfg)
        self.result["startup_timeout"] = timeout
        if warning:
            self.capture.write(warning + "\n")
        try:
            self.stderr_file = tempfile.TemporaryFile()
        except OSError:
            self.stderr_file = None

        class _Subprocess:
            """`subprocess` as daemon.py sees it, with one difference: the
            server's stderr is kept (in a temp file) instead of discarded, so
            a server that dies can say why. Only daemon.py's name is replaced;
            the real module is untouched."""

            def __getattr__(self, attr):
                return getattr(subprocess, attr)

            def Popen(self, *args, **kwargs):  # noqa: N802 - mirrors subprocess
                if probe.stderr_file is not None and kwargs.get("stderr") is subprocess.DEVNULL:
                    kwargs["stderr"] = probe.stderr_file
                return subprocess.Popen(*args, **kwargs)

        daemon_mod.subprocess = _Subprocess()

        class _Session(daemon_mod.MCPServerProcess):
            def _rpc(self, method, params=None, timeout=daemon_mod.RPC_TIMEOUT):
                result = daemon_mod.MCPServerProcess._rpc(self, method, params, timeout)
                if method == "initialize":
                    self.init_result = result
                return result

            def _handshake(self):
                probe.end_ok()                 # "start": the process is running
                probe.begin("initialize")
                daemon_mod.MCPServerProcess._handshake(self)

        session = _Session(self.name, cfg)
        session.init_result = None
        self.session = session

        def list_call(method):
            with session._lock:
                return session._rpc(method, timeout=self.step_timeout)

        def call_tool(tool, args):
            with session._lock:
                return session._rpc("tools/call", {"name": tool, "arguments": args or {}},
                                    timeout=self.call_timeout)

        self.begin("start")
        session.start()
        self._after_init(session.init_result, list_call, call_tool)


def main():
    try:
        request = json.loads(os.environ.get(REQUEST_ENV) or "{}")
    except ValueError:
        request = {}
    if not isinstance(request, dict):
        request = {}
    Probe(request).run()


if __name__ == "__main__":
    main()
