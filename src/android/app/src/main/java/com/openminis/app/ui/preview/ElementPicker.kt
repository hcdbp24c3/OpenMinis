package com.openminis.app.ui.preview

import org.json.JSONObject

/**
 * [batch3-picker] Pick an element in the web/app preview and attach it to
 * the prompt: the user taps "Pick element" in the preview menu, taps the
 * element, and the composer gains a block naming the element (selector,
 * tag, id/classes, text, link, size/position, page URL, a trimmed outerHTML)
 * plus a cropped screenshot when one can be taken.
 *
 * The page side is one injected script: it installs a one-shot capture-phase
 * click handler that highlights the tapped element, records it on
 * `window.__minisPicked` as JSON, and swallows the click so picking a link
 * does not navigate away. The app polls for that value; cancelling removes
 * the handler. Nothing is persisted in the page.
 *
 * Parsing and formatting are pure and unit-tested.
 */
object ElementPicker {

    data class Picked(
        val selector: String,
        val tag: String,
        val id: String,
        val classes: List<String>,
        val text: String,
        val href: String,
        val role: String,
        val ariaLabel: String,
        /** CSS pixels, viewport-relative. */
        val x: Double,
        val y: Double,
        val width: Double,
        val height: Double,
        val outerHtml: String,
        val pageUrl: String,
        val pageTitle: String,
    )

    const val MAX_TEXT_CHARS = 300
    const val MAX_HTML_CHARS = 1_200

    /** Installs the one-shot picker. Idempotent: re-arming replaces the old one. */
    val INSTALL_JS: String = """
(function(){
  if (window.__minisPickerCleanup) { try { window.__minisPickerCleanup(); } catch(e){} }
  window.__minisPicked = null;
  function cssPath(el){
    if (!el || el.nodeType !== 1) return '';
    if (el.id) return '#' + CSS.escape(el.id);
    var parts = [];
    var node = el;
    while (node && node.nodeType === 1 && parts.length < 6) {
      var part = node.tagName.toLowerCase();
      if (node.id) { parts.unshift('#' + CSS.escape(node.id)); break; }
      var cls = (node.className && typeof node.className === 'string')
        ? node.className.trim().split(/\s+/).filter(Boolean).slice(0,3) : [];
      if (cls.length) part += '.' + cls.map(function(c){ return CSS.escape(c); }).join('.');
      var parent = node.parentElement;
      if (parent) {
        var same = Array.prototype.filter.call(parent.children, function(c){
          return c.tagName === node.tagName;
        });
        if (same.length > 1) part += ':nth-of-type(' + (same.indexOf(node) + 1) + ')';
      }
      parts.unshift(part);
      node = parent;
      // [audit-p1] Cross a shadow boundary: continue from the host element
      // so the selector names the component, not just its innards.
      if (!node && el.getRootNode && el.getRootNode().host) {
        parts.unshift(cssPath(el.getRootNode().host) + ' >>>');
        break;
      }
    }
    return parts.join(' > ');
  }
  var cleanups = [];
  function installIn(doc, frameEl, offsetX, offsetY, selectorPrefix){
    function onClick(ev){
      ev.preventDefault();
      ev.stopPropagation();
      // [audit-p1] composedPath()[0] is the real node inside a shadow
      // tree; ev.target is retargeted to the host, which picked the
      // wrong element.
      var el = (ev.composedPath && ev.composedPath()[0]) || ev.target;
      if (!el || el.nodeType !== 1) return;
      var rect = el.getBoundingClientRect();
      var prevOutline = el.style.outline;
      var prevOffset = el.style.outlineOffset;
      el.style.outline = '3px solid #ff9500';
      el.style.outlineOffset = '2px';
      setTimeout(function(){
        el.style.outline = prevOutline;
        el.style.outlineOffset = prevOffset;
      }, 1200);
      var anchor = el.closest ? el.closest('a[href]') : null;
      window.__minisPicked = JSON.stringify({
        selector: selectorPrefix + cssPath(el),
        tag: el.tagName.toLowerCase(),
        id: el.id || '',
        classes: (el.className && typeof el.className === 'string')
          ? el.className.trim().split(/\s+/).filter(Boolean).slice(0, 12) : [],
        text: (el.innerText || el.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 600),
        href: anchor ? anchor.href : '',
        role: el.getAttribute('role') || '',
        ariaLabel: el.getAttribute('aria-label') || '',
        x: rect.x + offsetX, y: rect.y + offsetY, width: rect.width, height: rect.height,
        outerHtml: (el.outerHTML || '').slice(0, 4000),
        pageUrl: location.href,
        pageTitle: document.title || ''
      });
      cleanup();
    }
    doc.addEventListener('click', onClick, true);
    cleanups.push(function(){ doc.removeEventListener('click', onClick, true); });
    // [audit-p1] Same-origin iframes get their own handler, with the
    // frame's offset so the screenshot crop lands on the element and a
    // selector prefix naming the frame. Cross-origin frames throw on
    // contentDocument access and are skipped (the frame element itself
    // remains pickable from the parent document).
    var frames = doc.querySelectorAll ? doc.querySelectorAll('iframe') : [];
    Array.prototype.forEach.call(frames, function(frame){
      try {
        var inner = frame.contentDocument;
        if (!inner) return;
        var fr = frame.getBoundingClientRect();
        installIn(inner, frame, offsetX + fr.x, offsetY + fr.y,
          selectorPrefix + cssPath(frame) + ' >> ');
      } catch(e) { /* cross-origin: not reachable, by design */ }
    });
  }
  function cleanup(){
    cleanups.forEach(function(fn){ try { fn(); } catch(e){} });
    cleanups = [];
    window.__minisPickerCleanup = null;
  }
  window.__minisPickerCleanup = cleanup;
  installIn(document, null, 0, 0, '');
  return 'armed';
})()
""".trimIndent()

