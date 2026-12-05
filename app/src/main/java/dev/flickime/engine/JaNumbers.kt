package dev.flickime.engine

/**
 * Numbers read out in kana → Arabic digits (ごげん → 5限, じゅうはちのなつ → 18の夏, いっかい → 1回).
 * Mozc does this with a rewriter outside the dictionary, so the lattice gets these as extra nodes.
 * Covers 0..9999 with the sound changes of counting (さんびゃく, ろっぴゃく, はっせん), the doubled-
 * consonant forms before a counter (いっ, ろっ, はっ, じゅっ / じっ, ひゃっ), よ for 4 (よじ), the native
 * counts (ひとつ → 1つ … ここのつ → 9つ) and N まん M for larger numbers.
 */
object JaNumbers {
    /** reading -> digits, for 1..9999 and 0, including the variants */
    val small: Map<String, String>
    /** reading of N まん (N in 1..9999) -> N */
    val man: Map<String, Int>
    /** whole words (native counts) -> surface */
    val words = mapOf(
        "ひとつ" to "1つ", "ふたつ" to "2つ", "みっつ" to "3つ", "よっつ" to "4つ", "いつつ" to "5つ",
        "むっつ" to "6つ", "ななつ" to "7つ", "やっつ" to "8つ", "ここのつ" to "9つ",
    )
    val maxLen: Int

    private val ones = arrayOf(arrayOf(""), arrayOf("いち"), arrayOf("に"), arrayOf("さん"), arrayOf("よん"), arrayOf("ご"),
        arrayOf("ろく"), arrayOf("なな", "しち"), arrayOf("はち"), arrayOf("きゅう"))
    private val tens = arrayOf(arrayOf(""), arrayOf("じゅう"), arrayOf("にじゅう"), arrayOf("さんじゅう"), arrayOf("よんじゅう"), arrayOf("ごじゅう"),
        arrayOf("ろくじゅう"), arrayOf("ななじゅう", "しちじゅう"), arrayOf("はちじゅう"), arrayOf("きゅうじゅう"))
    private val hundreds = arrayOf(arrayOf(""), arrayOf("ひゃく"), arrayOf("にひゃく"), arrayOf("さんびゃく"), arrayOf("よんひゃく"), arrayOf("ごひゃく"),
        arrayOf("ろっぴゃく"), arrayOf("ななひゃく"), arrayOf("はっぴゃく"), arrayOf("きゅうひゃく"))
    private val thousands = arrayOf(arrayOf(""), arrayOf("せん", "いっせん"), arrayOf("にせん"), arrayOf("さんぜん"), arrayOf("よんせん"), arrayOf("ごせん"),
        arrayOf("ろくせん"), arrayOf("ななせん"), arrayOf("はっせん"), arrayOf("きゅうせん"))

    /** Doubled-consonant / short forms of the last word, used before a counter (いっかい, じゅっぷん, よじ). */
    private fun ends(w: String): List<String> = when (w) {
        "いち" -> listOf("いっ"); "ろく" -> listOf("ろっ"); "はち" -> listOf("はっ"); "よん" -> listOf("よ")
        "じゅう" -> listOf("じゅっ", "じっ"); "ひゃく" -> listOf("ひゃっ"); "びゃく" -> listOf("びゃっ"); "ぴゃく" -> listOf("ぴゃっ")
        else -> emptyList()
    }

    private fun withEnds(arr: Array<Array<String>>): Array<Array<String>> {
        val tails = arrayOf("じゅう", "ぴゃく", "びゃく", "ひゃく")
        return Array(arr.size) { i ->
            val p = arr[i]
            if (i == 0) p else {
                val out = ArrayList<String>(p.size * 2)
                for (w in p) out.add(w)
                for (w in p) {
                    var tail: String? = null
                    for (t in tails) if (w.endsWith(t) && w != t) { tail = t; break }
                    if (tail != null) for (e in ends(tail)) out.add(w.substring(0, w.length - tail.length) + e)
                    else for (e in ends(w)) out.add(e)
                }
                out.toTypedArray()
            }
        }
    }

    private const val HIRA_BASE = 0x3040
    private val singleSmall = arrayOfNulls<String>(96)
    private val pairMaxLen = ByteArray(96 * 96)
    private val smallPairMaxLen = ByteArray(96 * 96)

