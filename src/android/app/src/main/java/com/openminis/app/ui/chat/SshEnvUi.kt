package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.ssh.SshEnvironment
import com.openminis.app.agent.ssh.SshHostProfile
import com.openminis.app.agent.ssh.SshHostStore
import com.openminis.app.ui.settings.SshHostsDialog

internal val SshAccent = Color(0xFF0A84FF)

/** What the coding bar needs to know about a conversation's environment. */
internal class SshEnvState(val profiles: List<SshHostProfile>, val current: SshHostProfile?) {
    /** The chip appears once a host exists; a conversation that never uses SSH sees nothing new. */
    val showChip: Boolean get() = profiles.isNotEmpty() || current != null
    val isRemote: Boolean get() = current != null
}

@Composable
internal fun rememberSshEnvState(sessionId: String): SshEnvState {
    val context = LocalContext.current
    val hostsVersion by SshHostStore.version.collectAsState()
    val envVersion by SshEnvironment.version.collectAsState()
    return remember(sessionId, hostsVersion, envVersion) {
        SshEnvState(
            profiles = SshHostStore.profiles(context),
            current = if (sessionId.isEmpty()) null else SshEnvironment.current(context, sessionId),
        )
    }
}

/**
 * [T-coding-m15-ssh] The environment chip: "Local sandbox" or "SSH · <name>".
 * Tapping it lists the places this conversation can run; the choice applies to
 * the next tool call, with no restart.
 */
@Composable
internal fun SshEnvChip(sessionId: String, state: SshEnvState) {
    val context = LocalContext.current
    var menu by remember(sessionId) { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    val accent = if (state.isRemote) SshAccent else MaterialTheme.colorScheme.onSurfaceVariant
    val shape = RoundedCornerShape(10.dp)

    Box {
        Text(
            text = state.current?.let { "SSH · " + it.name } ?: "Local sandbox",
            modifier = Modifier
                .clip(shape)
                .background(accent.copy(alpha = 0.08f))
                .border(0.8.dp, accent.copy(alpha = 0.4f), shape)
                .clickable { menu = true }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            color = accent,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(if (state.isRemote) "Local sandbox" else "Local sandbox  ✓") },
                onClick = {
                    menu = false
                    if (sessionId.isNotEmpty()) SshEnvironment.select(context, sessionId, null)
                },
            )
            state.profiles.forEach { profile ->
                DropdownMenuItem(
                    text = { Text("SSH · " + profile.name + if (state.current?.id == profile.id) "  ✓" else "") },
                    enabled = sessionId.isNotEmpty(),
                    onClick = {
                        menu = false
                        SshEnvironment.select(context, sessionId, profile.id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("Manage SSH hosts…") },
                onClick = {
                    menu = false
                    manage = true
                },
            )
        }
    }
    if (manage) SshHostsDialog(onDismiss = { manage = false })
}
