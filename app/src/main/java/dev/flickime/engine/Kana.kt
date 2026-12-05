package dev.flickime.engine

import java.util.Collections

/** single_kanji.tsv: reading \t kanji kanji ... (one string) */
fun singleKanjiTable(text: String): Map<String, String> {
    val m = HashMap<String, String>(maxOf(16, text.length / 20))
    val n = text.length
    var i = 0
    while (i < n) {
        var nl = text.indexOf('\n', i)
        if (nl < 0) nl = n
        val end = if (nl > i && text[nl - 1] == '\r') nl - 1 else nl
        val t = text.indexOf('\t', i)
        if (t > i && t < end - 1) m[text.substring(i, t)] = text.substring(t + 1, end)
        i = nl + 1
    }
    return m
}

object Kana {
    /** The ゛ / ゜ / 小 key's cycles on the 12-key pad: each press moves to the next form. */
    val KEY_CYCLES = listOf(
        "かが", "きぎ", "くぐ", "けげ", "こご", "さざ", "しじ", "すず", "せぜ", "そぞ",
        "ただ", "ちぢ", "つっづ", "てで", "とど", "はばぱ", "ひびぴ", "ふぶぷ", "へべぺ", "ほぼぽ",
        "あぁ", "いぃ", "うぅゔ", "えぇ", "おぉ", "やゃ", "ゆゅ", "よょ", "わゎ",
    )
    private const val HIRA_BASE = 0x3040
    private val cycleTable = arrayOfNulls<String>(96)
    private val baseTable = CharArray(96)
    private val markedTable = arrayOfNulls<String>(96)
    private val nextFormsTable = arrayOfNulls<String>(96)

    init {
        for (c in KEY_CYCLES) {
            val base = c[0]
            val marked = if (c.length > 1) c.substring(1) else null
            for (i in c.indices) {
                val idx = c[i].code - HIRA_BASE
                if (idx in 0 until 96) {
                    cycleTable[idx] = c
                    if (i > 0) baseTable[idx] = base else markedTable[idx] = marked
                    if (i + 1 < c.length) nextFormsTable[idx] = c.substring(i + 1)
                }
            }
        }
    }

    private fun cycleFor(ch: Char): String? {
        val idx = ch.code - HIRA_BASE
        return if (idx in 0 until 96) cycleTable[idx] else null
    }

    /**
     * What the text being composed looks like after each key press when [reading] is typed on the 12-key
     * pad: じ is し and then ゛, so まじ passes through ま, まし, まじ.
     */
    fun keyStates(reading: String): List<String> {
        val out = ArrayList<String>(reading.length + 4)
        val sb = StringBuilder(reading.length)
        for (ch in reading) {
            val cyc = cycleFor(ch)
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
    fun baseForm(ch: Char): Char? {
        val idx = ch.code - HIRA_BASE
        if (idx !in 0 until 96) return null
        val b = baseTable[idx]
        return if (b == '\u0000') null else b
    }

    /** The ゛ / ゜ / 小 forms of a plain kana (し → じ; は → ば, ぱ; つ → っ, づ); null for others and for marked kana. */
    fun markedForms(ch: Char): String? {
        val idx = ch.code - HIRA_BASE
        return if (idx in 0 until 96) markedTable[idx] else null
    }

    fun lastKanaForms(reading: String): List<String> {
        if (reading.isEmpty()) return Collections.singletonList(reading)
        val last = reading[reading.length - 1]
        val idx = last.code - HIRA_BASE
        val next = if (idx in 0 until 96) nextFormsTable[idx] else null
        if (next == null) return Collections.singletonList(reading)
        val head = reading.substring(0, reading.length - 1)
        val out = ArrayList<String>(1 + next.length)
        out.add(reading)
        for (i in 0 until next.length) out.add(head + next[i])
        return out
    }

    fun toKatakana(s: String): String {
        val n = s.length
        var first = -1
        for (i in 0 until n) {
            val ch = s[i]
            if (ch in 'ぁ'..'ゖ') { first = i; break }
        }
        if (first < 0) return s
        val out = CharArray(n)
        s.toCharArray(out, 0, 0, first)
        for (i in first until n) {
            val ch = s[i]
            out[i] = if (ch in 'ぁ'..'ゖ') ch + 0x60 else ch
        }
        return String(out)
    }

    fun toHiragana(s: String): String {
        val n = s.length
        var first = -1
        for (i in 0 until n) {
            val ch = s[i]
            if (ch in 'ァ'..'ヶ') { first = i; break }
        }
        if (first < 0) return s
        val out = CharArray(n)
        s.toCharArray(out, 0, 0, first)
        for (i in first until n) {
            val ch = s[i]
            out[i] = if (ch in 'ァ'..'ヶ') ch - 0x60 else ch
        }
        return String(out)
    }

    fun parseTable(text: String): Map<String, List<String>> {
        val m = HashMap<String, List<String>>(maxOf(16, text.length / 28))
        val n = text.length
        var i = 0
        while (i < n) {
            var nl = text.indexOf('\n', i)
            if (nl < 0) nl = n
            val end = if (nl > i && text[nl - 1] == '\r') nl - 1 else nl
            val t1 = text.indexOf('\t', i)
            if (t1 in i until end) {
                val key = text.substring(i, t1)
                val t2 = text.indexOf('\t', t1 + 1)
                if (t2 < 0 || t2 >= end) {
                    m[key] = Collections.singletonList(text.substring(t1 + 1, end))
                } else {
                    val list = ArrayList<String>(4)
                    var s = t1 + 1
                    var tab = t2
                    while (tab in s until end) {
                        list.add(text.substring(s, tab))
                        s = tab + 1
                        tab = text.indexOf('\t', s)
                    }
                    list.add(text.substring(s, end))
                    m[key] = list
                }
            }
            i = nl + 1
        }
        return m
    }
}
