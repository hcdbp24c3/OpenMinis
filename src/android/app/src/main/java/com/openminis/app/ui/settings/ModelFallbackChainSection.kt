package com.openminis.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.data.ModelFallbackChain
import com.openminis.app.data.ModelFallbackPolicy
import com.openminis.app.data.model.ProviderConfig
import com.openminis.app.ui.components.SectionCard
import com.openminis.app.ui.components.SectionFooter
import com.openminis.app.ui.components.SectionHeader

/**
 * [batch1-fallback] Settings › Model Groups › Fallback chain: the ordered
 * models a turn moves to when the current one fails (see
 * ModelFallbackPolicy for which errors qualify). Rows show the exact model
 * id, suffix and all; reordering is up/down buttons so it works with a
 * screen reader and one thumb. Removing a row only unlists the model.
 */
@Composable
internal fun ModelFallbackChainSection(config: ProviderConfig) {
    val context = LocalContext.current
    var chain by remember { mutableStateOf(ModelFallbackChain.load(context)) }
    var picking by remember { mutableStateOf(false) }

    fun update(next: List<String>) {
        chain = next
        ModelFallbackChain.save(context, next)
    }

    SectionHeader(text = stringResource(R.string.fallback_chain_title))
    SectionCard {
        if (chain.isEmpty()) {
            Text(
                text = stringResource(R.string.fallback_chain_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        chain.forEachIndexed { index, entryId ->
            if (index > 0) HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
            val entry = config.modelEntries.find { it.id == entryId }
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.fallback_chain_position, index + 1) + " · " +
                            (entry?.let {
                                ModelFallbackPolicy.modelLabel(it.model.displayName, it.model.id)
                            } ?: stringResource(R.string.fallback_chain_missing)),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    val instanceLabel = entry?.let { e ->
                        config.instances.find { it.id == e.providerInstanceId }
                            ?.label?.ifEmpty { e.model.provider }
                    }
                    if (instanceLabel != null) {
                        Text(
                            text = instanceLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(
                    onClick = { update(ModelFallbackChain.moved(chain, entryId, -1)) },
                    enabled = index > 0,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.fallback_chain_move_up),
                    )
                }
                IconButton(
                    onClick = { update(ModelFallbackChain.moved(chain, entryId, 1)) },
                    enabled = index < chain.size - 1,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.fallback_chain_move_down),
                    )
                }
                IconButton(
                    onClick = { update(ModelFallbackChain.removed(chain, entryId)) },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.fallback_chain_remove),
                    )
                }
            }
        }
        Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            TextButton(
                onClick = { picking = true },
                enabled = chain.size < ModelFallbackChain.MAX_ENTRIES,
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.fallback_chain_add))
            }
            if (chain.isNotEmpty()) {
                TextButton(onClick = { update(emptyList()) }) {
                    Text(stringResource(R.string.fallback_chain_clear))
                }
            }
        }
    }
    SectionFooter(text = stringResource(R.string.fallback_chain_footer))

    if (picking) {
        var query by remember { mutableStateOf("") }
        val candidates = config.modelEntries
            .filter { it.id !in chain }
            .filter { entry ->
                query.isBlank() ||
                    entry.model.displayName.contains(query, ignoreCase = true) ||
                    entry.model.id.contains(query, ignoreCase = true)
            }
            .take(100)
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.fallback_chain_pick_title)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text(stringResource(R.string.fallback_chain_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    if (candidates.isEmpty()) {
                        Text(
                            text = stringResource(R.string.fallback_chain_no_matches),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyColumn(modifier = Modifier.height(360.dp)) {
                            items(candidates, key = { it.id }) { entry ->
                                val instanceLabel = config.instances
                                    .find { it.id == entry.providerInstanceId }
                                    ?.label?.ifEmpty { entry.model.provider }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            update(ModelFallbackChain.added(chain, entry.id))
                                            picking = false
                                        }
                                        .padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        text = ModelFallbackPolicy.modelLabel(
                                            entry.model.displayName, entry.model.id,
                                        ),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    if (instanceLabel != null) {
                                        Text(
                                            text = instanceLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { picking = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
