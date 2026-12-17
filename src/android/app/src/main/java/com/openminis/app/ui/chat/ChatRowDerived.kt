package com.openminis.app.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * What the chat list derives from its rows on every publish: the copy
 * action's per-turn text and text-block counts, and the keys of the rows
 * with a special role (newest, preview-tuck tail, latest tool row).
 *
 * This used to be `remember(flatItems)` in composition - O(rows) map
 * building on the main thread per streaming publish - and each row read
 * the whole `flatItems` state to ask "am I the newest / the tuck tail",
 * subscribing every visible row to every publish. Now the flatten effect
 * computes this off-main and publishes it beside the rows; a row reads
 * only the key string it compares against, which changes only when that
 * role actually moves.
 */
internal data class ChatRowDerived(
    /** messageId -> the turn's full markdown, for the copy action. */
    val assistantTurnText: Map<String, String>,
    /** messageId -> how many text blocks the turn has (copy scope label). */
    val textBlockCounts: Map<String, Int>,
    /** [PAR-261115-01] Only this row's capsules give way to the thumbnail. */
    val latestToolRowKey: String?,
    /** The newest row's key (the list's last row, first on screen). */
    val newestKey: String?,
    /** The preview-tuck tail row's key ([PreviewTuckRule.tailItem]). */
    val tuckTailKey: String?,
) {
    companion object {
        val EMPTY = ChatRowDerived(emptyMap(), emptyMap(), null, null, null)
    }
}

/**
 * [previous] maps are reused when their content is unchanged, so a publish
 * that did not move them does not invalidate the rows reading them. The
 * equality walk is part of the off-main compute.
 */
internal fun chatRowDerived(
    items: List<FlatChatItem>,
    previous: ChatRowDerived = ChatRowDerived.EMPTY,
): ChatRowDerived {
    fun originalId(id: String): String = id.substringBefore('#')
    val turnText = items.mapNotNull { flat ->
        when (flat) {
            is FlatChatItem.AssistantText -> originalId(flat.messageId) to flat.messageMarkdown
            is FlatChatItem.AssistantMarkdownBlock -> originalId(flat.messageId) to flat.messageMarkdown
            is FlatChatItem.AssistantLegacyContent -> originalId(flat.messageId) to flat.messageMarkdown
            else -> null
        }
    }.toMap()
    val counts = textBlockCountPerMessage(items) { originalId(it) }
    return ChatRowDerived(
        assistantTurnText = if (turnText == previous.assistantTurnText) previous.assistantTurnText else turnText,
        textBlockCounts = if (counts == previous.textBlockCounts) previous.textBlockCounts else counts,
        latestToolRowKey = PreviewTuckRule.latestToolRowKey(items),
        newestKey = items.lastOrNull()?.key,
        tuckTailKey = PreviewTuckRule.tailItem(items)?.key,
    )
}

/**
 * The published [ChatRowDerived], one snapshot state per field: a row
 * subscribes to exactly the field it reads, and an unchanged field (the
 * common case for the keys) invalidates nobody.
 */
internal class ChatRowDerivedState {
    var assistantTurnText by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var textBlockCounts by mutableStateOf<Map<String, Int>>(emptyMap())
        private set
    var latestToolRowKey by mutableStateOf<String?>(null)
        private set
    var newestKey by mutableStateOf<String?>(null)
        private set
    var tuckTailKey by mutableStateOf<String?>(null)
        private set

    /** The last published value, for map reuse in [chatRowDerived]. */
    var current: ChatRowDerived = ChatRowDerived.EMPTY
        private set

    fun publish(derived: ChatRowDerived) {
        current = derived
        assistantTurnText = derived.assistantTurnText
        textBlockCounts = derived.textBlockCounts
        latestToolRowKey = derived.latestToolRowKey
        newestKey = derived.newestKey
        tuckTailKey = derived.tuckTailKey
    }
}
