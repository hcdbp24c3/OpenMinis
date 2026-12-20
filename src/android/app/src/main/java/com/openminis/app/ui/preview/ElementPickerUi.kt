package com.openminis.app.ui.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * [batch3-picker] The picking state over a preview: a banner saying what to
 * do, the injected one-shot click handler, and polling for the result.
 * Shared by the bottom sheet and the fullscreen preview so both behave the
 * same. On a pick, [onPicked] decides (attach + close); cancelling or
 * leaving composition disarms the page handler.
 */
@Composable
internal fun ElementPickerOverlay(
    holder: WebViewHolder,
    onPicked: (ElementPicker.Picked) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(holder) {
        val webView = holder.webView
        webView.evaluateJavascript(ElementPicker.INSTALL_JS, null)
        try {
            // ~60s of picking time; after that the banner is stale anyway.
            repeat(150) {
                delay(400)
                // [audit-p1] A reload/redirect drops the injected handler
                // with the old document: re-arm instead of polling a dead
                // page until the timeout.
                val state = suspendCancellableCoroutine<String?> { cont ->
                    webView.evaluateJavascript(ElementPicker.STATE_JS) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
                if (state?.contains("gone") == true) {
                    webView.evaluateJavascript(ElementPicker.INSTALL_JS, null)
                }
                val raw = suspendCancellableCoroutine<String?> { cont ->
                    webView.evaluateJavascript(ElementPicker.POLL_JS) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
                val picked = ElementPicker.parse(raw)
                if (picked != null) {
                    onPicked(picked)
                    return@LaunchedEffect
                }
            }
            onCancel()
        } finally {
            // Harmless after a pick (the handler already removed itself and
            // __minisPicked is cleared for the next arm).
            runCatching { webView.evaluateJavascript(ElementPicker.CANCEL_JS, null) }
        }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.inverseSurface)
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.element_picker_hint),
            color = MaterialTheme.colorScheme.inverseOnSurface,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onCancel) {
            Text(
                text = stringResource(R.string.element_picker_cancel),
                color = MaterialTheme.colorScheme.inversePrimary,
            )
        }
    }
}