    /**
     * [audit-p1] Picker state after a reload/redirect: the injected handler
     * is gone with the old document, so polling alone died silently until
     * the 60s timeout. The overlay asks this each poll and re-installs
     * when the answer is "gone" (never when a pick is waiting, which
     * re-installing would clear).
     */
    const val STATE_JS: String =
        "(function(){ if (window.__minisPicked) return 'picked'; " +
            "return window.__minisPickerCleanup ? 'armed' : 'gone'; })()"

    const val CANCEL_JS: String =
        "(function(){ if (window.__minisPickerCleanup) { window.__minisPickerCleanup(); } " +
            "window.__minisPicked = null; return 'cancelled'; })()"

    const val POLL_JS: String =
        "(function(){ return window.__minisPicked || null; })()"

    /**
     * Parses the value `evaluateJavascript` hands back: a JSON string literal
     * wrapping our JSON, or "null". Also accepts the raw JSON (tests, other
     * bridges).
     */
    fun parse(raw: String?): Picked? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t == "null") return null
        val inner = if (t.startsWith("\"")) {
            try {
                JSONObject("{\"v\":$t}").optString("v", "")
            } catch (_: Exception) {
                return null
            }
        } else {
            t
        }
        val json = try {
            JSONObject(inner)
        } catch (_: Exception) {
            return null
        }
        val selector = json.optString("selector", "").trim()
        val tag = json.optString("tag", "").trim()
        if (selector.isEmpty() && tag.isEmpty()) return null
        val classes = ArrayList<String>()
        val arr = json.optJSONArray("classes")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { classes.add(it) }
            }
        }
        return Picked(
            selector = selector,
            tag = tag,
            id = json.optString("id", "").trim(),
            classes = classes,
            text = json.optString("text", "").trim().take(MAX_TEXT_CHARS),
            href = json.optString("href", "").trim(),
            role = json.optString("role", "").trim(),
            ariaLabel = json.optString("ariaLabel", "").trim(),
            x = json.optDouble("x", 0.0),
            y = json.optDouble("y", 0.0),
            width = json.optDouble("width", 0.0),
            height = json.optDouble("height", 0.0),
            outerHtml = json.optString("outerHtml", "").trim().take(MAX_HTML_CHARS),
            pageUrl = json.optString("pageUrl", "").trim(),
            pageTitle = json.optString("pageTitle", "").trim(),
        )
    }

    /**
     * The block that lands in the composer. Written for the agent: enough to
     * find the element in the source (selector + html) and to know what the
     * user was looking at (text, page, position), without dumping the page.
     */
    fun promptBlock(p: Picked, screenshotAttached: Boolean): String {
        val sb = StringBuilder()
        sb.append("[Picked element")
        if (p.pageTitle.isNotEmpty()) sb.append(" from \"").append(p.pageTitle).append('"')
        sb.append("]\n")
        if (p.selector.isNotEmpty()) sb.append("- Selector: `").append(p.selector).append("`\n")
        val tagLine = buildString {
            append(p.tag.ifEmpty { "element" })
            if (p.id.isNotEmpty()) append('#').append(p.id)
            if (p.classes.isNotEmpty()) append('.').append(p.classes.joinToString("."))
            if (p.role.isNotEmpty()) append(" role=").append(p.role)
        }
        sb.append("- Element: `").append(tagLine).append("`\n")
        if (p.text.isNotEmpty()) sb.append("- Text: \"").append(p.text).append("\"\n")
        if (p.ariaLabel.isNotEmpty()) sb.append("- Aria label: \"").append(p.ariaLabel).append("\"\n")
        if (p.href.isNotEmpty()) sb.append("- Link: ").append(p.href).append('\n')
        if (p.width > 0 && p.height > 0) {
            sb.append("- Position/size (CSS px): x=").append(p.x.toInt())
                .append(" y=").append(p.y.toInt())
                .append(" ").append(p.width.toInt()).append('x').append(p.height.toInt())
                .append('\n')
        }
        if (p.pageUrl.isNotEmpty()) sb.append("- Page: ").append(p.pageUrl).append('\n')
        if (screenshotAttached) sb.append("- A cropped screenshot of the element is attached.\n")
        if (p.outerHtml.isNotEmpty()) {
            sb.append("- HTML: `").append(p.outerHtml.replace("\n", " ")).append("`\n")
        }
        return sb.toString().trim()
    }
}
