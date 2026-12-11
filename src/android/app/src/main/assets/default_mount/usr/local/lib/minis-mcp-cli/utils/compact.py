"""[T-coding-m15-mcp-tokens] What the agent reads, made small.

Pure functions (no I/O, no daemon): the tool catalogue, one tool's minified
schema, the rendering of a tools/call result, key=value coercion and the
output cap. main.py does the printing; tests import this module directly.

Why: `tools <server>` used to print the raw tools/list array (25 tools is
about 26,000 characters) and `call` wrapped the tool's text in a JSON envelope
that escaped every quote and newline. Both land in the conversation and are
re-sent with every later request.
"""

import json
import re

# Catalogue caps. A catalogue never exceeds CATALOGUE_MAX_CHARS: past it the
# remaining tools are listed by name only, and the header says how to filter.
DESC_CAP = 100
DESC_CAP_MANY = 60          # used when a server has more than MANY_TOOLS tools
MANY_TOOLS = 40
PARAMS_SHOWN = 8
CATALOGUE_MAX_CHARS = 6000
SEARCH_MAX_HITS = 15

# Result cap (characters). Past it the full text goes to a file and the agent
# gets the head plus the path. 0 disables.
DEFAULT_MAX_OUTPUT_CHARS = 20000
MAX_OUTPUT_ENV = "MINIS_MCP_MAX_OUTPUT_CHARS"

_WS = re.compile(r"\s+")

# Annotation-only JSON Schema keywords: removing them never changes which
# inputs are valid or what a field means.
_DROP_ALWAYS = ("$schema", "$id", "$comment", "examples", "example")
# Keywords whose value is a map of NAME -> schema (the names are data).
_NAME_MAPS = ("properties", "patternProperties", "$defs", "definitions", "dependentSchemas")
# Keywords whose value is one schema.
_ONE_SCHEMA = ("items", "additionalProperties", "not", "if", "then", "else",
               "contains", "propertyNames", "unevaluatedProperties", "unevaluatedItems")
# Keywords whose value is a list of schemas.
_SCHEMA_LISTS = ("anyOf", "oneOf", "allOf", "prefixItems")


def one_line(text, cap):
    """First sentence (or line) of `text`, whitespace collapsed, at most `cap`
    characters (an ellipsis marks a cut)."""
    text = (text or "").strip()
    if not text:
        return ""
    first = text.split("\n", 1)[0].strip()
    m = re.search(r"(?<=[.!?])\s", first)
    if m and m.start() >= 20:
        first = first[:m.start()]
    first = _WS.sub(" ", first)
    if len(first) > cap:
        first = first[:max(1, cap - 1)].rstrip() + "…"
    return first


def _norm(name):
    return re.sub(r"[^a-z0-9]", "", str(name).lower())


def minify_schema(schema, name=None):
    """A JSON Schema with the same meaning and fewer characters.

    Removed: `$schema`, `$id`, `$comment`, `examples`; `additionalProperties:
    false` (the server still rejects unknown arguments; the agent only passes
    what is listed); a `title` that repeats the property name or sits next to
    a description; an empty `required`. Descriptions keep their words, with
    runs of whitespace collapsed. Never touched: type, enum, const, default,
    required, format, numeric and length limits, and anything inside
    enum/const/default values.
    """
    if isinstance(schema, list):
        return [minify_schema(s) for s in schema]
    if not isinstance(schema, dict):
        return schema
    out = {}
    for key, value in schema.items():
        if key in _DROP_ALWAYS:
            continue
        if key == "additionalProperties" and value is False:
            continue
        if key == "required" and value == []:
            continue
        if key == "title" and isinstance(value, str):
            if schema.get("description") or (name is not None and _norm(value) == _norm(name)):
                continue
        if key == "description" and isinstance(value, str):
            out[key] = _WS.sub(" ", value).strip()
            continue
        if key in _NAME_MAPS and isinstance(value, dict):
            out[key] = {k: minify_schema(v, k) for k, v in value.items()}
            continue
        if key in _ONE_SCHEMA and isinstance(value, dict):
            out[key] = minify_schema(value)
            continue
        if key in _SCHEMA_LISTS and isinstance(value, list):
            out[key] = [minify_schema(v) for v in value]
            continue
        out[key] = value
    return out


