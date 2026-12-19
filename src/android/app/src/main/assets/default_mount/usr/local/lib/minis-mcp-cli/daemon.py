#!/usr/bin/env python3
"""daemon.py — the forked, long-lived background process behind minis-mcp-cli.

Responsibilities:
  1. Listen on 127.0.0.1 loopback TCP, accept CLI connections (thread-per-conn).
  2. Maintain an MCPPool that owns each MCP server child process / HTTP session
     and reuses it across calls (no per-call spawn/kill).
  3. Each server has an independent 10-minute idle TTL; an idle server is killed.
     At most MAX_STDIO_SERVERS STDIO servers are alive at once; starting one
     more first evicts the least recently used idle one.
  4. Once the pool is empty for a grace period the daemon exits on its own.

IPC is 127.0.0.1 loopback TCP, NOT a Unix-domain socket: iSH's fakefs cannot
create an AF_UNIX socket inode (bind() -> EPERM), so the daemon binds an
ephemeral 127.0.0.1 port and publishes it in a port file the CLI reads.

The daemon writes nothing to stdout (stdio is redirected to /dev/null by the
forking parent in main.py); all diagnostics go to the daemon log file. STDIO MCP
servers are held by their proc.stdin/proc.stdout fds directly — no FIFO, no
intermediate files. _read_reply uses a reader thread joined with a timeout
(signal.alarm is unreliable under iSH/PRoot). Shared iOS (iSH) and Android
(PRoot); keep both copies byte-identical.
"""

import json
import logging
import os
import signal
import socket
import subprocess
import threading
import time

# The daemon is launched as a fresh interpreter (fork of the CLI) whose cwd /
# sys.path may not include the package dir, so anchor imports explicitly.
import sys
sys.path.insert(0, "/usr/local/lib/minis-mcp-cli")

from transport.http import HTTPTransport, MCPError, expand_env  # noqa: E402
from utils import config  # noqa: E402
from utils import deps  # noqa: E402
from utils import compact  # noqa: E402  [T-coding-m15-mcp-tokens]
from utils import toolcache  # noqa: E402  [T-coding-m15-mcp-tokens]

TTL_SECONDS = 600          # per-server idle TTL: 10 minutes
WATCHDOG_INTERVAL = 30     # TTL scan cadence
DAEMON_EXIT_GRACE = 60     # after the pool is empty, wait this long before exit
RPC_TIMEOUT = 300.0        # per-RPC reply timeout (matches transport modules)
TOOLS_SOFT_TTL_SECONDS = 3600  # [T-mcp-speed] serve cache past this, refresh behind
CONN_TIMEOUT = 310.0       # socket recv timeout (slightly above RPC_TIMEOUT)

# [T-mcp-pool-stdio-cap] STDIO servers alive at once. Each npx-launched server
# is a whole process tree (npx -> npm -> server, ~16 guest processes) that adds
# ~200MB to the app's footprint and stays resident until its TTL. Measured on
# iPhone: one ping of amap-maps took the app 314 -> 537MB, and pinging four such
# servers in a row reached 900MB+ and the app crashed on a failed malloc.
# Override with MINIS_MCP_MAX_STDIO_SERVERS (see config.resolve_max_stdio_servers).
# HTTP servers have no child process and do not count.
MAX_STDIO_SERVERS = 3
# How long a request waits for a slot when every live STDIO server is busy
# serving a request (busy servers are never evicted).
SLOT_WAIT_SECONDS = 60.0
# stop(): per-signal wait for the server's process group to disappear.
GROUP_KILL_GRACE = 2.0
# Where _group_pids looks for the process table (overridden by tests).
PROC_ROOT = "/proc"

log = logging.getLogger("mcp-daemon")


# --- STDIO MCP server subprocess --------------------------------------------

