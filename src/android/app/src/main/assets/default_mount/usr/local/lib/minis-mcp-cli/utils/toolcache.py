"""[T-coding-m15-mcp-tokens] Files next to servers.json that the CLI keeps.

  tools-cache/<server>.json  the last tools/list of a server, so `tools` and
                             `schema` can answer without starting a STDIO
                             server that is not running. Keyed by a hash of
                             the server's config (a changed command/url is a
                             miss) and dropped after TOOLS_TTL_SECONDS, by
                             `--refresh`, or when the server announces
                             notifications/tools/list_changed.
  tool-prefs.json            {"disabled": {"<server>": ["tool", ...]}}, written
                             by the app (Settings > MCP > Test > tool switch).
                             A tool listed there is never shown and cannot be
                             called.
  results (RESULTS_DIR)      full text of results that were cut, and images.

No secret is written: the cache key is a SHA-256 over the transport fields and
the NAMES of env/header entries; values are never read into it.
"""

import base64
import hashlib
import json
import os
import re
import time

from utils import config

TOOLS_TTL_SECONDS = 24 * 3600
TOOLS_TTL_ENV = "MINIS_MCP_TOOLS_TTL"
RESULTS_DIR = "/tmp/minis-mcp-results"
RESULTS_KEEP = 30

_SAFE = re.compile(r"[^A-Za-z0-9._-]")


def _safe(name):
    return _SAFE.sub("_", str(name))[:80] or "_"


def cache_dir():
    return os.path.join(config.CONFIG_DIR, "tools-cache")


def prefs_path():
    return os.path.join(config.CONFIG_DIR, "tool-prefs.json")


def _cache_path(name):
    # The hash keeps two names that sanitise to the same text apart.
    digest = hashlib.sha256(str(name).encode("utf-8")).hexdigest()[:8]
    return os.path.join(cache_dir(), "%s-%s.json" % (_safe(name), digest))


def config_key(cfg):
    cfg = cfg or {}
    ident = {
        "url": cfg.get("url"),
        "command": cfg.get("command"),
        "args": cfg.get("args") or [],
        "env": sorted((cfg.get("env") or {}).keys()),
        "headers": sorted((cfg.get("headers") or {}).keys()),
    }
    blob = json.dumps(ident, sort_keys=True, ensure_ascii=False)
    return hashlib.sha256(blob.encode("utf-8")).hexdigest()


def ttl_seconds(env=None):
    raw = (os.environ if env is None else env).get(TOOLS_TTL_ENV)
    try:
        value = int(str(raw).strip())
        if value >= 0:
            return value
    except (TypeError, ValueError):
        pass
    return TOOLS_TTL_SECONDS


def load_tools(name, cfg, now=None):
    """The cached tools list, or None (missing, other config, too old, broken)."""
    tools, _age = load_tools_with_age(name, cfg, now=now)
    return tools


def load_tools_with_age(name, cfg, now=None):
    """(tools, age_seconds) or (None, None). [T-mcp-speed] The age lets the
    daemon serve a still-valid cache instantly and refresh it in the
    background (stale-while-revalidate) instead of making the first
    `tools` after the TTL pay a full reconnect + list."""
    try:
        with open(_cache_path(name), "r", encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError):
        return None, None
    if not isinstance(data, dict) or data.get("key") != config_key(cfg):
        return None, None
    tools = data.get("tools")
    saved = data.get("saved")
    if not isinstance(tools, list) or not isinstance(saved, (int, float)):
        return None, None
    now = time.time() if now is None else now
    if now - saved > ttl_seconds() or saved > now + 300:
        return None, None
    return tools, max(0.0, now - saved)


def save_tools(name, cfg, tools, now=None):
    try:
        os.makedirs(cache_dir(), exist_ok=True)
        path = _cache_path(name)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"v": 1, "server": name, "key": config_key(cfg),
                       "saved": time.time() if now is None else now, "tools": tools},
                      f, ensure_ascii=False, separators=(",", ":"))
        os.replace(tmp, path)
        return True
    except OSError:
        return False


def drop_tools(name):
    try:
        os.unlink(_cache_path(name))
    except OSError:
        pass


def disabled_tools(name):
    """Names of the tools switched off for `name` (empty on any problem: a
    broken prefs file must not hide every tool or block every call)."""
    try:
        with open(prefs_path(), "r", encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError):
        return set()
    disabled = data.get("disabled") if isinstance(data, dict) else None
    names = disabled.get(name) if isinstance(disabled, dict) else None
    if not isinstance(names, list):
        return set()
    return set(n for n in names if isinstance(n, str))


def _prune(directory, keep):
    try:
        entries = [os.path.join(directory, n) for n in os.listdir(directory)]
        entries = [p for p in entries if os.path.isfile(p)]
        entries.sort(key=lambda p: os.stat(p).st_mtime, reverse=True)
        for old in entries[keep:]:
            os.unlink(old)
    except OSError:
        pass


def _result_path(server, tool, ext):
    os.makedirs(RESULTS_DIR, exist_ok=True)
    _prune(RESULTS_DIR, RESULTS_KEEP - 1)
    stamp = time.strftime("%H%M%S") + "-%03d" % (int(time.time() * 1000) % 1000)
    return os.path.join(RESULTS_DIR, "%s-%s-%s%s" % (_safe(server)[:24], _safe(tool)[:32], stamp, ext))


def save_result_text(server, tool, text):
    """Write a full result to a file the agent can grep; return its path or None."""
    try:
        path = _result_path(server, tool, ".txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        return path
    except OSError:
        return None


_EXT = {"image/png": ".png", "image/jpeg": ".jpg", "image/gif": ".gif", "image/webp": ".webp",
        "audio/wav": ".wav", "audio/mpeg": ".mp3", "audio/ogg": ".ogg"}


def save_result_blob(server, tool, kind, mime, data):
    """Decode a base64 image/audio part into a file; return its path or None."""
    try:
        raw = base64.b64decode(data, validate=False)
        path = _result_path(server, tool, _EXT.get(mime, ".bin"))
        with open(path, "wb") as f:
            f.write(raw)
        return path
    except (OSError, ValueError):
        return None