def dumps(obj):
    """One-line JSON without the spaces json.dumps adds after , and :."""
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def _schema_of(tool):
    schema = tool.get("inputSchema")
    return schema if isinstance(schema, dict) else {}


def signature(tool):
    """`name(a*, b, c)`: argument names in schema order, `*` marks required."""
    schema = _schema_of(tool)
    props = schema.get("properties")
    props = props if isinstance(props, dict) else {}
    required = schema.get("required")
    required = set(required) if isinstance(required, list) else set()
    names = list(props.keys())
    # Required arguments first, each group in schema order.
    names = [n for n in names if n in required] + [n for n in names if n not in required]
    shown = [n + ("*" if n in required else "") for n in names[:PARAMS_SHOWN]]
    if len(names) > PARAMS_SHOWN:
        shown.append("+%d" % (len(names) - PARAMS_SHOWN))
    return "%s(%s)" % (tool.get("name", ""), ", ".join(shown))


def sorted_tools(tools):
    """By name, so the same server always prints the same bytes (a stable
    text keeps the provider's prompt cache valid)."""
    return sorted((t for t in tools if isinstance(t, dict) and t.get("name")),
                  key=lambda t: str(t.get("name")))


def without_disabled(tools, disabled):
    """(visible tools, how many were hidden)."""
    disabled = set(disabled or ())
    if not disabled:
        return list(tools), 0
    visible = [t for t in tools if not (isinstance(t, dict) and t.get("name") in disabled)]
    return visible, len(tools) - len(visible)


def search(tools, words):
    """Tools matching the query words, best first. A word in the name counts
    more than one in the description; a tool must match at least one word, and
    tools matching every word come first."""
    words = [w.lower() for w in words if w.strip()]
    if not words:
        return sorted_tools(tools)
    scored = []
    for tool in sorted_tools(tools):
        name = str(tool.get("name", "")).lower()
        desc = str(tool.get("description") or "").lower()
        hits = 0
        score = 0
        for w in words:
            if w in name:
                hits += 1
                score += 3
            elif w in desc:
                hits += 1
                score += 1
        if hits:
            scored.append((-(hits == len(words)), -score, name, tool))
    scored.sort(key=lambda row: row[:3])
    return [row[3] for row in scored]


def catalogue(server, tools, words=None, hidden=0):
    """The text `tools <server>` prints: one line per tool, hard-capped."""
    words = [w for w in (words or []) if w.strip()]
    total = len(sorted_tools(tools))
    rows = search(tools, words) if words else sorted_tools(tools)
    cut = 0
    if words and len(rows) > SEARCH_MAX_HITS:
        cut = len(rows) - SEARCH_MAX_HITS
        rows = rows[:SEARCH_MAX_HITS]
    head = "%s: %d tool%s" % (server, total, "" if total == 1 else "s")
    if words:
        head += ", %d match %s" % (len(rows) + cut, " ".join(words))
    if hidden:
        head += " (%d switched off in Settings)" % hidden
    head += ". * = required. Arguments: minis-mcp-cli schema %s <tool>" % server
    lines = [head]
    cap = DESC_CAP_MANY if len(rows) > MANY_TOOLS else DESC_CAP
    used = len(head) + 1
    names_only = []
    for tool in rows:
        desc = one_line(tool.get("description") or tool.get("title") or "", cap)
        line = signature(tool) + (" - " + desc if desc else "")
        if names_only or used + len(line) + 1 > CATALOGUE_MAX_CHARS:
            names_only.append(str(tool.get("name")))
            continue
        lines.append(line)
        used += len(line) + 1
    if names_only:
        lines.append("More (names only): " + ", ".join(names_only))
    if cut:
        lines.append("%d more match; add a word to narrow." % cut)
    if not words and (names_only or total > MANY_TOOLS):
        lines.append("Filter: minis-mcp-cli tools %s <keyword>" % server)
    if words and not rows:
        lines.append("No tool matches. List all: minis-mcp-cli tools %s" % server)
    return "\n".join(lines)


