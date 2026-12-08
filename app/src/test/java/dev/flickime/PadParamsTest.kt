package dev.flickime

import org.junit.Assert.assertEquals
import org.junit.Test

class PadParamsTest {
    @Test
    fun defaultsMatchV133() {
        val d = PadParams()
        assertEquals(100, d.heightPct)
        assertEquals(100, d.widthPct)
        assertEquals(205, d.sidePermille)
        assertEquals(100, d.gapPct)
        assertEquals(14, d.stripExtraDp)
        assertEquals(PadParams.HAND_STANDARD, d.handMode)
        assertEquals(PadParams.ALIGN_CENTER, d.align)
    }

    @Test
    fun clampingEnforcesBounds() {
        val low = PadParams(heightPct = 10, widthPct = 20, sidePermille = 50, gapPct = 0, stripExtraDp = -5, handMode = -1, align = -1).clamped()
        assertEquals(PadParams.MIN_HEIGHT_PCT, low.heightPct)
        assertEquals(PadParams.MIN_WIDTH_PCT, low.widthPct)
        assertEquals(PadParams.MIN_SIDE_PERMILLE, low.sidePermille)
        assertEquals(PadParams.MIN_GAP_PCT, low.gapPct)
        assertEquals(PadParams.MIN_STRIP_DP, low.stripExtraDp)
        assertEquals(PadParams.HAND_STANDARD, low.handMode)
        assertEquals(PadParams.ALIGN_CENTER, low.align)

        val high = PadParams(heightPct = 300, widthPct = 150, sidePermille = 400, gapPct = 500, stripExtraDp = 100, handMode = 9, align = 9).clamped()
        assertEquals(PadParams.MAX_HEIGHT_PCT, high.heightPct)
        assertEquals(PadParams.MAX_WIDTH_PCT, high.widthPct)
        assertEquals(PadParams.MAX_SIDE_PERMILLE, high.sidePermille)
        assertEquals(PadParams.MAX_GAP_PCT, high.gapPct)
        assertEquals(PadParams.MAX_STRIP_DP, high.stripExtraDp)
        assertEquals(PadParams.HAND_RIGHT, high.handMode)
        assertEquals(PadParams.ALIGN_RIGHT, high.align)
    }

    @Test
    fun colBoundsAreContiguousAcrossSideRange() {
        for (sidePermille in listOf(150, 160, 205, 250)) {
            val p = PadParams(sidePermille = sidePermille)
            val cols = (0..4).map { p.colBounds(it) }
            assertEquals(0f, cols[0].first, 1e-5f)
            for (i in 0 until 4) {
                assertEquals(cols[i].first + cols[i].second, cols[i + 1].first, 1e-5f)
            }
            assertEquals(1f, cols[4].first + cols[4].second, 1e-5f)
            val expectedSide = sidePermille / 1000f
            val expectedMid = (1f - 2f * expectedSide) / 3f
            assertEquals(expectedSide, cols[0].second, 1e-5f)
            assertEquals(expectedSide, cols[4].second, 1e-5f)
            assertEquals(expectedMid, cols[1].second, 1e-5f)
            assertEquals(expectedMid, cols[2].second, 1e-5f)
            assertEquals(expectedMid, cols[3].second, 1e-5f)
        }
    }

    private fun orderedRowLabels(layout: KeyLayout, p: PadParams, row: Int): List<String> {
        val entries = layout.keys
            .filter { row in it.row until (it.row + it.rowSpan) }
            .map { it to p.keyBounds12(it.col12, it.row, it.action) }
            .sortedBy { it.second.first }
        assertEquals(5, entries.size)
        assertEquals(0f, entries[0].second.first, 1e-5f)
        for (i in 0 until 4) {
            assertEquals(entries[i].second.first + entries[i].second.second, entries[i + 1].second.first, 1e-5f)
        }
        assertEquals(1f, entries[4].second.first + entries[4].second.second, 1e-5f)
        return entries.map { it.first.label }
    }

    @Test
    fun handLeftPattern1KanaLayout() {
        for (sidePermille in listOf(150, 205, 250)) {
            val p = PadParams(sidePermille = sidePermille, handMode = PadParams.HAND_LEFT)
            assertEquals(listOf("あ", "か", "さ", "⌫", "⚙"), orderedRowLabels(Layouts.kana, p, 0))
            assertEquals(listOf("た", "な", "は", "◀", "▶"), orderedRowLabels(Layouts.kana, p, 1))
            assertEquals(listOf("ま", "や", "ら", "␣", "😊"), orderedRowLabels(Layouts.kana, p, 2))
            assertEquals(listOf("🌐", "わ", "、。?!", "⏎", "123"), orderedRowLabels(Layouts.kana, p, 3))
        }
    }

    @Test
    fun handLeftPattern1NumberLayout() {
        for (sidePermille in listOf(150, 205, 250)) {
            val p = PadParams(sidePermille = sidePermille, handMode = PadParams.HAND_LEFT)
            assertEquals(listOf("1", "2", "3", "⌫", "◀"), orderedRowLabels(Layouts.number, p, 0))
            assertEquals(listOf("4", "5", "6", "␣", "▶"), orderedRowLabels(Layouts.number, p, 1))
            assertEquals(listOf("7", "8", "9", "⏎", "😊"), orderedRowLabels(Layouts.number, p, 2))
            assertEquals(listOf("🌐", "0", ".", "⏎", "あ"), orderedRowLabels(Layouts.number, p, 3))
        }
    }

    @Test
    fun handRightMirrorLayout() {
        for (sidePermille in listOf(150, 205, 250)) {
            val p = PadParams(sidePermille = sidePermille, handMode = PadParams.HAND_RIGHT)
            assertEquals(listOf("⚙", "⌫", "あ", "か", "さ"), orderedRowLabels(Layouts.kana, p, 0))
            assertEquals(listOf("◀", "▶", "た", "な", "は"), orderedRowLabels(Layouts.kana, p, 1))
            assertEquals(listOf("😊", "␣", "ま", "や", "ら"), orderedRowLabels(Layouts.kana, p, 2))
            assertEquals(listOf("123", "⏎", "🌐", "わ", "、。?!"), orderedRowLabels(Layouts.kana, p, 3))

            assertEquals(listOf("◀", "⌫", "1", "2", "3"), orderedRowLabels(Layouts.number, p, 0))
            assertEquals(listOf("▶", "␣", "4", "5", "6"), orderedRowLabels(Layouts.number, p, 1))
            assertEquals(listOf("😊", "⏎", "7", "8", "9"), orderedRowLabels(Layouts.number, p, 2))
            assertEquals(listOf("あ", "⏎", "🌐", "0", "."), orderedRowLabels(Layouts.number, p, 3))
        }
    }
}
