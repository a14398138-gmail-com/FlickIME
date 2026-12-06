package dev.flickime.engine

/**
 * English spelled out in kana: letter names and English number words (いーえるあいふぁいぶ → eli5,
 * でぃーえむ → dm, えすえぬえす → sns). Only a reading made entirely of them is spelled.
 */
object LetterSpell {
    private val table: Map<String, String> = buildMap {
        fun put(s: String, vararg rs: String) = rs.forEach { this[it] = s }
        put("a", "えー", "えい"); put("b", "びー"); put("c", "しー"); put("d", "でぃー", "でー")
        put("e", "いー"); put("f", "えふ"); put("g", "じー"); put("h", "えいち", "えっち")
        put("i", "あい"); put("j", "じぇー", "じぇい"); put("k", "けー", "けい"); put("l", "える")
        put("m", "えむ"); put("n", "えぬ"); put("o", "おー"); put("p", "ぴー"); put("q", "きゅー")
        put("r", "あーる"); put("s", "えす"); put("t", "てぃー", "てー"); put("u", "ゆー")
        put("v", "ぶい", "ゔぃー"); put("w", "だぶりゅー", "だぶる"); put("x", "えっくす"); put("y", "わい")
        put("z", "ぜっと", "ずぃー")
        put("0", "ぜろ"); put("1", "わん"); put("2", "つー", "とぅー"); put("3", "すりー"); put("4", "ふぉー")
        put("5", "ふぁいぶ"); put("6", "しっくす"); put("7", "せぶん"); put("8", "えいと"); put("9", "ないん")
    }
    private val maxLen = table.keys.maxOf { it.length }

    /** Single letter / digit token for one kana name (e.g. "えむ" -> "m", "しっくす" -> "6"), or null. */
    fun lookup(reading: String): String? = table[reading]

    /** The letters / digits [reading] spells, fewest pieces first; null if it is not all letter names. */
    fun spell(reading: String): List<String>? {
        val n = reading.length
        if (n == 0) return null
        val best = arrayOfNulls<List<String>>(n + 1)
        best[0] = emptyList()
        for (i in 0 until n) {
            val b = best[i] ?: continue
            for (len in 1..minOf(maxLen, n - i)) {
                val t = table[reading.substring(i, i + len)] ?: continue
                val cand = b + t
                val cur = best[i + len]
                if (cur == null || cand.size < cur.size) best[i + len] = cand
            }
        }
        return best[n]
    }
}
