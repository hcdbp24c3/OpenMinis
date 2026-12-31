package com.openminis.app.ui.chat

import com.openminis.app.R

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Help
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.ui.graphics.Color

// [T-android-split-chat] Pure tool-label / duration / timestamp formatting
// helpers extracted verbatim from ChatScreen.kt. `internal` so the rest of the
// chat package (still in ChatScreen.kt) can call them across the file boundary.
// No logic change — code moved as-is.

internal val stepTimestampFormatter: java.text.SimpleDateFormat =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

internal fun formatStepTimestamp(epochMs: Long): String =
    stepTimestampFormatter.format(java.util.Date(epochMs))

// [T-step-timestamp v2 aa8b1128] Short "elapsed-or-final duration"
// label for the tool detail header. Cross-platform format contract:
//   < 60s   → "3s"
//   < 1h    → "2m30s" (drops the seconds suffix when seconds == 0)
//   ≥ 1h    → "1h12m"
// When `stillRunning` is true the result is suffixed "…" so the
// header reads "12s…" while the tool is in flight.
// Negative / non-positive values clamp to 0.
internal fun formatStepDuration(seconds: Long, stillRunning: Boolean): String {
    val safe = seconds.coerceAtLeast(0L)
    val base = when {
        safe < 60L -> "${safe}s"
        safe < 3600L -> {
            val m = safe / 60L
            val s = safe % 60L
            if (s == 0L) "${m}m" else "${m}m${s}s"
        }
        else -> {
            val h = safe / 3600L
            val m = (safe % 3600L) / 60L
            if (m == 0L) "${h}h" else "${h}h${m}m"
        }
    }
    return if (stillRunning) "$base…" else base
}

// Helper: tool accent color
internal fun toolAccentColor(toolName: String): Color = when (toolName) {
    "shell_execute" -> Color(0xFF34C759)
    "file_read" -> Color(0xFF32ADE6)
    "file_write" -> Color(0xFF007AFF)
    "file_edit", "apply_patch" -> Color(0xFFFF9500)
    "browser_use" -> Color(0xFF007AFF)
    "read_image" -> Color(0xFFAF52DE)
    "memory_write", "memory_get" -> Color(0xFFFF2D55)
    "web_search" -> Color(0xFF32ADE6)    // iOS: .cyan for search
    "image_search" -> Color(0xFFAF52DE)  // purple: images, like read_image
    "web_fetch" -> Color(0xFF5E5CE6)     // indigo: the reader, distinct from search
    "ask_user_question", "AskUserQuestion" -> Color(0xFFFF9500)  // orange: waiting on the user
    "repo_digest" -> Color(0xFF34C759)        // green: reading a codebase
    "ssh_hosts", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs", "ssh_job_list", "ssh_job_kill", "ssh_job_clear" -> Color(0xFF34C759)  // green: a shell, on a server
    // [T-sub-agents-v1] Current name + the pre-rename one still in shipped transcripts.
    "subagent_task", "delegate_task", "agent_status" -> HelperAccentStatic  // iOS: HelperAccent.color (electric violet)
    else -> Color(0xFF8E8E93)
}

// Helper: tool icon (iOS: distinct SF Symbols per tool type)
internal fun toolIconFor(toolName: String) = when (toolName) {
    "shell_execute" -> Icons.Default.Terminal
    "file_read" -> Icons.Default.Description         // iOS: doc.text
    "file_write" -> Icons.AutoMirrored.Filled.NoteAdd   // iOS: doc.text.fill (filled variant)
    "file_edit", "apply_patch" -> Icons.Default.EditNote             // iOS: square.and.pencil
    "browser_use" -> Icons.Default.Language            // iOS: globe
    "read_image" -> Icons.Default.Image                // iOS: photo
    "memory_write", "memory_get" -> Icons.Default.Psychology // iOS: brain.head.profile
    "web_search" -> Icons.Default.Search               // iOS: magnifyingglass
    "image_search" -> Icons.Default.Image              // iOS: photo
    "web_fetch" -> Icons.Default.Download              // iOS: arrow.down.doc
    "ask_user_question", "AskUserQuestion" -> Icons.Default.Help               // iOS: questionmark.circle
    "repo_digest" -> Icons.Default.Code                     // iOS: chevron.left.forwardslash.chevron.right
    "ssh_hosts", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs", "ssh_job_list", "ssh_job_kill", "ssh_job_clear" -> Icons.Default.Terminal
    "subagent_task", "delegate_task", "agent_status" -> Icons.Default.Groups  // iOS: person.2.wave.2
    else -> Icons.Default.Build
}

