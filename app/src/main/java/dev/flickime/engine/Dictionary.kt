package dev.flickime.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReferenceArray

/** Read-only view over dict.bin / conn.bin produced by tools/build_dict.py. */
class Dictionary(dictBuf: ByteBuffer, connBuf: ByteBuffer) {
    class Entry(val surface: String, val lid: Int, val rid: Int, val cost: Int)

    private val d = dictBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    private val nReadings: Int
    private val readingOffBase: Int
    private val entryStartBase: Int
    private val readingCharsBase: Int
    private val entriesBase: Int
    private val surfaceCharsBase: Int
    val maxReadingLen: Int

    private val c = connBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    val connSize: Int

    // 1-char and lazy 2-char prefix range index for hiragana (0x3040..0x309F) + 'ー' (0x30FC)
    private val c1Lo = IntArray(97)
    private val c1Hi = IntArray(97)
    private val c2 = AtomicReferenceArray<IntArray>(97)

    init {
        require(d.getInt(0) == 0x31445A4D) { "bad dict magic" }
        nReadings = d.getInt(4)
        val nEntries = d.getInt(8)
        val readingCharLen = d.getInt(12)
        maxReadingLen = d.getInt(20)
        readingOffBase = 24
        entryStartBase = readingOffBase + 4 * (nReadings + 1)
        readingCharsBase = entryStartBase + 4 * (nReadings + 1)
        entriesBase = readingCharsBase + 2 * readingCharLen
        surfaceCharsBase = entriesBase + 12 * nEntries
        connSize = c.getInt(0)

        var pos = lowerCharAt(0, nReadings, 0, '\u3040')
        for (i in 0 until 96) {
            c1Lo[i] = pos
            pos = upperCharAt(pos, nReadings, 0, (0x3040 + i).toChar())
            c1Hi[i] = pos
        }
        val lo96 = lowerCharAt(pos, nReadings, 0, 'ー')
        c1Lo[96] = lo96
        c1Hi[96] = upperCharAt(lo96, nReadings, 0, 'ー')
    }

    private fun kanaIdx(ch: Char): Int {
        val code = ch.code
        if (code in 0x3040..0x309F) return code - 0x3040
        return if (code == 0x30FC) 96 else -1
    }

