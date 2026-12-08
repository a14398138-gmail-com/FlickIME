package dev.flickime.engine

/**
 * The 12-key kana pad as the finger meets it, for slips onto a key next to the one aimed at. The kana block keeps
 * this shape in every hand mode (only the side columns move):
 *
 *     あ か さ
 *     た な は
 *     ま や ら
 *     ゛ わ 、
 *
 * A finger that lands on the wrong key usually still makes the flick it meant. In the author's log (12/07), of the
 * one-kana slips deleted and retyped before converting, 47 of 96 were the same flick on the key above / below /
 * left / right, 8 the same flick on a diagonal key, and 23 another flick of the same key.
 */
object KeySlips {
    // each key's kana in flick order (tap, left, up, right, down); '\u0000' where the key has none. 「」 are the
    // left / right flicks of や (Layouts.kana): だ」が for だれが is the right flick on the key left of ら
    private val KEYS = arrayOf(
        "あいうえお", "かきくけこ", "さしすせそ",
        "たちつてと", "なにぬねの", "はひふへほ",
        "まみむめも", "や「ゆ」よ", "らりるれろ",
        "わをんー\u0000",
    )
    private val ROW = intArrayOf(0, 0, 0, 1, 1, 1, 2, 2, 2, 3)
    private val COL = intArrayOf(0, 1, 2, 0, 1, 2, 0, 1, 2, 1)
    // 「」 (U+300C / D), hiragana, and ー (on the わ key: らんめん for らーめん is another flick of the same key)
    private const val HIRA_BASE = 0x3000
    private const val SIZE = 0x30FC - HIRA_BASE + 1
    private val orthTable = arrayOfNulls<String>(SIZE)
    private val diagTable = arrayOfNulls<String>(SIZE)
    private val sameTable = arrayOfNulls<String>(SIZE)

    init {
        for (k in KEYS.indices) for (d in 0 until 5) {
            val c = KEYS[k][d]
            if (c == '\u0000') continue
            val orth = StringBuilder(); val diag = StringBuilder(); val same = StringBuilder()
            for (k2 in KEYS.indices) {
                if (k2 == k) {
                    for (d2 in 0 until 5) if (d2 != d && KEYS[k][d2] != '\u0000') same.append(KEYS[k][d2])
                    continue
                }
                val c2 = KEYS[k2][d]
                if (c2 == '\u0000') continue
                val dr = Math.abs(ROW[k] - ROW[k2]); val dc = Math.abs(COL[k] - COL[k2])
                if (dr + dc == 1) orth.append(c2) else if (dr == 1 && dc == 1) diag.append(c2)
            }
            val idx = c.code - HIRA_BASE
            orthTable[idx] = orth.toString(); diagTable[idx] = diag.toString(); sameTable[idx] = same.toString()
        }
    }

    private fun at(table: Array<String?>, ch: Char): String {
        val idx = ch.code - HIRA_BASE
        return if (idx in 0 until SIZE) table[idx] ?: "" else ""
    }

    /** The same flick on the keys above, below, left and right of plain kana [ch]'s key (な → た, は, か, や). */
    fun neighbours(ch: Char): String = at(orthTable, ch)

    /** The same flick on the keys diagonal to [ch]'s key (な → あ, さ, ま, ら). */
    fun diagonals(ch: Char): String = at(diagTable, ch)

    /** The other kana of [ch]'s own key: another flick, or the tap for a flick (き → か, く, け, こ). */
    fun sameKey(ch: Char): String = at(sameTable, ch)

    /** 「 or 」: on the pad (a slip may type one) but never what a slip repair puts back. */
    fun isBracket(ch: Char) = ch == '「' || ch == '」'
}
