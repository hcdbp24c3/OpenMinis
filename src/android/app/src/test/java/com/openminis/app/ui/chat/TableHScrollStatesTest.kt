package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-table-hscroll-preserve] The key-binding contract that keeps a
 * wide table's horizontal offset alive across streaming re-parses and the
 * live→frozen branch move: the SAME table identity must always resolve to the
 * SAME ScrollState instance, distinct identities to distinct instances, and
 * the recently-used identity must survive LRU pressure.
 */
class TableHScrollStatesTest {

    private fun key(msg: String, shard: String, headers: List<String>) =
        "$msg/$shard/tbl:${headers.joinToString("|")}"

    @Test
    fun `same table identity reuses the same ScrollState instance`() {
        val k = key("m1", "s0", listOf("Name", "Qty", "Price"))
        assertSame(TableHScrollStates.stateFor(k), TableHScrollStates.stateFor(k))
    }

    @Test
    fun `different identities get independent states`() {
        val a = TableHScrollStates.stateFor(key("m1", "s0", listOf("A", "B")))
        val b = TableHScrollStates.stateFor(key("m1", "s1", listOf("A", "B")))
        val c = TableHScrollStates.stateFor(key("m2", "s0", listOf("A", "B")))
        assertNotSame(a, b)
        assertNotSame(a, c)
        assertNotSame(b, c)
    }

    @Test
    fun `recently used identity survives LRU pressure`() {
        val hot = key("hot", "s0", listOf("H"))
        val hotState = TableHScrollStates.stateFor(hot)
        // Flood well past MAX_ENTRIES while re-touching the hot key so the
        // access-ordered LRU keeps it.
        for (i in 0 until 200) {
            TableHScrollStates.stateFor(key("flood$i", "s0", listOf("F")))
            TableHScrollStates.stateFor(hot)
        }
        assertSame(hotState, TableHScrollStates.stateFor(hot))
    }
}


/**
 * Table copy-image records on demand (one frame per request, not every
 * draw), and unbreakable-word widths are cached across re-measures.
 */
class TableCaptureAndWidthCacheTest {

    @Test
    fun `a word is measured once per key and the cache is bounded`() {
        TableUnbreakableWidthCache.clearForTest()
        var measures = 0
        val first = TableUnbreakableWidthCache.widthPx("k") { measures++; 42 }
        val second = TableUnbreakableWidthCache.widthPx("k") { measures++; 99 }
        assertEquals(42, first)
        assertEquals("the cached width wins", 42, second)
        assertEquals(1, measures)
        for (i in 0 until 600) TableUnbreakableWidthCache.widthPx("w$i") { i }
        assertTrue("bounded, was ${TableUnbreakableWidthCache.sizeForTest()}",
            TableUnbreakableWidthCache.sizeForTest() <= 512)
        TableUnbreakableWidthCache.clearForTest()
    }

    @Test
    fun `wiring - capture records only on request, widths go through the cache`() {
        val src = ProductionSources.read("ui/chat/StreamingMarkdownText.kt")
        assertTrue(src.contains("tableCaptureRequested.value = true"))
        assertTrue(src.contains("if (tableCaptureRequested.value) {"))
        assertTrue(src.contains("tableCaptureDone[0]?.complete(Unit)"))
        assertTrue(src.contains("TableUnbreakableWidthCache.widthPx("))
        // The old every-draw record is gone: the only record call left in
        // the table renderer sits inside the capture branch.
        val table = src.substringAfter("private fun RenderTable(")
        assertEquals(1, table.split("tableGraphicsLayer.record").size - 1)
        assertFalse(table.contains("Record this draw pass into the GraphicsLayer"))
    }
}
