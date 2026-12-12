package dev.flickime.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pruned word-trigram model (interpolated Kneser-Ney) built by tools/build_lm.py from
 * Japanese Wikipedia + Tatoeba, tokenised with MeCab/IPAdic (the same word units as the
 * Mozc dictionary). Words and word pairs are stored as 32-bit hashes of their surfaces.
 *
 * Costs are -log10 P × 1000.
 */
class LanguageModel(buf: ByteBuffer) {
    private val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    private val nUni: Int
    private val nBi: Int
    private val step: Float
    val unkCost: Int
    private var scaledUnk: Int
    /** Scale on the unknown-word cost (tuning knob). */
    var unkScale = 1f
        set(v) { field = v; scaledUnk = (unkCost * v).toInt() }
    private val deqTable: IntArray
    private val uniKeys: Int
    private val uniP: Int
    private val uniB: Int
    private val biKeys: Int
    private val biP: Int
    private val nCtx: Int
    private val nTri: Int
    private val ctxKeys: Int
    private val ctxB: Int
    private val triKeys: Int
    private val triP: Int
    val bosUniIdx: Int
    val eosUniIdx: Int

    init {
        val magic = b.getInt(0)
        require(magic == MAGIC || magic == MAGIC2) { "bad lm magic" }
        nUni = b.getInt(4)
        nBi = b.getInt(8)
        step = b.getFloat(12)
        unkCost = b.getInt(16)
        scaledUnk = unkCost
        deqTable = IntArray(256) { (it * step * 1000f).toInt() }
        val v2 = magic == MAGIC2
        nCtx = if (v2) b.getInt(24) else 0
        nTri = if (v2) b.getInt(28) else 0
        uniKeys = if (v2) 32 else 24
        uniP = uniKeys + 4 * nUni
        uniB = uniP + nUni
        biKeys = uniB + nUni
        biP = biKeys + 4 * nBi
        ctxKeys = biP + nBi
        ctxB = ctxKeys + 4 * nCtx
        triKeys = ctxB + nCtx
        triP = triKeys + 4 * nTri
        bosUniIdx = find(uniKeys, nUni, fold(BOS))
        eosUniIdx = find(uniKeys, nUni, fold(EOS))
    }

    val hasTrigrams get() = nTri > 0

    /** Cost of [hw] after [hu] [hv] (trigram, backing off to the bigram). */
    fun cost(hu: Long, hv: Long, hw: Long): Int =
        if (nTri == 0) cost(hv, hw) else costTrigram(hu, hv, hw, unigramIndex(hv), unigramIndex(hw))

    /** Trigram cost using pre-looked-up unigram indices [pi] (for [hv]) and [wi] (for [hw]). */
    fun costTrigram(hu: Long, hv: Long, hw: Long, pi: Int, wi: Int): Int {
        // trigrams and their contexts are made of vocabulary words: an unknown [hv] is in no context and an unknown
        // [hw] in no trigram, so a hit there is a 32-bit hash collision (it made some unknown words cheaper than the
        // unknown-word bigram cost)
        if (nTri == 0 || pi < 0) return costBigram(hv, pi, hw, wi)
        val ctx = mix64(hu, hv)
        if (wi >= 0) {
            val ti = find(triKeys, nTri, mix64(ctx, hw).toInt())
            if (ti >= 0) return deqTable[b.get(triP + ti).toInt() and 0xFF]
        }
        val ci = find(ctxKeys, nCtx, ctx.toInt())
        return (if (ci >= 0) deqTable[b.get(ctxB + ci).toInt() and 0xFF] else 0) + costBigram(hv, pi, hw, wi)
    }

    /** Bigram cost using pre-looked-up unigram indices [pi] (for [hp]) and [wi] (for [hw]). */
    fun costBigram(hp: Long, pi: Int, hw: Long, wi: Int): Int {
        val backoff = if (pi >= 0) deqTable[b.get(uniB + pi).toInt() and 0xFF] else 0
        if (wi < 0) return backoff + scaledUnk
        if (pi >= 0) {
            val bi = find(biKeys, nBi, mix(hp, hw))
            if (bi >= 0) return deqTable[b.get(biP + bi).toInt() and 0xFF]
        }
        return backoff + deqTable[b.get(uniP + wi).toInt() and 0xFF]
    }

