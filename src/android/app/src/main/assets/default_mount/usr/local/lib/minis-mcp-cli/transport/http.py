"""HTTP MCP transport — JSON-RPC 2.0 over HTTP POST.

Flow: initialize -> tools/list / tools/call. Supports the streamable-HTTP MCP
endpoints (single POST returning either application/json or an SSE
`text/event-stream` body, both of which we parse for the JSON-RPC reply).

`$ENV_VAR` references in headers (and URL) are expanded from the process
environment so secrets live in env, not the config file. 5-minute timeout.

Errors are raised as `MCPError(code, message)`; main.py renders the unified
{"error","code","server"} envelope.
"""

import json
import sys
import os
import re
import threading
import time

# [T-mcp-speed] httpx is imported lazily, on first actual HTTP use. It is a
# heavy import (httpcore/h11/certifi) under PRoot/iSH, and main.py imports
# this module for MCPError on EVERY CLI invocation -- including `list`,
# `add` and cache-served `tools`, which never touch the network. The daemon
# pays the import once; the CLI now pays it never (its requests go to the
# daemon over loopback). Same late-install recovery the iOS copy has: a
# daemon started before httpx was installed picks it up on the next request
# instead of failing until `minis-mcp-cli shutdown`.
httpx = None


def _load_httpx():
    global httpx
    if httpx is None:
        import importlib
        importlib.invalidate_caches()
        try:
            httpx = importlib.import_module("httpx")
        except ImportError:
            return None
    return httpx


TIMEOUT_SECONDS = 300  # 5 min, the tools/call read budget
# [T-mcp-speed] Connect/write/pool get their own small budgets. A single
# scalar timeout applied the 300s call budget to TCP connect too, so a dead
# or black-holed server hung a connect for five minutes instead of failing
# fast. Handshake/list reads are capped well below the call budget: a server
# that cannot answer initialize/tools/list in a minute is not going to.
CONNECT_TIMEOUT_SECONDS = 10
HANDSHAKE_TIMEOUT_SECONDS = 60

# $VAR and $$VAR both expand from the process env; the UI picker emits $$VAR to
# make a reference visually explicit. The optional second `$` is consumed in the
# same match (no double-expansion), so $$VAR / $${VAR} resolve identically to
# $VAR / ${VAR}.
_ENV_RE = re.compile(r"\$\$?\{?([A-Za-z_][A-Za-z0-9_]*)\}?")


# [FEAT-261021-14 G3] Settings > Network "MCP" scope. While its local entry
# runs, the app exports MINIS_MCP_PROXY = the entry's HTTP front with the
# `mcp` tag (http://mcp:<password>@127.0.0.1:<port>); the entry then sends
# each request direct, through the tailnet or through a proxy, as the MCP
# route says. The shell's own proxy variables are ignored for MCP traffic
# then: the MCP scope decides, not the shell's. Unset (the entry is off, or
# an older app) = exactly as before. A server on this device's loopback is
# never proxied.
MCP_PROXY_ENV = "MINIS_MCP_PROXY"


def proxy_kwargs(url, env=None):
    """httpx keyword arguments routing a request to `url` per the MCP scope."""
    proxy = (os.environ if env is None else env).get(MCP_PROXY_ENV, "").strip()
    if not proxy:
        return {}
    from urllib.parse import urlsplit
    try:
        host = (urlsplit(url).hostname or "").lower()
    except ValueError:
        host = ""
    if host in ("localhost", "::1") or host.startswith("127."):
        return {"trust_env": False}
    version = tuple(int(p) for p in re.findall(r"\d+", getattr(_load_httpx(), "__version__", "0"))[:2])
    # `proxy=` since httpx 0.26; `proxies=` before (removed in 0.28).
    key = "proxy" if version >= (0, 26) else "proxies"
    return {key: proxy, "trust_env": False}


class MCPError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message


_warned_unset = set()


def expand_env(value):
    """Replace $VAR / ${VAR} / $$VAR / $${VAR} with the environment value (empty
    if unset).

    An unset name - missing, or disabled in Settings -> Environment Variables,
    which keeps it out of the environment - still expands to "" so the call
    goes ahead, but says so once per name on stderr instead of failing later
    with a puzzling 401."""
    if not isinstance(value, str):
        return value

    def _sub(m):
        name = m.group(1)
        found = os.environ.get(name)
        if found is None:
            if name not in _warned_unset:
                _warned_unset.add(name)
                sys.stderr.write(
                    "minis-mcp: warning: $%s is not set (missing, or disabled in "
                    "Settings -> Environment Variables); using an empty string\n" % name
                )
            return ""
        return found

    return _ENV_RE.sub(_sub, value)


