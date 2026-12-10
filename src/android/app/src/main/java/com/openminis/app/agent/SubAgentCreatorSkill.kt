package com.openminis.app.agent

/**
 * [T-coding-m13-subagent-define] The bundled skill that teaches the main agent
 * when and how to define its own sub agent with `subagent_define`.
 *
 * Shipped the way the one existing bundled skill (`skill-creator`) is: the
 * SKILL.md text is a constant, and SkillRepository.installBundledSkills writes
 * it under the global skills directory, where it appears in the prompt's
 * `<available_skills>` list and is read on demand. The text is original to this
 * fork.
 *
 * Bump [VERSION] whenever [CONTENT] changes: an installed copy is replaced only
 * when its version is lower.
 */
object SubAgentCreatorSkill {
    /** The skill id; must be what SkillRepository.slugify makes of the frontmatter name. */
    const val ID = "subagent-creator"
    const val VERSION = "1.0.0"
    const val SKILL_PATH = "/var/minis/skills/$ID/SKILL.md"

    const val CONTENT: String = """---
name: subagent-creator
version: 1.0.0
description: How to define your own purpose-built sub agent with subagent_define (name, brief, tool allowlist, model) and then launch it with subagent_task. Read before defining one, when a task needs a specialised helper several times or in parallel and no existing sub agent fits.
---

# Sub agent creator

You can add a sub agent of your own to the user's Sub Agents list with `subagent_define`, then run it with `subagent_task` like any other. This skill is about judgement: whether to define one at all, how to write its brief, and how to hand it work and read what comes back.

## 1. Decide: existing, or a new one?

Start from the list in your system prompt ("Available sub agents"). A new definition is the exception.

Use an EXISTING sub agent when
- the job is one of the standing shapes: explore and map (Recon), judge a change (Code Review), run and verify (Test Runner), answer from the web (Research), find a cause (Debugger), plan before coding (Architect), or anything else self-contained (General);
- you will delegate this kind of work once. A one-off needs a good `task`, not a new role;
- the only thing special about the job is its details. Details belong in `task`.

DEFINE a new one when all of these hold
- the same specialised role will run several times, in this conversation or later ones (per-file migrations, a translator with fixed terminology, a release-notes writer, a checker for one project's conventions);
- the role needs standing rules you would otherwise paste into every `task`: a method, a house style, a report format, hard limits;
- none of the existing descriptions fits without a paragraph of corrections.

Do NOT define one
- to split a task you can finish in a couple of tool calls yourself;
- per task ("Fix bug 123 agent"). Name the role, never the job;
- to get around a limit. A sub agent has fewer powers than you, not more: it cannot ask the user, cannot get a risky command approved, cannot delegate, and cannot write memory;
- when the user has not asked for anything that needs it. Each definition adds a line to your system prompt on every turn and is something the user has to look after.

There is room for only a few agent-made definitions (`action=list` shows the free slots). When the list is full, redefine or delete one of yours rather than asking the user to make room.

## 2. Define it

Call `subagent_define` with `action=define`:

- `name`: the role, short, ASCII, title case: "Changelog Writer", "Kotlin Migration Worker". This exact string is what you pass later as `subagent_task.agent`.
- `description`: one sentence saying when to pick it and what it returns. You will read this line every turn; make it tell this agent apart from the others.
- `brief`: the standing instructions (section 3).
- `tools`: the least that does the job (section 4). Omit only when the role really needs everything.
- `model_group`: leave it out. Auto lets each launch choose with `model_choice`; pin a group only when the user asked for this role to run on a particular one.

Defining a name that is already one of your agent-made sub agents replaces it, which is how you correct a brief after seeing a weak result. A name that belongs to a built-in or to one the user wrote is refused: pick another, or just use theirs.

The definition is saved and survives this conversation. The user sees it in Settings > Sub Agents with an "Agent-made" mark and can edit or delete it, so tell them in one sentence that you created it and what it is for.

## 3. Write the brief

The brief is the sub agent's whole character. It starts every run knowing nothing about you, the user or this conversation, and it cannot ask. Write for a capable colleague who has just walked in.

Put in
1. Role in one or two sentences: what it is for, and who reads its output (you, not the user).
2. Method: the order of work that makes this role good at its job, as concrete steps that name the tools to use.
3. Rules: what it must never do (edit files, touch git, install packages, guess), and what to do instead when it hits that wall. State limits as rules; do not hint.
4. Evidence: what counts as proof for this role (a command and its exit status, a path and a line, a URL and a quoted sentence).
5. Report: the exact sections of the final message, in order. Only that final message comes back to you, so require the deliverable itself in it, not a pointer to a file.

Leave out
- anything about the current task: paths, ticket numbers, today's goal. That goes in `task` on each launch; a brief with task detail in it is wrong the second time it runs;
- personality, praise and filler. Every line should change what the sub agent does;
- capabilities it does not have. Do not tell it to ask the user, to delegate, or to use a tool outside its allowlist.

Keep it to one screen. A sub agent handed a wall of text spends its context on the wall. If the brief keeps growing, the role is too wide: narrow it.

A workable skeleton:

    You <role>. Your reader is the agent that delegated to you; it keeps only your final message.

    Method
    - <first step, with the tool>
    - <next step>

    Rules
    - <hard limit>. If the task needs it, stop and report that instead.

    Report
    1. <the result, in full>
    2. <evidence>
    3. <what you could not do or verify>

## 4. Choose the tools

`tools` is an allowlist the app enforces: a tool that is not on it is removed from that sub agent and refused if called. `action=list` returns the valid names.

- Read-only roles (review, audit, research, mapping): the reading tools only, such as file_read, grep, glob, and web_search / web_fetch when the answer is outside the machine. No file_write, file_edit or shell_execute.
- Roles that change files: add file_edit and file_write. Add shell_execute only if the role must run something.
- Roles that run things (build, test, convert): shell_execute plus the reading tools.

Be honest about what the allowlist is. shell_execute can do nearly everything the other tools do, so an allowlist that includes it restricts very little: "cannot edit files" is only true when shell_execute is absent as well. Risky shell commands are refused for every sub agent whatever the allowlist says, because a sub agent cannot ask for approval.

## 5. Launch and brief each run

Define first, and launch in the NEXT step: the new name is accepted by `subagent_task` once the definition has been saved.

Each launch still needs a complete `task`. The brief says how this role works; the task says what to do now:
- the goal and what done looks like;
- where things are: absolute paths, URLs, the project directory;
- constraints for this run, and what to leave alone;
- what to return, if this run needs something beyond the brief's report format.

Use `context` for raw material to hand over verbatim. Launch several in one turn when the pieces are independent (one file each, one source each), and give each a `tool_title` the user can tell apart. Leave `wait` off unless your very next step cannot start without the result.

## 6. Read the report

A sub agent's report is a claim, not a fact you observed.
- Check what matters before you build on it or repeat it to the user: open the file it says it changed, rerun the command it says passed.
- If the report is thin or off-target, look at the brief first. A missing rule or a vague report format is fixed by redefining the sub agent, and then every later run is better; a missing detail is fixed in the next `task`.
- If it says it was refused a tool it needed, either do that part yourself or redefine it with the tool added. Do not relaunch it unchanged.
- Tell the user what was delegated and what came back, in your own words. They did not see the run.

## 7. Clean up

When a role you defined has no further use, remove it with `action=delete`. You can delete only what you created with this tool; definitions the user wrote, and the built-in ones, are theirs.
"""
}