    /** Interpolation + galloping binary search over uniformly distributed sorted 32-bit hash keys. */
    private fun find(base: Int, n: Int, key: Int): Int {
        if (n <= 0) return -1
        var est = (((key.toLong() + 0x80000000L) * n.toLong()) ushr 32).toInt()
        if (est >= n) est = n - 1
        val v = b.getInt(base + (est shl 2))
        if (v == key) return est
        var lo: Int
        var hi: Int
        if (v < key) {
            lo = est + 1
            var jump = 256
            var probe = est + jump
            while (probe < n) {
                val pv = b.getInt(base + (probe shl 2))
                if (pv == key) return probe
                if (pv > key) break
                lo = probe + 1
                jump = jump shl 1
                probe += jump
            }
            hi = if (probe < n) probe - 1 else n - 1
        } else {
            hi = est - 1
            var jump = 256
            var probe = est - jump
            while (probe >= 0) {
                val pv = b.getInt(base + (probe shl 2))
                if (pv == key) return probe
                if (pv < key) break
                hi = probe - 1
                jump = jump shl 1
                probe -= jump
            }
            lo = if (probe >= 0) probe + 1 else 0
        }
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val mv = b.getInt(base + (mid shl 2))
            when {
                mv < key -> lo = mid + 1
                mv > key -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun unigramIndex(h: Long): Int = find(uniKeys, nUni, fold(h))

    fun cost(prev: String, word: String): Int = cost(hash(prev), hash(word))

    /** Cost of [hw] following [hp] (both from [hash]). */
    fun cost(hp: Long, hw: Long): Int = costBigram(hp, unigramIndex(hp), hw, unigramIndex(hw))

    fun knows(word: String) = find(uniKeys, nUni, fold(hash(word))) >= 0
    fun knows(h: Long) = find(uniKeys, nUni, fold(h)) >= 0
    fun knows(surface: CharSequence, reading: CharSequence, rFrom: Int = 0, rEnd: Int = reading.length): Boolean =
        find(uniKeys, nUni, fold(hash(surface, reading, rFrom, rEnd))) >= 0

    /** Unigram cost of [word] (surface + '\u0001' + reading), or null when the model has not seen it. */
    fun unigram(word: String): Int? {
        val wi = find(uniKeys, nUni, fold(hash(word)))
        return if (wi < 0) null else deqTable[b.get(uniP + wi).toInt() and 0xFF]
    }

    /** Unigram cost for precomputed 64-bit hash [h], or -1 when unseen (avoids Int boxing). */
    fun unigramCost(h: Long): Int {
        val wi = find(uniKeys, nUni, fold(h))
        return if (wi < 0) -1 else deqTable[b.get(uniP + wi).toInt() and 0xFF]
    }

    fun unigramCost(surface: CharSequence, reading: CharSequence, rFrom: Int = 0, rEnd: Int = reading.length): Int =
        unigramCost(hash(surface, reading, rFrom, rEnd))

    companion object {
        const val MAGIC = 0x314D4C46 // "FLM1": bigrams
        const val MAGIC2 = 0x324D4C46 // "FLM2": bigrams + trigrams
        val BOS = hash("<s>")
        val EOS = hash("</s>")

        /** FNV-1a 64 over UTF-16 code units (must match tools/build_lm.py). */
        fun hash(s: String): Long {
            var h = -3750763034362895579L // 0xcbf29ce484222325
            for (i in 0 until s.length) {
                h = (h xor s[i].code.toLong()) * 1099511628211L
            }
            return h
        }

        /** Allocation-free FNV-1a 64 of surface + '\u0001' + reading[rFrom, rEnd). */
        fun hash(surface: CharSequence, reading: CharSequence, rFrom: Int = 0, rEnd: Int = reading.length): Long {
            var h = -3750763034362895579L
            for (i in 0 until surface.length) {
                h = (h xor surface[i].code.toLong()) * 1099511628211L
            }
            h = (h xor 1L) * 1099511628211L
            for (i in rFrom until rEnd) {
                h = (h xor reading[i].code.toLong()) * 1099511628211L
            }
            return h
        }

        fun fold(h: Long): Int = (h xor (h ushr 32)).toInt()

        fun mix64(h1: Long, h2: Long): Long {
            var x = h1 * -7046029254386353131L + h2 // 0x9E3779B97F4A7C15
            x = x xor (x ushr 31)
            x *= -4658895280553007687L // 0xBF58476D1CE4E5B9
            x = x xor (x ushr 29)
            return x
        }

        fun mix(h1: Long, h2: Long): Int = mix64(h1, h2).toInt()
    }
}
