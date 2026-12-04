package dev.flickime.engine

/** single_kanji.tsv: reading \t kanji kanji ... (one string) */
fun singleKanjiTable(text: String): Map<String, String> = HashMap<String, String>().apply {
    text.lineSequence().forEach { l -> val t = l.indexOf('\t'); if (t > 0 && t < l.length - 1) put(l.substring(0, t), l.substring(t + 1)) }
}

object Kana {
    /** The ゛ / ゜ / 小 key's cycles on the 12-key pad: each press moves to the next form. */
    val KEY_CYCLES = listOf(
        "かが", "きぎ", "くぐ", "けげ", "こご", "さざ", "しじ", "すず", "せぜ", "そぞ",
        "ただ", "ちぢ", "つっづ", "てで", "とど", "はばぱ", "ひびぴ", "ふぶぷ", "へべぺ", "ほぼぽ",
        "あぁ", "いぃ", "うぅゔ", "えぇ", "おぉ", "やゃ", "ゆゅ", "よょ", "わゎ",
    )
    private val cycleOf: Map<Char, String> = buildMap { for (c in KEY_CYCLES) for (ch in c) put(ch, c) }

    /**
     * What the text being composed looks like after each key press when [reading] is typed on the 12-key
     * pad: じ is し and then ゛, so まじ passes through ま, まし, まじ.
     */
    fun keyStates(reading: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (ch in reading) {
            val cyc = cycleOf[ch]
            if (cyc == null) { sb.append(ch); out.add(sb.toString()); continue }
            for (i in 0..cyc.indexOf(ch)) {
                if (i == 0) sb.append(cyc[0]) else sb.setCharAt(sb.length - 1, cyc[i])
                out.add(sb.toString())
            }
        }
        return out
    }

    /**
     * [reading] first, then the forms its last kana can still become with more presses of the ゛ / ゜ / 小 key
     * (し → じ; は → ば, ぱ; つ → っ, づ). Only forward: a kana already changed (じ) is meant as typed.
     */
    /** The plain kana a ゛ / ゜ / 小 form was made from (じ → し, っ → つ); null for plain kana and others. */
    fun baseForm(ch: Char): Char? = cycleOf[ch]?.let { c -> if (c[0] == ch) null else c[0] }

    /** The ゛ / ゜ / 小 forms of a plain kana (し → じ; は → ば, ぱ; つ → っ, づ); null for others and for marked kana. */
    fun markedForms(ch: Char): String? = cycleOf[ch]?.let { c -> if (c[0] == ch) c.substring(1) else null }

    fun lastKanaForms(reading: String): List<String> {
        val last = reading.lastOrNull() ?: return listOf(reading)
        val g = cycleOf[last] ?: return listOf(reading)
        val head = reading.dropLast(1)
        return listOf(reading) + g.substring(g.indexOf(last) + 1).map { head + it }
    }

    fun toKatakana(s: String) = buildString {
        for (ch in s) append(if (ch in 'ぁ'..'ゖ') ch + 0x60 else ch)
    }
    fun toHiragana(s: String) = buildString {
        for (ch in s) append(if (ch in 'ァ'..'ヶ') ch - 0x60 else ch)
    }

    fun parseTable(text: String): Map<String, List<String>> {
        val m = HashMap<String, List<String>>()
        text.lineSequence().forEach { line ->
            val p = line.split('\t')
            if (p.size >= 2) m[p[0]] = p.drop(1)
        }
        return m
    }
}
