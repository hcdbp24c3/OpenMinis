package com.openminis.app.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.webkit.WebView
import android.widget.Toast
import com.openminis.app.R
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.preview.ElementPicker
import java.io.File
import java.io.FileOutputStream

/**
 * [batch3-picker] Lands a picked preview element in its chat's composer:
 * the [ElementPicker.promptBlock] text appended to the draft, plus a cropped
 * screenshot of the element as an image attachment when the WebView can be
 * drawn. Best-effort on the screenshot — the selector/text block always
 * lands. [audit-p1] The target is the chat that owns the preview
 * ([attach]'s sessionId, captured when the preview opened), never
 * whichever chat happens to be globally active when the pick lands: in
 * split view / after a float, those differ and the pick went to the
 * wrong composer.
 */
object ElementPickerAttach {
    private const val TAG = "ElementPicker"

    /** True when the pick landed in a composer (the preview should close). */
    fun attach(
        context: Context,
        webView: WebView,
        picked: ElementPicker.Picked,
        ownerSessionId: String?,
    ): Boolean {
        val viewModel = ownerSessionId
            ?.let { runCatching { ChatViewModelStore.existing(it) }.getOrNull() }
        if (viewModel == null) {
            Toast.makeText(
                context, context.getString(R.string.element_picker_no_chat), Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        val shot = captureCrop(context, webView, picked)
        if (shot != null) {
            viewModel.addAttachment(
                InputAttachment(
                    fileName = shot.name,
                    uri = Uri.fromFile(shot),
                    mimeType = "image/png",
                    kind = InputAttachment.Kind.IMAGE,
                ),
            )
        }
        viewModel.appendToInputText(ElementPicker.promptBlock(picked, shot != null))
        viewModel.requestComposerFocus()
        AppLogger.info(TAG, "picked ${picked.selector.take(60)} screenshot=${shot != null}")
        Toast.makeText(
            context, context.getString(R.string.element_picker_added), Toast.LENGTH_SHORT,
        ).show()
        return true
    }

    /**
     * Draws the WebView and crops to the element's rect. CSS pixels map to
     * device pixels through the display density and the page's current
     * scale; the crop is padded a little and clamped to the view, so an
     * approximate scale still frames the element. Null on any failure.
     */
    private fun captureCrop(context: Context, webView: WebView, picked: ElementPicker.Picked): File? {
        if (webView.width <= 0 || webView.height <= 0 || picked.width <= 0 || picked.height <= 0) return null
        return try {
            val full = Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
            webView.draw(Canvas(full))
            val density = webView.resources.displayMetrics.density
            @Suppress("DEPRECATION")
            val scale = (webView.scale.takeIf { it > 0f } ?: 1f) * density
            val pad = (8 * density).toInt()
            val left = ((picked.x * scale).toInt() - pad).coerceIn(0, full.width - 1)
            val top = ((picked.y * scale).toInt() - pad).coerceIn(0, full.height - 1)
            val right = ((picked.x + picked.width) * scale).toInt() + pad
            val bottom = ((picked.y + picked.height) * scale).toInt() + pad
            val w = (right - left).coerceIn(1, full.width - left)
            val h = (bottom - top).coerceIn(1, full.height - top)
            val crop = Bitmap.createBitmap(full, left, top, w, h)
            if (crop !== full) full.recycle()
            val dir = File(context.cacheDir, "picked-elements").apply { mkdirs() }
            val file = File(dir, "picked-${System.currentTimeMillis()}.png")
            FileOutputStream(file).use { out ->
                crop.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            crop.recycle()
            file
        } catch (e: Exception) {
            AppLogger.info(TAG, "screenshot failed: ${e.javaClass.simpleName}")
            null
        }
    }
}
