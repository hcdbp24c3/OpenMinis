# Plugins

A plugin is a folder that bundles things made by someone else for the agent:
skills, slash commands, sub-agent definitions, MCP server configurations,
hooks and language servers (LSP). You manage plugins in **Settings › Plugins**.

Installing a plugin only unpacks and reads its files. Nothing in it is run.

## What is active, and when

| Part | When it is active |
| --- | --- |
| Skills | As soon as the plugin is on. Each skill has its own switch. |
| Slash commands | As soon as the plugin is on. Each command has its own switch. Choosing one only fills the message box. |
| MCP servers | Off until you open the plugin's page, read the exact commands and links, and allow them. |
| Hooks | Off until you read the exact shell commands and allow them. |
| Sub-agents | Off until you read their instructions and add them. |
| Language servers | Off until you read the exact commands and allow them. The app only asks them read-only questions (definition, references, hover, diagnostics). |

If an update changes the MCP servers, hooks, sub-agents or language servers you allowed, that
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

- **npm package** – `name`, `name@1.2.3`, `name@beta`, `name@^1.2.0` or a
  scoped `@scope/name[@…]`. See "Installing from npm" below.
- **From a marketplace** – pick a plugin from a list you added. See
  "Marketplaces" below.

Before anything is stored you see the name, version, source, size, a content
fingerprint and everything the plugin holds.

**Remove** takes out exactly what the plugin put in and deletes its files.

Limits: 40 MB download, 60 MB unpacked, 8 MB per file, 3000 files. Archives
with unsafe paths (`..`, absolute paths, backslashes) and folders containing
symbolic links are refused. `.git` and `node_modules` folders are skipped.
The same limits and checks apply to npm packages.

### Installing from npm

The app asks the registry (`https://registry.npmjs.org` unless you set another
one under Settings › Plugins › npm registry) for the package's list of
versions, picks the version you asked for (the `latest` tag when you gave
none; the highest matching version for a range), downloads that version's
`.tgz` over HTTPS and compares it with the checksum the registry publishes
(SHA-512 `integrity`; the older SHA-1 `shasum` only when there is no
`integrity`). A download that does not match is thrown away. The archive is
then unpacked by the app itself.

What does **not** happen:

- `npm` is never run, and neither are the package's `preinstall`, `install`,
  `postinstall` or any other scripts.
- **Dependencies are not installed.** A package whose MCP server or hook needs
  other packages will not work as is; the plugin's page says so when the
  package lists dependencies.
- Links and device entries inside the archive are refused, not followed.

A package with a `plugin.json` (or `.claude-plugin/plugin.json`) is read like
any other plugin. Without one, the plugin takes its name, version, description
and author from `package.json`, and its skills, commands and sub-agents from
the usual folders. A package that holds none of these is not a plugin and is
refused. Only public registries are supported; no login or token is sent.

## Marketplaces

A marketplace is a list of plugins that someone publishes. **No marketplace is
built in**; you add the ones you trust under Settings › Plugins ›
Marketplaces › Add a marketplace:

- `owner/repo` or `owner/repo@branch-or-tag` – a public GitHub repository
  holding `.claude-plugin/marketplace.json` (or `marketplace.json` at the top)
- a `https://github.com/owner/repo` link
- any `https://…/marketplace.json` link. A marketplace added this way cannot
  offer plugins that live in folders next to that file, because only the one
  file is known; add it as `owner/repo` instead.

Adding or refreshing a marketplace downloads only its list (at most 2 MB,
2000 entries, 30 marketplaces). Open a marketplace to browse and search its
plugins by name, description, author, category and keywords; each entry shows its
version and exactly where it would be fetched from. **Fetch** downloads the
entry and shows the normal install dialog; nothing is installed before you
confirm there. **Refresh** downloads the list again. **Remove marketplace**
removes only the list; plugins installed from it stay.

Two forms of the file are read:

- the **Claude Code** form (also used by AndroidHarness): `name`, `owner`,
  `metadata.pluginRoot`, and `plugins[]` with `name`, `description`,
  `version`, `author`, `category`, `keywords`/`tags`, `homepage` and a
  `source` that is a relative folder (`"./plugins/x"`) or an object of type
  `github` (`repo`, `ref`, `sha`), `url` (`url`, `ref`, `sha`), `git-subdir`
  (`url`, `path`, `ref`, `sha`), `npm` (`package`, `version`, `registry`) or
  `archive` (`url`, `sha256`);