    init {
        val onesEnd = withEnds(ones)
        val tensEnd = withEnds(tens)
        val hundredsEnd = withEnds(hundreds)
        val thousandsEnd = withEnds(thousands)

        val m = HashMap<String, String>(32768)
        m["ぜろ"] = "0"; m["れい"] = "0"
        val sb = StringBuilder(32)
        for (n in 1..9999) {
            val d3 = n / 1000; val d2 = n / 100 % 10; val d1 = n / 10 % 10; val d0 = n % 10
            val p3 = if (d2 == 0 && d1 == 0 && d0 == 0) thousandsEnd[d3] else thousands[d3]
            val p2 = if (d1 == 0 && d0 == 0) hundredsEnd[d2] else hundreds[d2]
            val p1 = if (d0 == 0) tensEnd[d1] else tens[d1]
            val p0 = onesEnd[d0]
            val ns = n.toString()
            for (s3 in p3) {
                val l3 = s3.length
                sb.setLength(0); sb.append(s3)
                for (s2 in p2) {
                    val l2 = l3 + s2.length
                    sb.setLength(l3); sb.append(s2)
                    for (s1 in p1) {
                        val l1 = l2 + s1.length
                        sb.setLength(l2); sb.append(s1)
                        for (s0 in p0) {
                            sb.setLength(l1); sb.append(s0)
                            m.putIfAbsent(sb.toString(), ns)
                        }
                    }
                }
            }
        }
        small = m
        val mm = HashMap<String, Int>(24576)
        var maxK = 0
        fun indexKey(k: String, isSmall: Boolean) {
            val len = k.length
            if (len > maxK) maxK = len
            val c0 = k[0].code - HIRA_BASE
            if (c0 !in 0 until 96) return
            if (len == 1) {
                if (isSmall) singleSmall[c0] = m[k]
                return
            }
            val c1 = k[1].code - HIRA_BASE
            if (c1 !in 0 until 96) return
            val slot = c0 * 96 + c1
            val capped = minOf(len, 24)
            if ((pairMaxLen[slot].toInt() and 0xFF) < capped) pairMaxLen[slot] = capped.toByte()
            if (isSmall) {
                val sCap = minOf(len, 16)
                if ((smallPairMaxLen[slot].toInt() and 0xFF) < sCap) smallPairMaxLen[slot] = sCap.toByte()
            }
        }
        for ((r, v) in m) {
            indexKey(r, true)
            val last = r[r.length - 1]
            if (v != "0" && last != 'っ' && last != 'よ') {
                val mk = r + "まん"
                if (mm.putIfAbsent(mk, v.toInt()) == null) indexKey(mk, false)
            }
        }
        if (mm.putIfAbsent("まん", 1) == null) indexKey("まん", false) else indexKey("まん", false)
        if (mm.putIfAbsent("いちまん", 1) == null) indexKey("いちまん", false) else indexKey("いちまん", false)
        for (w in words.keys) indexKey(w, false)
        man = mm
        maxLen = maxK + 12
    }

    /** Every number spelled by [reading] from [i]: (length in kana, digits). */
    fun at(reading: String, i: Int): List<Pair<Int, String>> {
        val rem = reading.length - i
        if (rem <= 0) return emptyList()
        val c0 = reading[i].code - HIRA_BASE
        if (c0 !in 0 until 96) return emptyList()
        val s1 = singleSmall[c0]
        val cap = if (rem >= 2) {
            val c1 = reading[i + 1].code - HIRA_BASE
            if (c1 in 0 until 96) pairMaxLen[c0 * 96 + c1].toInt() and 0xFF else 0
        } else 0
        if (s1 == null && cap == 0) return emptyList()
        var out: ArrayList<Pair<Int, String>>? = null
        fun emit(len: Int, v: String) {
            if (out == null) out = ArrayList(4)
            out!!.add(len to v)
        }
        if (s1 != null) emit(1, s1)
        val maxL = minOf(rem, cap)
        for (len in 2..maxL) {
            val r = reading.substring(i, i + len)
            small[r]?.let { emit(len, it) }
            words[r]?.let { emit(len, it) }
            man[r]?.let { hi ->
                emit(len, (hi * 10000).toString())
                // N まん M
                val j = i + len
                val rem2 = reading.length - j
                if (rem2 > 0) {
                    val d0 = reading[j].code - HIRA_BASE
                    if (d0 in 0 until 96) {
                        singleSmall[d0]?.let { lo -> if (lo != "0") emit(len + 1, (hi * 10000L + lo.toLong()).toString()) }
                        if (rem2 >= 2) {
                            val d1 = reading[j + 1].code - HIRA_BASE
                            if (d1 in 0 until 96) {
                                val cap2 = minOf(rem2, smallPairMaxLen[d0 * 96 + d1].toInt() and 0xFF)
                                for (l2 in 2..cap2) small[reading.substring(j, j + l2)]?.let { lo ->
                                    if (lo != "0") emit(len + l2, (hi * 10000L + lo.toLong()).toString())
                                }
                            }
                        }
                    }
                }
            }
        }
        return out ?: emptyList()
    }
}