    private fun lowerCharAt(lo0: Int, hi0: Int, depth: Int, ch: Char): Int {
        var lo = lo0
        var hi = hi0
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val off = d.getInt(readingOffBase + (mid shl 2))
            val end = d.getInt(readingOffBase + ((mid + 1) shl 2))
            val less = if (end - off <= depth) true else d.getChar(readingCharsBase + ((off + depth) shl 1)) < ch
            if (less) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperCharAt(lo0: Int, hi0: Int, depth: Int, ch: Char): Int {
        var lo = lo0
        var hi = hi0
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val off = d.getInt(readingOffBase + (mid shl 2))
            val end = d.getInt(readingOffBase + ((mid + 1) shl 2))
            val le = if (end - off <= depth) true else d.getChar(readingCharsBase + ((off + depth) shl 1)) <= ch
            if (le) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun c2Table(i0: Int): IntArray {
        c2.get(i0)?.let { return it }
        val baseLo = c1Lo[i0]
        val baseHi = c1Hi[i0]
        val arr = IntArray(97 * 2)
        if (baseLo < baseHi) {
            var pos = lowerCharAt(baseLo, baseHi, 1, '\u3040')
            for (i1 in 0 until 96) {
                arr[i1 shl 1] = pos
                pos = upperCharAt(pos, baseHi, 1, (0x3040 + i1).toChar())
                arr[(i1 shl 1) + 1] = pos
            }
            val lo96 = lowerCharAt(pos, baseHi, 1, 'ー')
            arr[96 shl 1] = lo96
            arr[(96 shl 1) + 1] = upperCharAt(lo96, baseHi, 1, 'ー')
        }
        return if (c2.compareAndSet(i0, null, arr)) arr else c2.get(i0)
    }

    fun connection(leftRid: Int, rightLid: Int): Int =
        c.getShort(4 + ((leftRid * connSize + rightLid) shl 1)).toInt()

    private fun compareFrom(idx: Int, key: CharSequence, from: Int, len: Int, startAt: Int): Int {
        val off = d.getInt(readingOffBase + (idx shl 2))
        val end = d.getInt(readingOffBase + ((idx + 1) shl 2))
        val rlen = end - off
        val n = minOf(rlen, len)
        for (i in startAt until n) {
            val a = d.getChar(readingCharsBase + ((off + i) shl 1))
            val b = key[from + i]
            if (a != b) return a.compareTo(b)
        }
        return rlen - len
    }

    private fun findReading(key: CharSequence, from: Int, len: Int): Int {
        if (len <= 0) return -1
        val c0 = key[from]
        val i0 = kanaIdx(c0)
        var lo: Int
        var hi: Int
        var startAt: Int
        if (i0 >= 0) {
            if (len == 1) {
                lo = c1Lo[i0]; hi = c1Hi[i0]
                return if (lo < hi && readingLen(lo) == 1) lo else -1
            }
            val i1 = kanaIdx(key[from + 1])
            if (i1 >= 0) {
                val t = c2Table(i0)
                lo = t[i1 shl 1]; hi = t[(i1 shl 1) + 1]
                if (lo >= hi) return -1
                if (len == 2) return if (readingLen(lo) == 2) lo else -1
                hi--
                startAt = 2
            } else {
                lo = c1Lo[i0]; hi = c1Hi[i0] - 1; startAt = 1
            }
        } else {
            lo = 0; hi = nReadings - 1; startAt = 0
        }
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = compareFrom(mid, key, from, len, startAt)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun readingAt(idx: Int): String {
        val off = d.getInt(readingOffBase + (idx shl 2))
        val end = d.getInt(readingOffBase + ((idx + 1) shl 2))
        val ca = CharArray(end - off)
        for (i in ca.indices) ca[i] = d.getChar(readingCharsBase + ((off + i) shl 1))
        return String(ca)
    }

    /** Half-open reading index range [lo, hi) for all readings starting with [prefix], packed into a Long. */
    fun prefixRange(prefix: CharSequence, from: Int = 0, len: Int = prefix.length - from): Long {
        if (len <= 0) return pack(0, nReadings)
        val c0 = prefix[from]
        var r = prefixStart(c0)
        if (len == 1 || isEmptyRange(r)) return r
        r = prefixStep(r, 1, prefix[from + 1], c0)
        var depth = 2
        while (depth < len && !isEmptyRange(r)) {
            r = prefixStep(r, depth, prefix[from + depth])
            depth++
        }
        return r
    }

    fun prefixStart(ch: Char): Long {
        val i0 = kanaIdx(ch)
        if (i0 >= 0) return pack(c1Lo[i0], c1Hi[i0])
        val lo = lowerCharAt(0, nReadings, 0, ch)
        val hi = upperCharAt(lo, nReadings, 0, ch)
        return pack(lo, hi)
    }

    fun prefixStep(packed: Long, depth: Int, ch: Char, firstCh: Char = '\u0000'): Long {
        if (depth == 1) {
            val i0 = kanaIdx(firstCh)
            val i1 = kanaIdx(ch)
            if (i0 >= 0 && i1 >= 0) {
                val t = c2Table(i0)
                return pack(t[i1 shl 1], t[(i1 shl 1) + 1])
            }
        }
        val lo = rangeLo(packed)
        val hi = rangeHi(packed)
        if (lo >= hi) return 0L
        val nLo = lowerCharAt(lo, hi, depth, ch)
        if (nLo >= hi) return 0L
        val off = d.getInt(readingOffBase + (nLo shl 2))
        val end = d.getInt(readingOffBase + ((nLo + 1) shl 2))
        if (end - off <= depth || d.getChar(readingCharsBase + ((off + depth) shl 1)) != ch) return 0L
        val nHi = upperCharAt(nLo + 1, hi, depth, ch)
        return pack(nLo, nHi)
    }

    /** Exact reading index at the head of [packed] if its length equals [depth], else -1. */
    fun exactAt(packed: Long, depth: Int): Int {
        val lo = rangeLo(packed)
        val hi = rangeHi(packed)
        return if (lo < hi && readingLen(lo) == depth) lo else -1
    }

    fun readingLen(readingIdx: Int): Int =
        d.getInt(readingOffBase + ((readingIdx + 1) shl 2)) - d.getInt(readingOffBase + (readingIdx shl 2))

    fun reading(readingIdx: Int): String = readingAt(readingIdx)
    fun entryStart(readingIdx: Int): Int = d.getInt(entryStartBase + (readingIdx shl 2))
    fun entryEnd(readingIdx: Int): Int = d.getInt(entryStartBase + ((readingIdx + 1) shl 2))

    /** Allocation-free scan of prefix completions; calls [action] with (readingIdx, entryIdx). */
    inline fun forEachCompletion(
        prefix: String,
        maxExtra: Int,
        pos: (Int) -> Boolean = { true },
        scan: Int = 4000,
        action: (readingIdx: Int, entryIdx: Int) -> Unit,
    ) {
        val pr = prefixRange(prefix, 0, prefix.length)
        val lo = rangeLo(pr)
        val hi = rangeHi(pr)
        val endIdx = if (scan >= hi - lo) hi else lo + scan
        val pLen = prefix.length
        val maxLen = pLen + maxExtra
        for (idx in lo until endIdx) {
            val rlen = readingLen(idx)
            if (rlen > pLen && rlen <= maxLen) {
                val s0 = entryStart(idx)
                val s1 = entryEnd(idx)
                for (e in s0 until s1) {
                    if (pos(lid(e))) { action(idx, e); break }
                }
            }
        }
    }

    /**
     * Words whose reading starts with [prefix] and is longer (prediction), cheapest first.
     * Entries are cost-sorted per reading, so only each reading's first entry is looked at.
     * Returns (reading, surface, cost) for entries whose POS id passes [pos]; scans at most [scan] readings.
     */
    fun completions(prefix: String, maxExtra: Int, limit: Int, pos: (Int) -> Boolean = { true }, scan: Int = 4000): List<Triple<String, String, Int>> {
        val out = ArrayList<Triple<String, String, Int>>()
        forEachCompletion(prefix, maxExtra, pos, scan) { rIdx, eIdx ->
            out.add(Triple(reading(rIdx), surface(eIdx), cost(eIdx)))
        }
        return out.sortedBy { it.third }.take(limit)
    }

    /** All entries whose reading equals key[from, from+len). */
    fun lookup(key: CharSequence, from: Int, len: Int): List<Entry> {
        val idx = findReading(key, from, len)
        if (idx < 0) return emptyList()
        val s = entryStart(idx)
        val e = entryEnd(idx)
        val out = ArrayList<Entry>(e - s)
        for (i in s until e) {
            val p = entriesBase + 12 * i
            val so = d.getInt(p)
            val sl = d.getShort(p + 4).toInt() and 0xFFFF
            val ca = CharArray(sl)
            for (k in 0 until sl) ca[k] = d.getChar(surfaceCharsBase + ((so + k) shl 1))
            out.add(Entry(String(ca), d.getShort(p + 6).toInt(), d.getShort(p + 8).toInt(), d.getShort(p + 10).toInt()))
        }
        return out
    }

    fun lookup(key: String): List<Entry> = lookup(key, 0, key.length)

    // ---- allocation-free access by entry index (used by the lattice) ----

    /** Entry index range [start, end) for key[from, from+len), or null. */
    fun range(key: CharSequence, from: Int, len: Int): IntRange? {
        val idx = findReading(key, from, len)
        if (idx < 0) return null
        return entryStart(idx) until entryEnd(idx)
    }

    /**
     * Index of the cheapest entry for key[from, from+len) whose surface is [surface], or -1. Entries are
     * cost-sorted per reading, so the first match is the cheapest; the surface is compared in the buffer
     * (no String allocation), which keeps this usable on the typing path.
     */
    fun entry(key: CharSequence, from: Int, len: Int, surface: String): Int {
        val idx = findReading(key, from, len)
        if (idx < 0) return -1
        val s = entryStart(idx)
        val e = entryEnd(idx)
        val slTarget = surface.length
        for (i in s until e) {
            val p = entriesBase + 12 * i
            val so = d.getInt(p)
            val sl = d.getShort(p + 4).toInt() and 0xFFFF
            if (sl != slTarget) continue
            var ok = true
            for (k in 0 until sl) if (d.getChar(surfaceCharsBase + ((so + k) shl 1)) != surface[k]) { ok = false; break }
            if (ok) return i
        }
        return -1
    }

    /** Returns surface length if [target] starts with entry [i]'s surface at [targetOffset], else -1. */
    fun surfaceMatchLen(i: Int, target: String, targetOffset: Int): Int {
        val p = entriesBase + 12 * i
        val sl = d.getShort(p + 4).toInt() and 0xFFFF
        if (sl == 0 || targetOffset + sl > target.length) return -1
        val so = d.getInt(p)
        for (k in 0 until sl) {
            if (d.getChar(surfaceCharsBase + ((so + k) shl 1)) != target[targetOffset + k]) return -1
        }
        return sl
    }

    /** True when every character of entry [i]'s surface is plain hiragana. */
    fun isSurfaceHiragana(i: Int): Boolean {
        val p = entriesBase + 12 * i
        val so = d.getInt(p)
        val sl = d.getShort(p + 4).toInt() and 0xFFFF
        for (k in 0 until sl) {
            val ch = d.getChar(surfaceCharsBase + ((so + k) shl 1))
            if (ch !in 'ぁ'..'ゖ') return false
        }
        return true
    }

    /** Allocation-free LanguageModel.hash(surface(entryIdx) + '\u0001' + reading(readingIdx)). */
    fun hashForLm(readingIdx: Int, entryIdx: Int): Long {
        val p = entriesBase + 12 * entryIdx
        val so = d.getInt(p)
        val sl = d.getShort(p + 4).toInt() and 0xFFFF
        var h = -3750763034362895579L // FNV-1a 64 offset basis
        for (k in 0 until sl) {
            h = (h xor d.getChar(surfaceCharsBase + ((so + k) shl 1)).code.toLong()) * 1099511628211L
        }
        h = (h xor 1L) * 1099511628211L // '\u0001'
        val ro = d.getInt(readingOffBase + (readingIdx shl 2))
        val re = d.getInt(readingOffBase + ((readingIdx + 1) shl 2))
        for (k in ro until re) {
            h = (h xor d.getChar(readingCharsBase + (k shl 1)).code.toLong()) * 1099511628211L
        }
        return h
    }

    fun lid(i: Int) = d.getShort(entriesBase + 12 * i + 6).toInt()
    fun rid(i: Int) = d.getShort(entriesBase + 12 * i + 8).toInt()
    fun cost(i: Int) = d.getShort(entriesBase + 12 * i + 10).toInt()
    fun surfaceLen(i: Int) = d.getShort(entriesBase + 12 * i + 4).toInt() and 0xFFFF
    fun surface(i: Int): String {
        val p = entriesBase + 12 * i
        val so = d.getInt(p)
        val sl = d.getShort(p + 4).toInt() and 0xFFFF
        val ca = CharArray(sl)
        for (k in 0 until sl) ca[k] = d.getChar(surfaceCharsBase + ((so + k) shl 1))
        return String(ca)
    }

    companion object {
        fun pack(lo: Int, hi: Int): Long = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
        fun rangeLo(packed: Long): Int = (packed ushr 32).toInt()
        fun rangeHi(packed: Long): Int = packed.toInt()
        fun isEmptyRange(packed: Long): Boolean = (packed ushr 32).toInt() >= packed.toInt()
    }
}