class MCPServerProcess:
    """A long-lived STDIO MCP server child. The daemon holds proc.stdin /
    proc.stdout directly and serializes RPCs on this server via _lock."""

    def __init__(self, name, cfg):
        self.name = name
        self.cfg = cfg
        self.proc = None
        self._lock = threading.Lock()
        self._id = 0
        self.last_activity = time.time()
        # [T-mcp-pool-stdio-cap] Requests currently leased on this session
        # (MCPPool.get(lease=True) .. release). Guarded by the pool lock; a
        # session with inflight > 0 is never chosen for LRU eviction.
        self.inflight = 0
        # [T-coding-m15-mcp-tokens] Set when the server sends
        # notifications/tools/list_changed; the daemon then re-lists instead of
        # answering `tools` / `schema` from its cache.
        self.tools_changed = False

    def _next_id(self):
        self._id += 1
        return self._id

    def start(self):
        command = self.cfg.get("command", "")
        args = self.cfg.get("args", []) or []
        env = dict(os.environ)
        for k, v in (self.cfg.get("env") or {}).items():
            env[k] = expand_env(v)
        deps.ensure_command(command)
        try:
            self.proc = subprocess.Popen(
                [command] + list(args),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                env=env,
                text=True,
                bufsize=1,
                start_new_session=True,  # detach from the daemon's process group
            )
        except FileNotFoundError:
            raise MCPError("CONNECTION_ERROR", "command not found: %s" % command)
        except OSError as exc:
            raise MCPError("CONNECTION_ERROR", str(exc))
        log.info("[%s] spawned pid=%s", self.name, self.proc.pid)
        self._handshake()
        log.info("[%s] initialized", self.name)

    def _send(self, method, params=None, notify=False):
        body = {"jsonrpc": "2.0", "method": method}
        if not notify:
            body["id"] = self._next_id()
        if params is not None:
            body["params"] = params
        try:
            self.proc.stdin.write(json.dumps(body) + "\n")
            self.proc.stdin.flush()
        except (BrokenPipeError, ValueError, OSError):
            raise MCPError("STDIO_CRASH", "[%s] child closed stdin" % self.name)
        return body.get("id")

    def _read_reply(self, want_id, timeout=RPC_TIMEOUT):
        result_box = {}

        def reader():
            try:
                for raw in self.proc.stdout:
                    raw = raw.strip()
                    if not raw:
                        continue
                    try:
                        msg = json.loads(raw)
                    except ValueError:
                        continue
                    if msg.get("id") == want_id:
                        result_box["msg"] = msg
                        return
                    # [T-coding-m15-mcp-tokens] A notification read while
                    # waiting for the reply (it may have been sent earlier).
                    if isinstance(msg, dict) and msg.get("method") == "notifications/tools/list_changed":
                        self.tools_changed = True
            except (OSError, ValueError):
                pass
            result_box.setdefault("eof", True)

        t = threading.Thread(target=reader, daemon=True)
        t.start()
        t.join(timeout)
        if t.is_alive():
            raise MCPError("TIMEOUT", "[%s] no reply after %ss" % (self.name, timeout))
        if "msg" not in result_box:
            raise MCPError("STDIO_CRASH", "[%s] process exited before replying" % self.name)
        return result_box["msg"]

    def _rpc(self, method, params=None, timeout=RPC_TIMEOUT):
        want_id = self._send(method, params)
        reply = self._read_reply(want_id, timeout=timeout)
        if reply.get("error"):
            err = reply["error"]
            raise MCPError("MCP_ERROR", err.get("message", json.dumps(err)))
        return reply.get("result")

    def _handshake(self):
        # Startup/handshake timeout is per-server configurable (Minis config,
        # not MCP protocol). resolve_startup_timeout returns the effective
        # seconds plus a warning for any invalid value (which we log rather
        # than silently swallow). Default is DEFAULT_STARTUP_TIMEOUT.
        timeout, warning = config.resolve_startup_timeout(self.cfg)
        if warning:
            log.warning("[%s] %s", self.name, warning)
        try:
            self._rpc("initialize", {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "minis-mcp-cli", "version": "1.0.0"},
            }, timeout=timeout)
        except MCPError as exc:
            if exc.code == "TIMEOUT":
                raise MCPError("TIMEOUT", (
                    "[%s] initialization timed out after %ss. This server may "
                    "still be starting. Set mcpServers.%s.startupTimeoutSeconds "
                    "to e.g. %d for slow-starting servers."
                    % (self.name, timeout, self.name, max(timeout * 2, 120)))
                )
            raise
        self._send("notifications/initialized", notify=True)

    def is_alive(self):
        return self.proc is not None and self.proc.poll() is None

    def list_tools(self):
        with self._lock:
            self.last_activity = time.time()
            return (self._rpc("tools/list") or {}).get("tools", [])

    def call_tool(self, tool, arguments):
        with self._lock:
            self.last_activity = time.time()
            return self._rpc("tools/call", {"name": tool, "arguments": arguments or {}})

    def ping(self):
        with self._lock:
            self.last_activity = time.time()
            self._rpc("tools/list", timeout=10)
            return True

    def stop(self):
        """Graceful close: shut stdin so the server reads EOF and exits; fall
        back to terminate/kill (SIGTERM can be unreliable under PRoot); then
        make sure the rest of the server's process tree is gone too."""
        if not self.proc:
            return
        pgid = self.proc.pid
        try:
            self.proc.stdin.close()
        except OSError:
            pass
        try:
            self.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                try:
                    self.proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    pass
        self._kill_group(pgid)
        log.info("[%s] stopped", self.name)

    def _kill_group(self, pgid):
        """[T-mcp-pool-stdio-cap] Kill whatever is left of the server's process
        group.

        start_new_session=True makes the spawned command the leader of its own
        process group, and everything it starts inherits that group. For an
        npx-launched server the command is only npx: npm and the server itself
        are its descendants. Signalling self.proc alone reaps npx and orphans
        the rest, which then stay resident, so signal the whole group: SIGTERM
        first, SIGKILL for anything still there after GROUP_KILL_GRACE.

        Members are found in /proc and signalled one pid at a time instead of
        with killpg(): iSH's kill_group() unlocks pids_lock twice when the group
        no longer exists (its ESRCH path unlocks, then do_kill unlocks again),
        and a "is the group gone yet" probe hits exactly that path. Without
        /proc (macOS, where the tests run) killpg is used.
        """
        for sig in (signal.SIGTERM, signal.SIGKILL):
            if not self._signal_group(pgid, sig):
                return
            deadline = time.time() + GROUP_KILL_GRACE
            while time.time() < deadline:
                if not self._group_alive(pgid):
                    return
                time.sleep(0.05)
        log.warning("[%s] process group %s still present after SIGKILL", self.name, pgid)

    @staticmethod
    def _group_pids(pgid):
        """Live (non-zombie) pids in process group `pgid` read from /proc, or
        None when /proc is not available."""
        try:
            names = os.listdir(PROC_ROOT)
        except OSError:
            return None
        pids = []
        for entry in names:
            if not entry.isdigit():
                continue
            try:
                with open(os.path.join(PROC_ROOT, entry, "stat"), "r") as f:
                    stat = f.read()
            except OSError:
                continue
            # "pid (comm) state ppid pgrp ..." - comm may contain spaces/parens.
            fields = stat[stat.rfind(")") + 2:].split()
            if len(fields) > 2 and fields[0] != "Z" and fields[2] == str(pgid):
                pids.append(int(entry))
        return pids

    def _signal_group(self, pgid, sig):
        """Send `sig` to every member; False once there is nobody left."""
        pids = self._group_pids(pgid)
        if pids is None:
            try:
                os.killpg(pgid, sig)
            except (ProcessLookupError, PermissionError):
                return False
            except OSError as exc:
                log.warning("[%s] killpg(%s, %s) failed: %s", self.name, pgid, sig, exc)
                return False
            return True
        if not pids:
            return False
        for pid in pids:
            try:
                os.kill(pid, sig)
            except OSError:
                pass
        return True

    def _group_alive(self, pgid):
        pids = self._group_pids(pgid)
        if pids is not None:
            return bool(pids)
        try:
            os.killpg(pgid, 0)
        except OSError:
            return False
        return True


