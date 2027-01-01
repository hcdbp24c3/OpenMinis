package com.openminis.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.R

/**
 * [batch3-nav] Message navigation: every user prompt in this chat as a
 * numbered, filterable list; tapping one jumps to it (the same jump the
 * progress rail makes, including loading older messages first). The rail is
 * for scrubbing; this is for finding "that prompt where I asked about X" in
 * a long chat. Opened with /prompts or show_panel panel="prompts".
 */
internal object MessageNav {
    /** Markers whose full prompt text holds every whitespace-separated term. [audit-p1] */
    fun filter(
        markers: List<ChatProgressRailModel.Marker>,
        query: String,
    ): List<IndexedValue<ChatProgressRailModel.Marker>> {
        val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val indexed = markers.withIndex().toList()
        if (terms.isEmpty()) return indexed
        return indexed.filter { (_, marker) ->
            val hay = marker.searchText.lowercase()
            terms.all { hay.contains(it) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageNavSheet(
    markers: List<ChatProgressRailModel.Marker>,
    onJump: (String) -> Unit,
    onDismiss: () -> Unit,
    /** [batch4-rewind] Rewind to a message; null hides the action. */
    onRewind: ((String) -> Unit)? = null,
    /** [audit-p0b] Restore the newest pre-rewind safety snapshot; null
     *  hides the action. This is where the safety snapshot pinned by a
     *  rewind is reachable from the fork the user landed in. */
    onRestoreSafety: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val shown = remember(markers, query) { MessageNav.filter(markers, query) }
    val listState = rememberLazyListState()
    // Open at the newest prompt: that is where the reader usually is.
    LaunchedEffect(markers.size) {
        if (markers.isNotEmpty()) listState.scrollToItem(markers.lastIndex)
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(
                text = stringResource(R.string.message_nav_title, markers.size),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (onRestoreSafety != null) {
                TextButton(onClick = {
                    onRestoreSafety()
                    onDismiss()
                }) {
                    Text(
                        text = stringResource(R.string.rewind_safety_restore),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.message_nav_filter_hint)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
            )
            if (shown.isEmpty()) {
                Text(
                    text = stringResource(
                        if (markers.isEmpty()) R.string.message_nav_empty
                        else R.string.message_nav_no_match,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
            } else {
                LazyColumn(
                    // [T-android-sheet-drag-overscroll] See SheetScrollGuard.
                    overscrollEffect = null,
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .padding(bottom = 16.dp),
                ) {
                    itemsIndexed(shown, key = { _, item -> item.value.messageId }) { _, item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onJump(item.value.messageId)
                                    onDismiss()
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                text = "${item.index + 1}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(end = 12.dp, top = 2.dp),
                            )
                            Text(
                                text = item.value.preview.ifBlank {
                                    stringResource(R.string.message_nav_untitled)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (onRewind != null) {
                                TextButton(onClick = {
                                    onRewind(item.value.messageId)
                                    onDismiss()
                                }) {
                                    Text(
                                        text = stringResource(R.string.message_nav_rewind),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
