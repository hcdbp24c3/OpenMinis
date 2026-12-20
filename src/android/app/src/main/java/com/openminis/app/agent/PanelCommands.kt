package com.openminis.app.agent

/**
 * [T-coding-m10-panels] Slash commands that open a coding panel: /changes, /git
 * and /todo. They are local actions (like /plan), so the user never depends on
 * the model understanding a request to open one. The id of each command is the
 * canonical [CodingPanels] panel name.
 */
object PanelCommands {

    data class Command(val id: String, val title: String, val subtitle: String)

    val ALL: List<Command> = listOf(
        Command(CodingPanels.CHANGES, "Changes", "Review what this turn changed"),
        Command(CodingPanels.GIT, "Git", "Open the Git panel for this project"),
        Command(CodingPanels.TODO, "Todo", "Show the task list"),
        // [batch2-build]
        Command(CodingPanels.BUILD, "Build", "Build & Test dashboard for this project"),
        // [batch3-nav]
        Command(CodingPanels.PROMPTS, "Prompts", "Jump to a prompt in this chat"),
    )

    val IDS: Set<String> = ALL.map { it.id }.toSet()
}
