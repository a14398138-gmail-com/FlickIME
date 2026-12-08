package dev.flickime

/** User-tunable 12-key flick pad geometry, handedness layout, alignment, and slide strip height. */
data class PadParams(
    val heightPct: Int = 100,          // 75..135 (%) of base 52dp row height
    val widthPct: Int = 100,           // 75..100 (%) of available width (docked)
    val sidePermille: Int = 205,       // 150..250 (15.0%..25.0% side button width)
    val gapPct: Int = 100,             // 30..200 (%) of base 2.2/2.6dp key margins
    val stripExtraDp: Int = 14,        // 0..32 (dp) extra height for bottom slide strip
    val handMode: Int = HAND_STANDARD, // 0=standard, 1=left-hand (Pattern 1), 2=right-hand mirror
    val align: Int = ALIGN_CENTER,     // 0=center, 1=left, 2=right (when widthPct < 100)
) {
    fun clamped() = copy(
        heightPct = heightPct.coerceIn(MIN_HEIGHT_PCT, MAX_HEIGHT_PCT),
        widthPct = widthPct.coerceIn(MIN_WIDTH_PCT, MAX_WIDTH_PCT),
        sidePermille = sidePermille.coerceIn(MIN_SIDE_PERMILLE, MAX_SIDE_PERMILLE),
        gapPct = gapPct.coerceIn(MIN_GAP_PCT, MAX_GAP_PCT),
        stripExtraDp = stripExtraDp.coerceIn(MIN_STRIP_DP, MAX_STRIP_DP),
        handMode = handMode.coerceIn(HAND_STANDARD, HAND_RIGHT),
        align = align.coerceIn(ALIGN_CENTER, ALIGN_RIGHT),
    )

    /** Horizontal [x, w) fraction for visual column [col] (0..4) of the 12-key pad. */
    fun colBounds(col: Int): Pair<Float, Float> {
        val side = sidePermille.coerceIn(MIN_SIDE_PERMILLE, MAX_SIDE_PERMILLE) / 1000f
        val mid = (1f - 2f * side) / 3f
        return when (handMode) {
            HAND_LEFT -> when (col) {
                0 -> 0f to mid
                1 -> mid to mid
                2 -> 2f * mid to mid
                3 -> 3f * mid to side
                else -> (1f - side) to side
            }
            HAND_RIGHT -> when (col) {
                0 -> 0f to side
                1 -> side to side
                2 -> 2f * side to mid
                3 -> (2f * side + mid) to mid
                else -> (1f - mid) to mid
            }
            else -> {
                val x = when (col) {
                    0 -> 0f
                    4 -> 1f - side
                    else -> side + (col - 1) * mid
                }
                val w = if (col == 0 || col == 4) side else mid
                x to w
            }
        }
    }

    /** Horizontal [x, w) fraction for a 12-key key with logical column [col12], [row], and [action]. */
    fun keyBounds12(col12: Int, row: Int, action: Action): Pair<Float, Float> {
        val visCol = when (handMode) {
            HAND_LEFT -> when {
                col12 in 1..3 -> col12 - 1
                col12 == 0 && row == 1 && action == Action.Left -> 3
                col12 == 4 && row == 1 && action == Action.Right -> 4
                col12 == 4 -> 3
                else -> 4
            }
            HAND_RIGHT -> when {
                col12 == 0 -> 0
                col12 == 4 -> 1
                else -> col12 + 1
            }
            else -> col12
        }
        return colBounds(visCol)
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
        const val HAND_STANDARD = 0
        const val HAND_LEFT = 1
        const val HAND_RIGHT = 2
        const val ALIGN_CENTER = 0
        const val ALIGN_LEFT = 1
        const val ALIGN_RIGHT = 2
    }
}