def describe_tool(tool):
    """The text `schema <server> <tool>` prints for one tool: the whole
    description and the minified input schema on one line."""
    desc = _WS.sub(" ", str(tool.get("description") or tool.get("title") or "")).strip()
    head = str(tool.get("name", "")) + (" - " + desc if desc else "")
    schema = tool.get("inputSchema")
    if not isinstance(schema, dict):
        return head + "\nargs: (none declared)"
    return head + "\nargs: " + dumps(minify_schema(schema))


def strip_json_whitespace(text):
    """`text` without insignificant whitespace when it is a JSON object or
    array, else None. Only whitespace between tokens is removed: numbers,
    strings and key order are left exactly as the server wrote them."""
    stripped = text.strip()
    if len(stripped) < 2 or stripped[0] not in "{[" or stripped[-1] not in "}]":
        return None
    try:
        json.loads(stripped)
    except ValueError:
        return None
    out = []
    in_string = False
    escaped = False
    start = 0
    for i, ch in enumerate(stripped):
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
        elif ch in " \t\r\n":
            out.append(stripped[start:i])
            start = i + 1
    out.append(stripped[start:])
    return "".join(out)


def render_result(result, raw=False, save_blob=None):
    """(text, is_error) for one tools/call result.

    Text parts are printed as the server sent them (not re-escaped inside a
    JSON string); a part that is a JSON document loses its indentation unless
    `raw`. Images/audio are handed to `save_blob(kind, mime, base64)` which
    returns a path (or None), and are replaced by a one-line note, so base64
    never reaches the conversation. `structuredContent` is printed only when
    there is no text part (servers that send both send the same data twice).
    """
    if not isinstance(result, dict):
        if result is None:
            return "(no content)", False
        return dumps(result), False
    parts = []
    has_text = False
    content = result.get("content")
    for block in content if isinstance(content, list) else []:
        if not isinstance(block, dict):
            parts.append(dumps(block))
            continue
        kind = block.get("type")
        if kind == "text":
            text = block.get("text")
            text = text if isinstance(text, str) else dumps(text)
            if not raw:
                compact = strip_json_whitespace(text)
                if compact is not None:
                    text = compact
            if text.strip():
                has_text = True
                parts.append(text)
        elif kind in ("image", "audio"):
            data = block.get("data")
            mime = str(block.get("mimeType") or "")
            path = None
            if save_blob is not None and isinstance(data, str):
                path = save_blob(kind, mime, data)
            size = (len(data) * 3) // 4 if isinstance(data, str) else 0
            if path:
                parts.append("[%s %s, about %d bytes, saved to %s]" % (kind, mime, size, path))
            else:
                parts.append("[%s %s, about %d bytes, not shown]" % (kind, mime, size))
        elif kind == "resource" and isinstance(block.get("resource"), dict):
            res = block["resource"]
            if isinstance(res.get("text"), str):
                has_text = True
                parts.append(res["text"])
            else:
                parts.append("[resource %s %s]" % (res.get("uri", ""), res.get("mimeType", "")))
        elif kind == "resource_link":
            parts.append("[resource link %s %s]" % (block.get("uri", ""), block.get("name", "")))
        else:
            parts.append(dumps(block))
    if not has_text and result.get("structuredContent") is not None:
        parts.append(dumps(result["structuredContent"]))
    is_error = bool(result.get("isError"))
    text = "\n".join(parts) if parts else "(no content)"
    if is_error:
        text = "ERROR: " + text
    return text, is_error


