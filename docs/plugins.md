# Plugins

A plugin is a folder that bundles things made by someone else for the agent:
skills, slash commands, sub-agent definitions, MCP server configurations and
hooks. You manage plugins in **Settings › Plugins**.

Installing a plugin only unpacks and reads its files. Nothing in it is run.

## What is active, and when

| Part | When it is active |
| --- | --- |
| Skills | As soon as the plugin is on. Each skill has its own switch. |
| Slash commands | As soon as the plugin is on. Each command has its own switch. Choosing one only fills the message box. |
| MCP servers | Off until you open the plugin's page, read the exact commands and links, and allow them. |
| Hooks | Off until you read the exact shell commands and allow them. |
| Sub-agents | Off until you read their instructions and add them. |

If an update changes the MCP servers, hooks or sub-agents you allowed, that
kind is switched off again until you review the new list.

Skills from a plugin are shown to the model as coming from a third-party
plugin, both in the skill list and at the top of the skill's text.

## Installing

Settings › Plugins › Install a plugin:

- **Zip file** – pick a `.zip` from the device.
- **Sandbox folder** – the Linux path of a folder, for example
  `/var/minis/shared/my-plugin` or `/root/my-plugin`. (`/var/minis/workspace`
  is a different folder in every chat and cannot be used here.)
- **Repository or zip link** – public only, downloaded as a zip archive over
  HTTPS:
  - `owner/repo` (GitHub), `owner/repo@branch-or-tag`
  - `https://github.com/owner/repo`, `…/tree/<ref>/<folder>`
  - `https://gitlab.com/group/project`, `…/-/tree/<ref>/<folder>`
  - other hosts are treated as Gitea/Forgejo: `https://host/owner/repo`,
    `…/src/branch/<ref>/<folder>`
  - any `https://…/file.zip`
  - add `#folder` to pick a plugin inside a bigger repository

Before anything is stored you see the name, version, source, size, a content
fingerprint and everything the plugin holds.

**Update** fetches the source again and shows the version change
(`1.0.0 → 1.1.0`) before replacing anything. A plugin installed from a zip is
updated by installing the newer zip. **Remove** takes out exactly what the
plugin put in and deletes its files.

Limits: 40 MB download, 60 MB unpacked, 8 MB per file, 3000 files. Archives
with unsafe paths (`..`, absolute paths, backslashes) and folders containing
symbolic links are refused. `.git` and `node_modules` folders are skipped.

## Writing a plugin

```
my-plugin/
  plugin.json
  skills/
    changelog/
      SKILL.md
      scripts/…            (any supporting files)
  commands/
    release.md
  agents/
    release-reviewer.md
  .mcp.json                (optional)
  hooks/hooks.json         (optional)
```

### plugin.json

```json
{
  "id": "release-tools",
  "name": "Release Tools",
  "version": "1.2.0",
  "description": "Helpers for cutting a release",
  "author": "Your Name",
  "homepage": "https://example.org/release-tools",
  "minAppVersion": "1.15"
}
```

- `id` – required in spirit; lowercase letters, digits and single dashes,
  2–48 characters. When missing it is made from `name`.
- `version` – compared part by part (`1.10.0` is newer than `1.9.0`).
- `minAppVersion` – the plugin is refused on an older app.
- Optional overrides: `skills`, `commands`, `agents` (a folder or a list of
  folders inside the plugin), `mcpServers` (an object, or a path to a JSON
  file), `hooks` (a list, or a path to a JSON file).

### Skills

Each folder under `skills/` with a `SKILL.md` is one skill. Frontmatter:

```markdown
---
name: changelog
description: Write the changelog from the git log
version: 1.0.0
when_to_use: The user asks for release notes or a changelog
---
# Steps
…
```

`description` (or, when it is missing, `when_to_use` / `triggers`) is the only
text the model sees until it opens the skill, so say when to use it. The
skill is installed as `/var/minis/skills/<plugin-id>--<skill>/`.
`${CLAUDE_SKILL_DIR}` in the text is replaced by that folder.

### Slash commands

Each `commands/<name>.md` is one command (`/name`), in the same format as
your own commands in `.minis/commands`: optional frontmatter with
`description` and `argument-hint`, then the prompt; `$ARGUMENTS` is replaced
by what was typed. Your own command with the same name wins.

### Sub-agents

Each `agents/<name>.md`: frontmatter `name` and `description`, body = the
instructions (at most 4000 characters). `tools` and `model` are ignored.

### MCP servers

`.mcp.json`, or `mcpServers` in the manifest:

```json
{
  "mcpServers": {
    "docs": { "command": "node", "args": ["${PLUGIN_ROOT}/server.js"], "env": { "MODE": "ro" } },
    "remote": { "url": "https://mcp.example.org/sse", "headers": { "X-Key": "…" } }
  }
}
```

`${PLUGIN_ROOT}` is the plugin's folder inside the sandbox
(`/var/minis/skills/.plugins/<plugin-id>`), available while the plugin's MCP
servers or hooks are allowed. Servers are added as `<plugin-id>-<name>` and
then appear under Settings › MCP like any other.

### Hooks

`hooks/hooks.json`, or `hooks` in the manifest:

```json
{
  "hooks": [
    { "event": "post_tool", "matcher": "file_write", "command": "sh ${PLUGIN_ROOT}/lint.sh", "timeout_s": 30 }
  ]
}
```

`event` is one of `pre_tool`, `post_tool`, `user_prompt`, `turn_end`;
`matcher` is a tool name, a glob or `*`; `timeout_s` is 1–120 (default 20).

## Other layouts that are accepted

- **Claude Code plugins** (`.claude-plugin/plugin.json` with `skills/`,
  `commands/`, `agents/`, `.mcp.json`): skills, commands, sub-agents and MCP
  servers are used. Claude Code hooks are recognised, listed as "not used" and
  never run, because its events and tool names differ.
- **AndroidHarness plugins** (`plugin.json` with a `skills` list and an `mcp`
  map): skills and MCP servers are used. Instruction files, command hooks and
  JavaScript entry files are not.
- **A single skill** (a folder or zip with `SKILL.md` at the top) and a
  **loose collection** (`skills/…` without a manifest) install as a plugin
  named after the skill or the source.

The plugin's page lists anything that was found but not used.