// [T-android-overlay-two-row] View-layer twin of [toolIconFor], for callers
// that build a classic View hierarchy instead of Compose (the floating-window
// capsule in ToolOverlayController). An ImageVector cannot be handed to an
// ImageView, so the same vocabulary has to exist a second time as drawable
// resources — but it lives HERE, beside the Compose map, so the two are edited
// together and cannot silently diverge. Adding a tool means adding it to both.
@androidx.annotation.DrawableRes
internal fun toolIconResFor(toolName: String?): Int = when (toolName) {
    "shell_execute" -> R.drawable.ic_tool_terminal
    "file_read" -> R.drawable.ic_tool_description
    "file_write" -> R.drawable.ic_tool_note_add
    "file_edit", "apply_patch" -> R.drawable.ic_tool_edit_note
    "browser_use" -> R.drawable.ic_tool_globe
    "read_image" -> R.drawable.ic_tool_image
    "memory_write", "memory_get" -> R.drawable.ic_tool_psychology
    "web_search" -> R.drawable.ic_tool_search
    "image_search" -> R.drawable.ic_tool_image
    "web_fetch" -> R.drawable.ic_tool_search
    "ask_user_question", "AskUserQuestion" -> R.drawable.ic_tool_search
    "repo_digest" -> R.drawable.ic_tool_search
    "ssh_hosts", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs", "ssh_job_list", "ssh_job_kill", "ssh_job_clear" -> R.drawable.ic_tool_terminal
    "subagent_task", "delegate_task", "agent_status" -> R.drawable.ic_tool_groups
    else -> R.drawable.ic_tool_build
}

// [T-android-overlay-two-row] View-layer twin of [toolAccentColor]. Same
// literals, as a packed ARGB Int rather than a Compose Color.
@androidx.annotation.ColorInt
internal fun toolAccentColorInt(toolName: String?): Int = when (toolName) {
    "shell_execute" -> 0xFF34C759.toInt()
    "file_read" -> 0xFF32ADE6.toInt()
    "file_write" -> 0xFF007AFF.toInt()
    "file_edit", "apply_patch" -> 0xFFFF9500.toInt()
    "browser_use" -> 0xFF007AFF.toInt()
    "read_image" -> 0xFFAF52DE.toInt()
    "memory_write", "memory_get" -> 0xFFFF2D55.toInt()
    "web_search" -> 0xFF32ADE6.toInt()
    "image_search" -> 0xFFAF52DE.toInt()
    "web_fetch" -> 0xFF5E5CE6.toInt()
    "ask_user_question", "AskUserQuestion" -> 0xFFFF9500.toInt()
    "repo_digest" -> 0xFF34C759.toInt()
    "ssh_hosts", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs", "ssh_job_list", "ssh_job_kill", "ssh_job_clear" -> 0xFF34C759.toInt()
    "subagent_task", "delegate_task", "agent_status" -> 0xFFAF52DE.toInt()
    else -> 0xFF8E8E93.toInt()
}

/**
 * [T-android-overlay-two-row] Humanized fallback title for a tool call whose
 * model-supplied `tool_title` has not arrived (or was never sent).
 *
 * This mirrors ChatViewModel.friendlyToolTitle, which is what the chat stream's
 * tool pill shows in the same situation. Kept as a separate copy rather than
 * hoisting that private member, because ChatViewModel is a very large file that
 * several sessions edit concurrently; the vocabulary here is small and stable.
 */