# --- HTTP MCP session (wraps the existing stateless HTTPTransport) ----------

class MCPHTTPSession:
    """Interface-compatible with MCPServerProcess so the pool treats both the
    same. HTTP is stateless, so there is no child process to keep alive."""

    def __init__(self, name, cfg):
        self.name = name
        self._transport = HTTPTransport(cfg, name)
        self._lock = threading.Lock()
        self.last_activity = time.time()
        self.inflight = 0
        self.tools_changed = False  # [T-coding-m15-mcp-tokens] never set over HTTP

    def is_alive(self):
        return True

    def list_tools(self):
        with self._lock:
            self.last_activity = time.time()
            return self._transport.list_tools()

    def call_tool(self, tool, arguments):
        with self._lock:
            self.last_activity = time.time()
            return self._transport.call_tool(tool, arguments)

    def ping(self):
        with self._lock:
            self.last_activity = time.time()
            return self._transport.ping()

    def stop(self):
        # [T-mcp-speed] Release pooled keep-alive connections with the
        # session instead of leaking sockets until process exit.
        self._transport.close()


# --- connection pool --------------------------------------------------------

class MCPPool:
    """Owns one live session per server. STDIO_CRASH / TIMEOUT evict + respawn
    with a single retry; other errors propagate. When the pool empties it calls
    on_empty so the daemon can start its exit grace timer."""

    def __init__(self, on_empty, on_active=None):
        self._pool = {}
        # [T-mcp-pool-stdio-cap] Re-entrant: get() evicts the LRU server through
        # evict() while still holding the lock, so the old server is gone before
        # the new one is spawned and no other request can slip in between.
        self._lock = threading.RLock()
        # Signalled whenever a lease is released or a session leaves the pool,
        # i.e. whenever a full pool may have become able to make room.
        self._slot_freed = threading.Condition(self._lock)
        # [T-mcp-speed] Per-server creation locks. Session creation (a STDIO
        # spawn + handshake, up to the startup timeout; an HTTP session is
        # cheap but its first handshake happens on first use) used to run
        # INSIDE the pool lock in get(), so one slow-starting server blocked
        # every other server's calls -- parallel connect was impossible and
        # a 60s npx install froze the whole pool. Creation now happens
        # outside the pool lock, serialized only per server name.
        self._creating = {}
        # STDIO sessions being created outside the lock still count against
        # the cap, or N parallel starts could each pass _make_room.
        self._creating_stdio = 0
        self._on_empty = on_empty
        # [T-mcp-daemon-idle-selfkill] GH#233. Notified whenever the pool holds
        # a live session again, so the daemon can clear its exit-grace stamp.
        # Without this the stamp was cleared ONLY by the 30s watchdog, so a
        # session created between ticks stayed invisible to the grace timer.
        self._on_active = on_active or (lambda: None)
        # Fire on_empty only on a real non-empty -> empty TRANSITION. Previously
        # gc() called it on every scan of an empty pool, so the grace timer
        # started ticking at daemon birth rather than when the last server was
        # evicted. Starts True because a fresh pool has never been populated,
        # so its emptiness is not a transition worth reporting.
        self._was_empty = True

    def _make_session(self, name, cfg):
        if config.is_stdio(cfg):
            session = MCPServerProcess(name, cfg)
            try:
                session.start()
            except BaseException:
                # [T-mcp-failed-handshake-orphan] start() has already spawned
                # the child by the time _handshake() can time out or fail. The
                # exception propagates past get()'s `self._pool[name] = session`
                # assignment, so nothing ever owns this session: evict(), gc()'s
                # TTL scan and on_empty all iterate the pool and cannot see it.
                # The child is spawned with start_new_session=True, so it is not
                # in the daemon's process group either and does not die with it.
                #
                # Result: one orphan per failed handshake, forever. Reproduced
                # on macOS with a server that never answers initialize — 1 leak
                # became 4 after 3 more pings, and call_with_retry() retries
                # TIMEOUT once, so one user-visible call leaks two.
                #
                # stop() is the owner's cleanup; run it here since no owner will.
                try:
                    session.stop()
                except Exception:
                    log.warning("[%s] failed-start cleanup did not complete", name)
                raise
            return session
        return MCPHTTPSession(name, cfg)

    def _stdio_cap(self):
        cap, warning = config.resolve_max_stdio_servers(MAX_STDIO_SERVERS)
        if warning:
            log.warning("[pool] %s", warning)
        return cap

    def _make_room(self, name):
        """[T-mcp-pool-stdio-cap] Called with the lock held, before a new STDIO
        session for `name` is created: evict least-recently-used idle STDIO
        servers until starting one more stays within the cap.

        A server serving a request (inflight > 0) is never evicted. If every
        live STDIO server is busy, wait for one to finish (the condition
        releases the lock meanwhile) for up to SLOT_WAIT_SECONDS, then fail
        the request rather than exceed the cap."""
        cap = self._stdio_cap()
        deadline = time.time() + SLOT_WAIT_SECONDS
        while True:
            stdio = [(n, s) for n, s in self._pool.items()
                     if isinstance(s, MCPServerProcess) and n != name]
            if len(stdio) + self._creating_stdio < cap:
                return
            # A server whose process already died still holds a slot until gc;
            # free those before evicting a live one.
            dead = [n for n, s in stdio if s.inflight == 0 and not s.is_alive()]
            if dead:
                log.warning("[%s] process died, evicting", dead[0])
                self.evict(dead[0])
                continue
            idle = [(s.last_activity, n) for n, s in stdio if s.inflight == 0]
            if idle:
                _, victim = min(idle)
                log.info("[pool] evicting %s (LRU, cap=%d)", victim, cap)
                self.evict(victim)
                continue
            remaining = deadline - time.time()
            if remaining <= 0:
                raise MCPError("POOL_FULL", (
                    "all %d STDIO MCP server slots are busy serving requests; "
                    "retry when one finishes (raise the limit with %s)"
                    % (cap, config.MAX_STDIO_SERVERS_ENV)))
            log.info("[pool] %d STDIO servers busy (cap=%d), %s waiting for a slot",
                     len(stdio), cap, name)
            self._slot_freed.wait(remaining)

    def get(self, name, lease=False):
        """Return the live session for `name`, creating it if needed. With
        lease=True the session is marked in use until release(session), which
        protects it from LRU eviction (call_with_retry always leases).

        [T-mcp-speed] Creation runs outside the pool lock (see _creating):
        connecting to several servers in parallel really is parallel, and
        one slow STDIO start no longer blocks calls to warm servers."""
        while True:
            with self._lock:
                session = self._pool.get(name)
                if session is not None and not session.is_alive():
                    log.warning("[%s] process died, evicting", name)
                    del self._pool[name]
                    self._slot_freed.notify_all()
                    dead, session = session, None
                else:
                    dead = None
                if session is not None:
                    if lease:
                        session.inflight += 1
                    self._was_empty = False
                    break
                create_lock = self._creating.get(name)
                if create_lock is None:
                    create_lock = threading.Lock()
                    self._creating[name] = create_lock
            if dead is not None:
                dead.stop()
            # Serialize creation of THIS server only; other servers proceed.
            with create_lock:
                with self._lock:
                    session = self._pool.get(name)
                    if session is not None and session.is_alive():
                        if lease:
                            session.inflight += 1
                        self._was_empty = False
                        break
                    cfg = config.get_server(name)
                    if cfg is None:
                        raise MCPError("NOT_FOUND", "server '%s' not found" % name)
                    if not cfg.get("enabled", True):
                        raise MCPError("DISABLED", "server '%s' is disabled" % name)
                    is_stdio = config.is_stdio(cfg)
                    if is_stdio:
                        self._make_room(name)
                        # Reserve the slot before dropping the lock so a
                        # parallel start counts us against the cap.
                        self._creating_stdio += 1
                try:
                    log.info("[%s] creating new session", name)
                    session = self._make_session(name, cfg)
                finally:
                    if is_stdio:
                        with self._lock:
                            self._creating_stdio -= 1
                            self._slot_freed.notify_all()
                with self._lock:
                    # A parallel path cannot have inserted one (create_lock),
                    # but evict()/shutdown() may have run meanwhile; last
                    # writer wins and the loser is stopped, never leaked.
                    existing = self._pool.get(name)
                    if existing is not None and existing.is_alive():
                        session.stop()
                        session = existing
                    else:
                        self._pool[name] = session
                    if lease:
                        session.inflight += 1
                    self._was_empty = False
                break
        # [T-mcp-daemon-idle-selfkill] Outside the lock: the pool now holds a
        # live session, so cancel any pending exit grace.
        self._on_active()
        return session

    def peek(self, name):
        """[T-coding-m15-mcp-tokens] The live session for `name`, or None.
        Never creates one."""
        with self._lock:
            session = self._pool.get(name)
            if session is not None and session.is_alive():
                return session
            return None

    def release(self, session):
        """End a lease taken by get(lease=True). The session counts as used
        now, so a long request finishing does not leave it looking stale."""
        with self._lock:
            session.inflight = max(0, session.inflight - 1)
            session.last_activity = time.time()
            self._slot_freed.notify_all()

    def call_with_retry(self, name, fn):
        for attempt in range(2):
            session = self.get(name, lease=True)
            try:
                return fn(session)
            except MCPError as exc:
                if exc.code in ("STDIO_CRASH", "TIMEOUT") and attempt == 0:
                    log.warning("[%s] %s, retrying", name, exc.code)
                    self.evict(name)
                    continue
                raise
            finally:
                self.release(session)

    def evict(self, name):
        """Remove `name` from the pool and stop it. When called from get()
        (lock already held) the stop completes before the caller goes on to
        spawn a replacement."""
        with self._lock:
            session = self._pool.pop(name, None)
            if session is not None:
                self._slot_freed.notify_all()
        if session:
            session.stop()

    def gc(self):
        """TTL scan: evict idle-too-long or dead servers. Returns the live count
        and fires on_empty when the pool just became empty."""
        now = time.time()
        to_evict = []
        with self._lock:
            for name, session in list(self._pool.items()):
                if now - session.last_activity > TTL_SECONDS and session.inflight == 0:
                    log.info("[%s] TTL expired, killing", name)
                    to_evict.append(name)
                elif not session.is_alive():
                    log.warning("[%s] process died, evicting", name)
                    to_evict.append(name)
        for name in to_evict:
            self.evict(name)
        # [T-mcp-daemon-idle-selfkill] GH#233. Fire on_empty only on a genuine
        # non-empty -> empty transition (what the docstring always claimed).
        # Firing on every scan of an already-empty pool started the exit grace
        # at daemon birth, so the 60s stamp could already be past due by the
        # time the first call arrived.
        with self._lock:
            alive = len(self._pool)
            just_emptied = alive == 0 and not self._was_empty
            self._was_empty = alive == 0
        if just_emptied:
            self._on_empty()
        return alive

    def alive_servers(self):
        with self._lock:
            return list(self._pool.keys())

    def shutdown(self):
        with self._lock:
            sessions = list(self._pool.values())
            self._pool.clear()
        for session in sessions:
            session.stop()