- a **loose** form: a list (bare, or under `plugins` or `entries`) of objects
  with `name` and one of `source` (`"npm:package"` or an https link),
  `repo`/`repository` (+ `ref`, `path`), `url`, or `npm`/`package`.

Repositories are always downloaded as an archive over HTTPS; `git` is not
used, so SSH addresses are shown as "cannot be installed here". A source of
type `command` (which asks the client to run a program) is refused: the entry
is listed but cannot be installed. When an entry pins a commit (`sha`) or a
checksum (`sha256`), exactly that commit is downloaded, or the download must
match the checksum.

If the downloaded folder has no manifest of its own, the marketplace entry is
used as the manifest (name, version, description, listed skills, commands,
sub-agents and MCP servers). MCP servers that arrive this way are gated like
any others.

## Updates

Settings › Plugins has an **Updates** section, and each plugin's page has its
own two rows:

- **Check for updates** (one plugin) and **Check all for updates** only look.
  They ask each plugin's source whether it changed and show the result on the
  list: `Update available: 1.0.0 → 1.1.0`, or
  `1.0.0 (same version, content changed)` when the files differ but the
  version does not. Nothing is installed or switched by a check. For npm this
  is one small request to the registry; for a GitHub repository one small
  request for the branch's commit; otherwise the source is downloaded into a
  scratch folder, compared by content fingerprint and thrown away.
- **Update** (one plugin) fetches the source and shows the normal dialog with
  the version change before replacing anything. **Update all** fetches every
  plugin that changed and asks once, listing each change, before installing.

When an update changes the MCP servers, hooks or sub-agents of a plugin, the
dialog says so in red, per kind: a kind you had allowed is **switched off**
until you review and allow the new list on the plugin's page; a kind you never
allowed stays off; a kind that is new in the update is off until you allow it.
An update can never switch anything on.

Where an update comes from:

| Installed from | Update source |
| --- | --- |
| Repository or zip link | The same link (same branch or tag, same folder) |
| npm | The same package and the same tag or range you asked for |
| Marketplace | What the marketplace's entry says now (the list is refreshed first); if the entry or the marketplace is gone, the plugin's own last source |
| Sandbox folder | The folder is read again |
| Zip file from the device | **No update source** – install the newer zip |

**Check when this screen opens** is off by default. When you turn it on, the
app checks all plugins when you open Settings › Plugins, at most once a day.
It only checks; it never installs. There is no background updating.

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
  .lsp.json                (optional)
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
  file), `hooks` (a list, or a path to a JSON file), `lspServers` (an
  object, or a path to a JSON file).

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

### Language servers (LSP)

`.lsp.json`, or `lspServers` in the manifest:

```json
{
  "lspServers": {
    "python": {
      "command": "pyright-langserver",
      "args": ["--stdio"],
      "extensionToLanguage": { ".py": "python" }
    }
  }
}
```

The agent's `lsp` tool asks an allowed server for definition, references,
hover and diagnostics — read-only: it never edits files, and edits a server
requests are refused. `${PLUGIN_ROOT}` works in `command`, `args` and `env`
values, as for MCP. Well-known servers already installed in the sandbox
(pyright, typescript-language-server, gopls, rust-analyzer, clangd, …) are
used even without a plugin; nothing is installed automatically.

## Other layouts that are accepted

- **Claude Code plugins** (`.claude-plugin/plugin.json` with `skills/`,
  `commands/`, `agents/`, `.mcp.json`): skills, commands, sub-agents, MCP
  servers and language servers are used. Claude Code hooks are recognised, listed as "not used" and
  never run, because its events and tool names differ.
- **AndroidHarness plugins** (`plugin.json` with a `skills` list and an `mcp`
  map): skills and MCP servers are used. Instruction files, command hooks and
  JavaScript entry files are not.
- **A single skill** (a folder or zip with `SKILL.md` at the top) and a
  **loose collection** (`skills/…` without a manifest) install as a plugin
  named after the skill or the source.

The plugin's page lists anything that was found but not used.