def _expand_headers(headers):
    out = {}
    for k, v in (headers or {}).items():
        out[k] = expand_env(v)
    return out


def _parse_response(resp):
    """Extract the JSON-RPC object from either a JSON body or an SSE stream."""
    ctype = resp.headers.get("content-type", "")
    text = resp.text
    if "text/event-stream" in ctype:
        # SSE: pull the last `data:` payload that parses as JSON-RPC.
        result = None
        for line in text.splitlines():
            line = line.strip()
            if line.startswith("data:"):
                payload = line[len("data:"):].strip()
                try:
                    result = json.loads(payload)
                except ValueError:
                    continue
        if result is None:
            raise MCPError("PARSE_ERROR", "no JSON-RPC payload in SSE stream")
        return result
    try:
        return json.loads(text)
    except ValueError as exc:
        raise MCPError("PARSE_ERROR", "invalid JSON response: %s" % exc)


# --- OAuth token bridge ------------------------------------------------------
#
# [T-mcp-static-oauth] Servers whose config carries an `oauth` object are
# authorized natively (the app runs the PKCE Authorization Code flow and owns
# the Keychain-backed credentials). The native side materializes a token
# bridge file the guest can read:
#
#     /var/minis/mcp-servers/oauth/<server>.json
#     { "access_token": "...", "expires_at": 1789999999,
#       "refresh_token": "...", "token_endpoint": "https://...",
#       "client_id": "...", "client_secret": "..." }        # secret optional
#
# The transport attaches `Authorization: Bearer <access_token>` and, on 401 or
# a token that is already past `expires_at`, performs a standard
# refresh_token grant against `token_endpoint` and rewrites the bridge file
# (so the native side and later calls see the fresh token). If refresh is
# impossible/fails, AUTH_REQUIRED tells the agent/user to re-authorize in
# Settings → MCP Integrations. The bridge file lives OUTSIDE servers.json on
# purpose: servers.json syncs across devices via iCloud, tokens must not.

OAUTH_DIR = "/var/minis/mcp-servers/oauth"


def _oauth_token_path(server_name):
    return os.path.join(OAUTH_DIR, "%s.json" % server_name)


def _authorize_deeplink(server_name):
    """[T-mcp-oauth-deeplink] Markdown link that jumps straight to the
    server's edit form in the app (where the Authorize button is). The agent
    relays error text verbatim, so chat renders this as a tappable link.
    Server names may contain URL-unsafe chars — percent-encode the path
    segment; the iOS/Android deep-link routers decode it back."""
    from urllib.parse import quote
    return "[Authorize](minis://settings/mcp-servers/%s)" % quote(server_name, safe="")


def _load_oauth_tokens(server_name):
    """Read the host-written OAuth bridge file for `server_name`.

    [issue #380] The three ways this returns None are NOT equivalent, and
    collapsing them is what made the bug invisible:

      * FileNotFoundError - genuinely not authorized yet, or the host wrote into
        an App Group this sandbox cannot see because /var/minis/mcp-servers is a
        local placeholder directory shadowing the symlink. Identical from here,
        so the absolute path is logged: an empty real directory at that path is
        the tell.
      * OSError - permission/IO. The file is there and unreadable, which is a
        very different problem from "not authorized" and used to look the same.
      * ValueError - present but corrupt (a truncated or partial write).

    Diagnostics go to stderr, never stdout: stdout carries the JSON the agent
    parses.
    """
    path = _oauth_token_path(server_name)
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        sys.stderr.write(
            "[minis-mcp-cli] no OAuth token for %r at %s "
            "(not authorized yet, or the host directory is not reachable from the sandbox)\n"
            % (server_name, path)
        )
        return None
    except OSError as exc:
        sys.stderr.write(
            "[minis-mcp-cli] OAuth token for %r at %s is unreadable: %s\n"
            % (server_name, path, exc)
        )
        return None
    except ValueError as exc:
        sys.stderr.write(
            "[minis-mcp-cli] OAuth token for %r at %s is corrupt: %s\n"
            % (server_name, path, exc)
        )
        return None


def _save_oauth_tokens(server_name, tokens):
    try:
        os.makedirs(OAUTH_DIR, exist_ok=True)
        tmp = _oauth_token_path(server_name) + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(tokens, f)
        os.replace(tmp, _oauth_token_path(server_name))
        try:
            os.chmod(_oauth_token_path(server_name), 0o600)
        except OSError:
            pass
    except OSError:
        pass  # best-effort; next call refreshes again