internal fun friendlyToolTitleFor(toolName: String?): String = when (toolName) {
    null, "" -> "Minis"
    "shell_execute" -> "Execute Shell"
    "file_read" -> "Read File"
    "file_write" -> "Write File"
    "file_edit" -> "Edit File"
    "apply_patch" -> "Apply Patch"
    "file_undo" -> "Undo File Change"
    "todo_write" -> "Update Tasks"
    "turn_changes" -> "Review Changes"
    "show_panel" -> "Open Panel" // [T-coding-m10-panels]
    "build_test" -> "Build & Test" // [batch2-build]
    "lsp" -> "Language Server" // [batch3-lsp]
    "github" -> "GitHub" // [batch3-github]
    "browser_use" -> "Browse Web"
    "read_image" -> "Read Image"
    "memory_write" -> "Write Memory"
    "memory_get" -> "Read Memory"
    "web_search" -> "Search Web"
    "image_search" -> "Search Images"
    "web_fetch" -> "Fetch URL"
    "ask_user_question", "AskUserQuestion" -> "Ask You"
    "repo_digest" -> "Read Repository"
    "ssh_hosts" -> "List SSH Hosts"
    "ssh_exec" -> "Run on SSH Host"
    "ssh_job_start" -> "Start SSH Job"
    "ssh_job_status" -> "Check SSH Job"
    "ssh_job_logs" -> "Read SSH Job Log"
    "ssh_job_list" -> "List SSH Jobs"
    "ssh_job_kill" -> "Stop SSH Job"
    "ssh_job_clear" -> "Clear SSH Jobs"
    else -> toolName
        .split('_')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { it.replaceFirstChar { ch -> ch.uppercase() } }
}

// Helper: tool display name for "Minis is using X"
internal fun toolDisplayName(toolName: String): String = when (toolName) {
    "shell_execute" -> "terminal"
    "file_read" -> "file reader"
    "file_write" -> "file writer"
    "file_edit", "apply_patch" -> "file editor"
    "browser_use" -> "browser"
    "read_image" -> "image viewer"
    "memory_write" -> "memory"
    "memory_get" -> "memory"
    "web_search" -> "search"
    "image_search" -> "image search"
    "web_fetch" -> "fetcher"
    "ask_user_question", "AskUserQuestion" -> "question"
    "repo_digest" -> "repository"
    "ssh_hosts", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs", "ssh_job_list", "ssh_job_kill", "ssh_job_clear" -> "SSH"
    "subagent_task", "delegate_task", "agent_status" -> "agent"
    else -> toolName
}

/**
 * Full "Minis is …" label shown in the tool detail sheet's bottom bar.
 * Mirrors iOS ToolLiveSheet.toolTitle so the wording matches per tool.
 */
internal fun toolTitleLabel(toolName: String): String = when (toolName) {
    "shell_execute" -> "Minis is using Shell"
    "file_read" -> "Minis is reading File"
    "file_write" -> "Minis is using Editor"
    "file_edit", "apply_patch" -> "Minis is editing File"
    "browser_use" -> "Minis is using Browser"
    "read_image" -> "Minis is reading Image"
    "memory_write", "memory_get" -> "Minis is using Memory"
    "web_search" -> "Minis is using Search"
    "image_search" -> "Minis is searching Images"
    "web_fetch" -> "Minis is fetching a URL"
    "ask_user_question", "AskUserQuestion" -> "Minis is asking you a question"
    "repo_digest" -> "Minis is reading a repository"
    "ssh_hosts", "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs", "ssh_job_list", "ssh_job_kill", "ssh_job_clear" -> "Minis is using SSH"
    "subagent_task", "delegate_task", "agent_status" -> "Minis is using an Agent"
    else -> "Minis is using ${toolDisplayName(toolName)}"
}

// Helper: format duration (iOS: < 1s → "0.1s", < 60s → "45s", >= 60s → "2m 10s").
// Locale.US pinned: a comma-decimal locale must not turn "0.1s" into "0,1s"
// in the fold header (the units are not localized either).
internal fun formatToolDuration(ms: Long): String {
    val seconds = ms / 1000.0
    return when {
        seconds < 1 -> String.format(java.util.Locale.US, "%.1fs", seconds)
        seconds < 60 -> String.format(java.util.Locale.US, "%.0fs", seconds)
        else -> {
            val m = (seconds / 60).toInt()
            val s = (seconds % 60).toInt()
            "${m}m ${s}s"
        }
    }
}