# --- daemon server ----------------------------------------------------------

class DaemonServer:
    def __init__(self, port_file, pid_file):
        self.port_file = port_file
        self.pid_file = pid_file
        self._running = True
        self._empty_since = None
        self.pool = MCPPool(on_empty=self._on_pool_empty, on_active=self._on_pool_active)
        # [T-coding-m15-mcp-tokens] server name -> (session it was listed on, tools).
        self._tools_mem = {}
        self._tools_lock = threading.Lock()
        # [T-mcp-speed] Servers with a background tools-cache refresh running.
        self._refreshing = set()

    def tools_for(self, server, refresh=False, spawn=True):
        """[T-coding-m15-mcp-tokens] A server's tools without listing them
        again when nothing can have changed.

        While the server's session is alive, the list read on that session is
        reused (a STDIO server announces a change with
        notifications/tools/list_changed, which drops it). When the server is
        not running, the on-disk copy answers, so reading the catalogue or one
        schema does not start a STDIO server. `refresh` reconnects and re-lists.
        With spawn=False a server that is not running is never started: the
        answer is then None.
        """
        cfg = config.get_server(server)
        if cfg is None:
            raise MCPError("NOT_FOUND", "server '%s' not found" % server)
        if not cfg.get("enabled", True):
            raise MCPError("DISABLED", "server '%s' is disabled" % server)
        if refresh:
            self.pool.evict(server)
            toolcache.drop_tools(server)
            with self._tools_lock:
                self._tools_mem.pop(server, None)
        live = self.pool.peek(server)
        with self._tools_lock:
            entry = self._tools_mem.get(server)
        if live is not None and entry is not None and entry[0] is live and not live.tools_changed:
            return entry[1]
        if live is None and not refresh:
            cached, age = toolcache.load_tools_with_age(server, cfg)
            if cached is not None:
                # [T-mcp-speed] Stale-while-revalidate: a cache older than
                # the soft TTL is served NOW and refreshed in the
                # background, so `tools`/`schema` never wait on a reconnect
                # just to discover the catalogue is unchanged. The hard
                # 24h TTL in toolcache still bounds staleness when refresh
                # keeps failing (then the next call lists synchronously).
                if age is not None and age > TOOLS_SOFT_TTL_SECONDS:
                    self._refresh_tools_in_background(server, cfg)
                return cached
        if not spawn and live is None:
            return None
        holder = {}

        def fetch(session):
            session.tools_changed = False  # cleared before listing, so a change during it is kept
            holder["session"] = session
            return session.list_tools()

        tools = self.pool.call_with_retry(server, fetch)
        with self._tools_lock:
            self._tools_mem[server] = (holder.get("session"), tools)
        toolcache.save_tools(server, cfg, tools)
        return tools

    def _refresh_tools_in_background(self, server, cfg):
        with self._tools_lock:
            if server in self._refreshing:
                return
            self._refreshing.add(server)

        def run():
            try:
                holder = {}

                def fetch(session):
                    session.tools_changed = False
                    holder["session"] = session
                    return session.list_tools()

                tools = self.pool.call_with_retry(server, fetch)
                with self._tools_lock:
                    self._tools_mem[server] = (holder.get("session"), tools)
                toolcache.save_tools(server, cfg, tools)
            except Exception:  # noqa: BLE001 - background: keep serving cache
                log.info("[%s] background tools refresh failed; cache kept", server)
            finally:
                with self._tools_lock:
                    self._refreshing.discard(server)

        threading.Thread(target=run, daemon=True,
                         name="mcp-tools-refresh-%s" % server).start()

    def _known_tools(self, server):
        """The tools list if it can be had without talking to the server."""
        try:
            return self.tools_for(server, spawn=False)
        except Exception:  # noqa: BLE001 - a hint must never fail a request
            return None

    def _on_pool_empty(self):
        if self._empty_since is None:
            self._empty_since = time.time()
            log.info("pool empty, daemon will exit in %ss if no new calls", DAEMON_EXIT_GRACE)

    def _on_pool_active(self):
        """[T-mcp-daemon-idle-selfkill] GH#233. Cancel a pending exit grace as
        soon as the pool has a live session again.

        This is the core of the fix. `_empty_since` used to be cleared ONLY
        inside the 30s watchdog, so a server created between two ticks never
        reset the timer: the daemon would reach `_empty_since + 60s` while the
        user was actively using it, set `_running = False`, and `pool.shutdown()`
        would close every stdio child's stdin. A Node MCP server reading EOF on
        stdin exits cleanly with rc=0 — exactly the reported symptom, on the
        reported 60-120s schedule (a 60s grace quantised to a 30s tick).
        """
        if self._empty_since is not None:
            self._empty_since = None
            log.info("pool active again, exit grace cancelled")

    def handle_request(self, data):
        cmd = data.get("cmd", "")
        server = data.get("server", "")
        try:
            if cmd == "list":
                servers = config.get_servers()
                alive = self.pool.alive_servers()
                rows = []
                for name, cfg in servers.items():
                    enabled = cfg.get("enabled", True)
                    if not data.get("all") and not enabled:
                        continue
                    rows.append({
                        "name": name,
                        "enabled": enabled,
                        "transport": "http" if config.is_http(cfg) else ("stdio" if config.is_stdio(cfg) else "unknown"),
                        "target": cfg.get("url") or cfg.get("command"),
                        "note": cfg.get("note"),
                        "alive": name in alive,
                    })
                return {"ok": True, "result": {"servers": rows, "count": len(rows)}}

            if cmd == "tools":
                # Optional force-refresh: evict the live session first so the
                # next call re-handshakes (fresh initialize + tools/list) —
                # picks up tools the remote server added after we connected.
                # [T-mcp-tools-refresh]
                # [T-coding-m15-mcp-tokens] Served from the session / disk
                # cache; --refresh still reconnects and re-lists.
                tools = self.tools_for(server, refresh=bool(data.get("refresh")))
                return {"ok": True, "result": {"server": server, "tools": tools, "count": len(tools)}}

            if cmd == "call":
                tool = data.get("tool", "")
                args = data.get("args") or {}
                # [T-coding-m15-mcp-tokens] key=value arguments arrive as
                # strings; give them the type the tool's schema declares
                # (issue_number=7 -> 7). Without a schema they stay strings.
                kv = data.get("kv")
                if kv and isinstance(args, dict):
                    try:
                        listed = self.tools_for(server)
                    except MCPError:
                        listed = None
                    spec = next((t for t in listed or [] if isinstance(t, dict) and t.get("name") == tool), None)
                    if spec is not None:
                        args = compact.coerce_args(args, kv, spec)

                def do_call(session):
                    out = session.call_tool(tool, args)
                    if session.tools_changed:
                        toolcache.drop_tools(server)
                    return out

                result = self.pool.call_with_retry(server, do_call)
                return {"ok": True, "result": {"server": server, "tool": tool, "result": result}}

            if cmd == "ping":
                start = time.time()
                self.pool.call_with_retry(server, lambda s: s.ping())
                elapsed = int((time.time() - start) * 1000)
                return {"ok": True, "result": {"server": server, "ok": True, "elapsed_ms": elapsed}}

            if cmd == "shutdown":
                self._running = False
                return {"ok": True, "result": {"shutdown": True}}

            return {"ok": False, "error": "unknown cmd: %s" % cmd, "code": "PARSE_ERROR", "server": server}

        except MCPError as exc:
            code = exc.code
            if code == "MCP_ERROR" and "not found" in (exc.message or "").lower():
                code = "TOOL_NOT_FOUND"
            message = exc.message
            # [T-coding-m15-mcp-tokens] A wrong tool name: say which names are
            # close, so the agent does not need to list the tools again.
            if cmd == "call" and code in ("MCP_ERROR", "TOOL_NOT_FOUND"):
                known = self._known_tools(server)
                wanted = data.get("tool", "")
                if known and not any(isinstance(t, dict) and t.get("name") == wanted for t in known):
                    code = "TOOL_NOT_FOUND"
                    close = compact.closest_names(wanted, known)
                    if close:
                        message = "%s. Did you mean: %s?" % ((message or "unknown tool").rstrip("."), ", ".join(close))
            return {"ok": False, "error": message, "code": code, "server": server}
        except Exception as exc:  # noqa: BLE001 - never crash the connection thread
            log.exception("unexpected error handling %s", cmd)
            return {"ok": False, "error": str(exc), "code": "MCP_ERROR", "server": server}

    def _handle_conn(self, conn):
        try:
            conn.settimeout(CONN_TIMEOUT)
            buf = b""
            while b"\n" not in buf:
                chunk = conn.recv(65536)
                if not chunk:
                    break
                buf += chunk
            if not buf.strip():
                return
            try:
                req = json.loads(buf.split(b"\n")[0])
            except ValueError:
                conn.sendall((json.dumps({"ok": False, "error": "invalid JSON", "code": "PARSE_ERROR"}) + "\n").encode())
                return
            resp = self.handle_request(req)
            conn.sendall((json.dumps(resp, ensure_ascii=False) + "\n").encode())
        except (OSError, socket.timeout) as exc:
            log.warning("connection error: %s", exc)
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _watchdog(self):
        while self._running:
            time.sleep(WATCHDOG_INTERVAL)
            alive = self.pool.gc()
            if alive > 0:
                self._empty_since = None
            elif self._empty_since is not None:
                if time.time() - self._empty_since >= DAEMON_EXIT_GRACE:
                    log.info("pool empty past grace, daemon exiting")
                    self._running = False
                    break

    def run(self):
        # Loopback TCP on an ephemeral port (AF_UNIX is unavailable on iSH
        # fakefs). Publish the chosen port so the CLI knows where to connect.
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", 0))
        port = srv.getsockname()[1]
        srv.listen(16)
        srv.settimeout(1.0)  # wake periodically so _running flips take effect
        tmp = self.port_file + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(str(port))
        os.replace(tmp, self.port_file)
        log.info("daemon listening on 127.0.0.1:%s pid=%s ttl=%ss stdio_cap=%s",
                 port, os.getpid(), TTL_SECONDS, self.pool._stdio_cap())

        def _sigterm(*_):
            log.info("SIGTERM received")
            self._running = False
        signal.signal(signal.SIGTERM, _sigterm)

        watchdog = threading.Thread(target=self._watchdog, daemon=True)
        watchdog.start()

        try:
            while self._running:
                try:
                    conn, _ = srv.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                threading.Thread(target=self._handle_conn, args=(conn,), daemon=True).start()
        finally:
            self._cleanup(srv)

    def _cleanup(self, srv):
        log.info("daemon shutting down, stopping all servers")
        self.pool.shutdown()
        try:
            srv.close()
        except OSError:
            pass
        for path in (self.port_file, self.pid_file):
            try:
                os.unlink(path)
            except OSError:
                pass
        log.info("daemon exited cleanly")
