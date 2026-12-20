package com.openminis.app.ui.preview

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch3-picker] Parsing the page's answer and formatting the prompt block. */
class ElementPickerTest {

    private val payload = JSONObject()
        .put("selector", "#save-btn")
        .put("tag", "button")
        .put("id", "save-btn")
        .put("classes", org.json.JSONArray(listOf("btn", "primary")))
        .put("text", "Save changes")
        .put("href", "")
        .put("role", "")
        .put("ariaLabel", "Save")
        .put("x", 10.0)
        .put("y", 20.0)
        .put("width", 120.0)
        .put("height", 40.0)
        .put("outerHtml", "<button id=\"save-btn\" class=\"btn primary\">Save changes</button>")
        .put("pageUrl", "file:///var/minis/workspace/index.html")
        .put("pageTitle", "My app")
        .toString()

    @Test
    fun `parses the evaluateJavascript string form`() {
        // WebView hands back a JSON string literal wrapping our JSON.
        val wrapped = JSONObject.quote(payload)
        val picked = ElementPicker.parse(wrapped)
        assertEquals("#save-btn", picked?.selector)
        assertEquals("button", picked?.tag)
        assertEquals(listOf("btn", "primary"), picked?.classes)
        assertEquals(120.0, picked?.width ?: 0.0, 0.001)
    }

    @Test
    fun `parses raw json and rejects empties`() {
        assertEquals("Save changes", ElementPicker.parse(payload)?.text)
        assertNull(ElementPicker.parse(null))
        assertNull(ElementPicker.parse(""))
        assertNull(ElementPicker.parse("null"))
        assertNull(ElementPicker.parse("{}"))
        assertNull(ElementPicker.parse("not json"))
    }

    @Test
    fun `prompt block names the element for the agent`() {
        val picked = ElementPicker.parse(payload)!!
        val block = ElementPicker.promptBlock(picked, screenshotAttached = true)
        assertTrue(block.contains("[Picked element from \"My app\"]"))
        assertTrue(block.contains("Selector: `#save-btn`"))
        assertTrue(block.contains("button#save-btn.btn.primary"))
        assertTrue(block.contains("Text: \"Save changes\""))
        assertTrue(block.contains("120x40"))
        assertTrue(block.contains("screenshot"))
        assertTrue(block.contains("<button"))
        val noShot = ElementPicker.promptBlock(picked, screenshotAttached = false)
        assertTrue(!noShot.contains("screenshot"))
    }

    @Test
    fun `install script is one-shot and swallows the click`() {
        val js = ElementPicker.INSTALL_JS
        assertTrue(js.contains("preventDefault"))
        assertTrue(js.contains("stopPropagation"))
        assertTrue(js.contains("__minisPicked"))
        assertTrue(js.contains("removeEventListener"))
        assertTrue(ElementPicker.CANCEL_JS.contains("__minisPickerCleanup"))
    }
}