def resolve_max_output(flag_value, env):
    """The result cap in characters: --max-chars, else MINIS_MCP_MAX_OUTPUT_CHARS,
    else the default. 0 = no cap. Invalid values fall back to the default."""
    for raw in (flag_value, (env or {}).get(MAX_OUTPUT_ENV)):
        if raw is None or str(raw).strip() == "":
            continue
        try:
            value = int(str(raw).strip())
        except ValueError:
            continue
        if value >= 0:
            return value
    return DEFAULT_MAX_OUTPUT_CHARS


def cap_output(text, limit, save_text=None):
    """`text` unchanged when it fits; otherwise its head (cut at a line end
    when one is near) plus a marker naming the file with the full text.
    `save_text(text)` returns that path, or None when it could not be saved."""
    if not limit or len(text) <= limit:
        return text
    head = text[:limit]
    nl = head.rfind("\n")
    if nl >= limit - 400 and nl > 0:
        head = head[:nl]
    path = save_text(text) if save_text is not None else None
    if path:
        tail = ("[cut: %d of %d characters shown. Full result: %s - search it with grep, "
                "or read part of it with sed -n 'A,Bp']" % (len(head), len(text), path))
    else:
        tail = ("[cut: %d of %d characters shown. Narrow the request, or pass --max-chars 0 "
                "for everything]" % (len(head), len(text)))
    return head + "\n" + tail


def _type_names(prop):
    t = prop.get("type") if isinstance(prop, dict) else None
    if isinstance(t, str):
        return [t]
    if isinstance(t, list):
        return [x for x in t if isinstance(x, str)]
    return []


def coerce_value(raw, prop):
    """A key=value string turned into what the tool's schema asks for.
    Unknown or string-typed arguments stay strings; a value that does not
    parse as the declared type also stays a string (the server then reports
    the mismatch in its own words)."""
    if not isinstance(raw, str):
        return raw
    types = _type_names(prop)
    if not types or "string" in types:
        return raw
    text = raw.strip()
    if "boolean" in types and text.lower() in ("true", "false"):
        return text.lower() == "true"
    if "null" in types and text.lower() == "null":
        return None
    if "integer" in types or "number" in types:
        try:
            return int(text)
        except ValueError:
            pass
        if "number" in types:
            try:
                value = float(text)
                if value == value and value not in (float("inf"), float("-inf")):
                    return value
            except ValueError:
                pass
    if "array" in types:
        if text.startswith("["):
            try:
                parsed = json.loads(text)
                if isinstance(parsed, list):
                    return parsed
            except ValueError:
                pass
        items = prop.get("items") if isinstance(prop, dict) else None
        item = items if isinstance(items, dict) else {}
        return [coerce_value(piece.strip(), item) for piece in text.split(",") if piece.strip()]
    if "object" in types and text.startswith("{"):
        try:
            parsed = json.loads(text)
            if isinstance(parsed, dict):
                return parsed
        except ValueError:
            pass
    return raw


def coerce_args(arguments, keys, tool):
    """Coerce the `keys` of `arguments` that came from key=value pairs."""
    schema = _schema_of(tool or {})
    props = schema.get("properties")
    if not isinstance(props, dict):
        return arguments
    out = dict(arguments)
    for key in keys or ():
        if key in out and key in props:
            out[key] = coerce_value(out[key], props[key])
    return out


def closest_names(name, tools, limit=3):
    """Tool names most like `name`, for a "did you mean" hint."""
    import difflib
    names = [str(t.get("name")) for t in sorted_tools(tools)]
    close = difflib.get_close_matches(str(name), names, n=limit, cutoff=0.5)
    if not close:
        low = str(name).lower()
        close = [n for n in names if low in n.lower() or n.lower() in low][:limit]
    return close
