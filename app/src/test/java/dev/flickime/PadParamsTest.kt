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
    }

    @Test
    fun clampingEnforcesBounds() {
        val low = PadParams(heightPct = 10, widthPct = 20, sidePermille = 50, gapPct = 0, stripExtraDp = -5).clamped()
        assertEquals(PadParams.MIN_HEIGHT_PCT, low.heightPct)
        assertEquals(PadParams.MIN_WIDTH_PCT, low.widthPct)
        assertEquals(PadParams.MIN_SIDE_PERMILLE, low.sidePermille)
        assertEquals(PadParams.MIN_GAP_PCT, low.gapPct)
        assertEquals(PadParams.MIN_STRIP_DP, low.stripExtraDp)

        val high = PadParams(heightPct = 300, widthPct = 150, sidePermille = 400, gapPct = 500, stripExtraDp = 100).clamped()
        assertEquals(PadParams.MAX_HEIGHT_PCT, high.heightPct)
        assertEquals(PadParams.MAX_WIDTH_PCT, high.widthPct)
        assertEquals(PadParams.MAX_SIDE_PERMILLE, high.sidePermille)
        assertEquals(PadParams.MAX_GAP_PCT, high.gapPct)
        assertEquals(PadParams.MAX_STRIP_DP, high.stripExtraDp)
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
}