class HTTPTransport:
    def __init__(self, server, server_name):
        self.url = expand_env(server.get("url", ""))
        self.headers = _expand_headers(server.get("headers"))
        self.server_name = server_name
        self.oauth_cfg = server.get("oauth") if isinstance(server.get("oauth"), dict) else None
        self._id = 0
        self._session_id = None
        # [T-mcp-http-reinit] True once a handshake has completed for this
        # transport instance. The daemon reuses one HTTPTransport across calls,
        # so re-running initialize() every call made a STATEFUL streamable-HTTP
        # server (one that returns Mcp-Session-Id) reject the 2nd+ call with
        # HTTP 400 "Server already initialized". Tracked separately from
        # _session_id because a stateless server never sets _session_id yet
        # still must not be re-initialized.
        self._initialized = False
        # [T-mcp-speed] One pooled httpx.Client per transport (per origin /
        # proxy route), reused for every request. The old code called the
        # module-level httpx.post(), which builds a throwaway client+pool
        # per request: initialize + notifications/initialized + tools/list
        # (+ resources/prompts in the test probe) each paid a fresh DNS +
        # TCP + TLS handshake. Measured against mcp.context7.com from a
        # desktop VM: 5 requests = 2.64s unpooled vs 0.69s pooled; on a
        # phone (PRoot, mobile RTT) each handshake costs far more, which
        # is most of the reported >12s connect. httpx.Client is
        # thread-safe, so parallel list calls can share it.
        self._clients = {}
        self._clients_lock = threading.Lock()
        # Serializes id allocation + session-id capture when list calls
        # run in parallel on this transport.
        self._state_lock = threading.Lock()

    def _next_id(self):
        with self._state_lock:
            self._id += 1
            return self._id

    @staticmethod
    def _timeout(read_seconds):
        return httpx.Timeout(
            connect=CONNECT_TIMEOUT_SECONDS,
            read=read_seconds,
            write=30,
            pool=CONNECT_TIMEOUT_SECONDS,
        )

    def _client_for(self, url):
        """The pooled client for `url`'s route, created on first use.

        Keyed by the proxy route (the MCP-scope proxy can differ per host
        only in the loopback exemption), so keep-alive connections are
        reused across requests to the same server and the OAuth token
        endpoint shares the pool when it routes the same way."""
        kwargs = proxy_kwargs(url)
        key = (kwargs.get("proxy") or kwargs.get("proxies") or "",
               kwargs.get("trust_env", True))
        with self._clients_lock:
            client = self._clients.get(key)
            if client is None:
                client = httpx.Client(
                    timeout=self._timeout(TIMEOUT_SECONDS),
                    limits=httpx.Limits(
                        max_connections=8,
                        max_keepalive_connections=4,
                        keepalive_expiry=120,
                    ),
                    follow_redirects=True,
                    **kwargs,
                )
                self._clients[key] = client
            return client

    def _drop_clients(self):
        """Forget pooled connections (a stale keep-alive socket is the usual
        cause of a connect error on a warm transport); the next request
        builds a fresh pool."""
        with self._clients_lock:
            clients = list(self._clients.values())
            self._clients.clear()
        for client in clients:
            try:
                client.close()
            except Exception:  # noqa: BLE001 - best effort
                pass

    def close(self):
        self._drop_clients()

    # -- OAuth helpers -------------------------------------------------------

    def _oauth_access_token(self, force_refresh=False):
        """Current access token for an oauth server, refreshing if expired or
        forced. Raises AUTH_REQUIRED when no usable token can be produced."""
        tokens = _load_oauth_tokens(self.server_name)
        if not tokens or not tokens.get("access_token"):
            raise MCPError("AUTH_REQUIRED", (
                "server '%s' uses OAuth but has no stored token — tap %s to "
                "open its settings page and sign in"
                % (self.server_name, _authorize_deeplink(self.server_name))))
        import time as _time
        expired = False
        exp = tokens.get("expires_at")
        if isinstance(exp, (int, float)) and exp > 0:
            expired = _time.time() > (exp - 60)  # refresh 60s early
        if force_refresh or expired:
            refreshed = self._oauth_refresh(tokens)
            if refreshed:
                return refreshed["access_token"]
            if force_refresh or expired:
                raise MCPError("AUTH_REQUIRED", (
                    "server '%s' OAuth token expired and refresh failed — "
                    "tap %s to re-authorize"
                    % (self.server_name, _authorize_deeplink(self.server_name))))
        return tokens["access_token"]

    def _oauth_refresh(self, tokens):
        """refresh_token grant → rewrite the bridge file. Returns the new token
        dict or None."""
        refresh_token = tokens.get("refresh_token")
        token_endpoint = tokens.get("token_endpoint")
        client_id = tokens.get("client_id")
        if not (refresh_token and token_endpoint and client_id) or _load_httpx() is None:
            return None
        form = {
            "grant_type": "refresh_token",
            "refresh_token": refresh_token,
            "client_id": client_id,
        }
        if tokens.get("client_secret"):
            form["client_secret"] = tokens["client_secret"]
        # [T-mcp-oauth-resource] RFC 8707 Resource Indicator, required by the
        # MCP auth spec on every token request. The native side writes the
        # canonical server URI into the bridge file; reuse it verbatim.
        if tokens.get("resource"):
            form["resource"] = tokens["resource"]
        try:
            resp = self._client_for(token_endpoint).post(
                token_endpoint, data=form,
                timeout=self._timeout(30))
        except httpx.HTTPError:
            return None
        if resp.status_code >= 400:
            return None
        try:
            payload = resp.json()
        except ValueError:
            return None
        access = payload.get("access_token")
        if not access:
            return None
        import time as _time
        new_tokens = dict(tokens)
        new_tokens["access_token"] = access
        # Some providers rotate the refresh token on every grant.
        if payload.get("refresh_token"):
            new_tokens["refresh_token"] = payload["refresh_token"]
        if payload.get("expires_in"):
            try:
                new_tokens["expires_at"] = int(_time.time()) + int(payload["expires_in"])
            except (TypeError, ValueError):
                pass
        _save_oauth_tokens(self.server_name, new_tokens)
        return new_tokens

    def _post(self, method, params=None, notify=False, _oauth_retried=False,
              read_timeout=None, _connect_retried=False):
        if _load_httpx() is None:
            raise MCPError("CONNECTION_ERROR", "httpx unavailable: install it in the shell with "
                           "`apk add py3-httpx` (or `pip install httpx`), then retry")
        body = {"jsonrpc": "2.0", "method": method}
        if not notify:
            body["id"] = self._next_id()
        if params is not None:
            body["params"] = params
        # Force the MCP Streamable HTTP (2025-03-26) required Accept and
        # Content-Type regardless of how the user configured server.headers.
        # setdefault is case-sensitive, so a user-supplied "accept" /
        # "content-type" (any casing) or an incomplete Accept that omits
        # text/event-stream would slip through and some gateways reject it
        # (e.g. 401 "oauth token is not found"). Drop any case-variant of these
        # two keys, then set the canonical values; all other headers
        # (Authorization, etc.) keep their original casing and value.
        headers = {
            k: v for k, v in self.headers.items()
            if k.lower() not in ("accept", "content-type")
        }
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json, text/event-stream"
        # [T-mcp-static-oauth] OAuth servers get their Authorization from the
        # native-materialized token bridge, overriding any static header.
        if self.oauth_cfg is not None:
            headers["Authorization"] = "Bearer %s" % self._oauth_access_token(
                force_refresh=_oauth_retried)
        with self._state_lock:
            session_id = self._session_id
        if session_id:
            headers["Mcp-Session-Id"] = session_id
        if read_timeout is None:
            read_timeout = TIMEOUT_SECONDS
        try:
            resp = self._client_for(self.url).post(
                self.url, json=body, headers=headers,
                timeout=self._timeout(read_timeout),
            )
        except httpx.ConnectError:
            # [T-mcp-speed] A connect error means the request never reached
            # the server (stale keep-alive socket, transient DNS/TCP), so
            # one retry on a fresh pool is safe even for tools/call -- and
            # far cheaper than surfacing a spurious failure to the agent,
            # which would retry the whole tool turn.
            if _connect_retried:
                raise MCPError("CONNECTION_ERROR", "could not connect to %s" % self.url)
            self._drop_clients()
            time.sleep(0.3)
            return self._post(method, params=params, notify=notify,
                              _oauth_retried=_oauth_retried,
                              read_timeout=read_timeout, _connect_retried=True)
        except httpx.TimeoutException:
            raise MCPError("TIMEOUT", "request timed out after %ds" % read_timeout)
        except httpx.HTTPError as exc:
            raise MCPError("CONNECTION_ERROR", str(exc))
        # Capture a session id handed back by the server (streamable-HTTP).
        sid = resp.headers.get("mcp-session-id")
        if sid:
            with self._state_lock:
                self._session_id = sid
        # [T-mcp-static-oauth] 401 on an oauth server: refresh once and retry
        # the same request; a second 401 falls through to AUTH_REQUIRED via
        # _oauth_access_token(force_refresh=True) on the retry, or to the
        # generic error below if refresh succeeded but the server still 401s.
        if resp.status_code == 401 and self.oauth_cfg is not None and not _oauth_retried:
            return self._post(method, params=params, notify=notify, _oauth_retried=True,
                              read_timeout=read_timeout)
        if resp.status_code >= 400:
            raise MCPError(
                "CONNECTION_ERROR", "HTTP %d: %s" % (resp.status_code, resp.text[:200])
            )
        if notify:
            return None
        rpc = _parse_response(resp)
        if isinstance(rpc, dict) and rpc.get("error"):
            err = rpc["error"]
            raise MCPError("MCP_ERROR", err.get("message", json.dumps(err)))
        return rpc.get("result") if isinstance(rpc, dict) else rpc

    def initialize(self):
        handshake = min(TIMEOUT_SECONDS, HANDSHAKE_TIMEOUT_SECONDS)
        result = self._post(
            "initialize",
            {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "minis-mcp-cli", "version": "1.0.0"},
            },
            read_timeout=handshake,
        )
        # MCP requires a notifications/initialized after a successful init.
        try:
            self._post("notifications/initialized", notify=True,
                       read_timeout=handshake)
        except MCPError:
            pass
        self._initialized = True
        return result

    def _ensure_initialized(self):
        """[T-mcp-http-reinit] Handshake once per transport lifetime, not once
        per call. A stateful streamable-HTTP server tracks the session and
        rejects a duplicate `initialize` (HTTP 400 "Server already
        initialized"); a stateless server tolerates re-init but gains nothing
        from it. Either way, one handshake is correct."""
        if not self._initialized:
            self.initialize()

    def _reset_session(self):
        """Forget the current session so the next call re-handshakes from
        scratch. Used for self-healing when the server reports the session is
        stale/unknown."""
        self._session_id = None
        self._initialized = False

    @staticmethod
    def _is_session_error(err):
        """True when an MCPError indicates the session state disagrees with the
        server — i.e. re-handshaking is the right recovery. Covers a duplicate
        initialize being rejected AND a server that has forgotten our session
        (restart / eviction), both of which self-heal by a fresh handshake."""
        msg = str(err).lower()
        return (
            "already initialized" in msg
            or "session" in msg          # "no valid session", "session expired/not found", …
        )

    def _call_with_reconnect(self, do_call):
        """Run `do_call` after ensuring a handshake, and if it fails with a
        session-state error, drop the session and retry ONCE from a fresh
        handshake. One retry only, so a persistently broken server surfaces the
        real error instead of looping."""
        self._ensure_initialized()
        try:
            return do_call()
        except MCPError as exc:
            if not self._is_session_error(exc):
                raise
            self._reset_session()
            self.initialize()
            return do_call()

    def list_method(self, method, key):
        """One list call (tools/resources/prompts), following nextCursor.

        [T-mcp-speed] Pagination was previously ignored, silently truncating
        large catalogues; pages are fetched on the pooled connection, so
        each extra page is one warm round trip. Capped so a server handing
        out cursors forever cannot loop the client."""
        items = []
        cursor = None
        for _ in range(50):
            params = {"cursor": cursor} if cursor else None
            result = self._call_with_reconnect(
                lambda: self._post(
                    method, params,
                    read_timeout=min(TIMEOUT_SECONDS, HANDSHAKE_TIMEOUT_SECONDS)))
            result = result or {}
            page = result.get(key)
            if isinstance(page, list):
                items.extend(page)
            cursor = result.get("nextCursor")
            if not cursor:
                break
        return items

    def list_tools(self):
        return self.list_method("tools/list", "tools")

    def call_tool(self, tool, arguments):
        return self._call_with_reconnect(
            lambda: self._post("tools/call", {"name": tool, "arguments": arguments or {}})
        )

    def ping(self):
        """Reachability check.

        [T-mcp-speed] The old ping dropped the warm session and paid a full
        re-handshake (initialize + notifications/initialized, each then on
        a fresh TLS connection) -- and left the NEXT real call to reuse
        that session, so ping was the expensive path. Now: no session yet
        -> handshake (that IS the reachability proof, and it warms the
        session for the next call); warm session -> one `ping` request on
        the pooled connection, falling back to tools/list for servers
        that do not implement ping, with the usual session self-heal."""
        if not self._initialized:
            self.initialize()
            return True
        try:
            self._call_with_reconnect(
                lambda: self._post(
                    "ping",
                    read_timeout=min(TIMEOUT_SECONDS, HANDSHAKE_TIMEOUT_SECONDS)))
        except MCPError as exc:
            if "method not found" not in str(exc).lower() and "-32601" not in str(exc):
                raise
            self.list_tools()
        return True
