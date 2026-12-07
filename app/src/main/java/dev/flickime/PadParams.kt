package dev.flickime

/** User-tunable 12-key flick pad geometry and bottom slide strip height; defaults match v1.33. */
data class PadParams(
    val heightPct: Int = 100,      // 75..135 (%) of base 52dp row height
    val widthPct: Int = 100,       // 75..100 (%) of available width (docked)
    val sidePermille: Int = 205,   // 150..250 (15.0%..25.0% side button width)
    val gapPct: Int = 100,         // 30..200 (%) of base 2.2/2.6dp key margins
    val stripExtraDp: Int = 14,    // 0..32 (dp) extra height for bottom slide strip
) {
    fun clamped() = copy(
        heightPct = heightPct.coerceIn(MIN_HEIGHT_PCT, MAX_HEIGHT_PCT),
        widthPct = widthPct.coerceIn(MIN_WIDTH_PCT, MAX_WIDTH_PCT),
        sidePermille = sidePermille.coerceIn(MIN_SIDE_PERMILLE, MAX_SIDE_PERMILLE),
        gapPct = gapPct.coerceIn(MIN_GAP_PCT, MAX_GAP_PCT),
        stripExtraDp = stripExtraDp.coerceIn(MIN_STRIP_DP, MAX_STRIP_DP),
    )

    /** Horizontal [x, w) fraction for column [col] (0..4) of the 12-key pad. */
    fun colBounds(col: Int): Pair<Float, Float> {
        val side = sidePermille.coerceIn(MIN_SIDE_PERMILLE, MAX_SIDE_PERMILLE) / 1000f
        val mid = (1f - 2f * side) / 3f
        val x = when (col) {
            0 -> 0f
            4 -> 1f - side
            else -> side + (col - 1) * mid
        }
        val w = if (col == 0 || col == 4) side else mid
        return x to w
    }

    companion object {
        const val MIN_HEIGHT_PCT = 75
        const val MAX_HEIGHT_PCT = 135
        const val MIN_WIDTH_PCT = 75
        const val MAX_WIDTH_PCT = 100
        const val MIN_SIDE_PERMILLE = 150
        const val MAX_SIDE_PERMILLE = 250
        const val MIN_GAP_PCT = 30
        const val MAX_GAP_PCT = 200
        const val MIN_STRIP_DP = 0
        const val MAX_STRIP_DP = 32
    }
}
