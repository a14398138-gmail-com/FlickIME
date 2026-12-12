package dev.flickime.engine

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Shape-matching glide decoder (SHARK2-style, simplified).
 * [words] is ordered most frequent first.
 */
class GlideDecoder(words: List<String>) {
    class P(val x: Float, val y: Float)

    private val rank = HashMap<String, Int>(maxOf(16, words.size * 4 / 3 + 16))
    /** Words partitioned by first character, sorted lazily per bucket on first completion */
    private val byFirst = Array(26) { ArrayList<String>() }
    private val byFirstDirty = BooleanArray(26)
    private val byFirstOther = ArrayList<String>()
    private var byFirstOtherDirty = false
    /** suggestions the user removed (long-press) */
    private val blocked = HashSet<String>()

    private class EndBucket {
        val words = ArrayList<String>()
        var lnRanks = FloatArray(8)
        fun add(w: String, lnR: Float) {
            val i = words.size
            if (i == lnRanks.size) lnRanks = lnRanks.copyOf(i * 2)
            words.add(w)
            lnRanks[i] = lnR
        }
        fun update(w: String, lnR: Float) {
            val idx = words.indexOf(w)
            if (idx >= 0) lnRanks[idx] = lnR
        }
    }

    @Synchronized fun block(word: String) { blocked.add(word.lowercase()) }
    private val byEnds = arrayOfNulls<EndBucket>(26 * 26)
    private val byEndsOther = HashMap<Int, EndBucket>()
    /** lowercase key -> how the user wrote it (e.g. "flickime" -> "FlickIME") */
    private val display = HashMap<String, String>()

    init {
        for (i in 0 until words.size) put(words[i], i)
    }

    private fun endBucket(s: Char, e: Char, create: Boolean): EndBucket? {
        val si = s.code - 'a'.code
        val ei = e.code - 'a'.code
        if (si in 0..25 && ei in 0..25) {
            val idx = si * 26 + ei
            var b = byEnds[idx]
            if (b == null && create) {
                b = EndBucket()
                byEnds[idx] = b
            }
            return b
        }
        val key = (s.code shl 16) or (e.code and 0xFFFF)
        var b = byEndsOther[key]
        if (b == null && create) {
            b = EndBucket()
            byEndsOther[key] = b
        }
        return b
    }

    private fun put(w: String, r: Int) {
        if (w.length < 2) return
        val prev = rank[w]
        if (prev != null) {
            if (r < prev) {
                rank[w] = r
                endBucket(w[0], w[w.length - 1], create = false)?.update(w, ln(r + 10f))
            }
            return
        }
        rank[w] = r
        val fi = w[0].code - 'a'.code
        if (fi in 0..25) {
            byFirst[fi].add(w)
            byFirstDirty[fi] = true
        } else {
            byFirstOther.add(w)
            byFirstOtherDirty = true
        }
        endBucket(w[0], w[w.length - 1], create = true)!!.add(w, ln(r + 10f))
    }

    private fun sortedBucketFor(c: Char): ArrayList<String> {
        val fi = c.code - 'a'.code
        if (fi in 0..25) {
            val b = byFirst[fi]
            if (byFirstDirty[fi]) { b.sort(); byFirstDirty[fi] = false }
            return b
        }
        if (byFirstOtherDirty) { byFirstOther.sort(); byFirstOtherDirty = false }
        return byFirstOther
    }

    fun contains(word: String) = rank.containsKey(word.lowercase())

    /** Keys added by [addUserWord] (not from the word list). */
    private val userKeys = HashSet<String>()

    /**
     * Adds a word the user typed by hand; it ranks like a fairly common word. Its capitals are kept as its spelling
     * (FlickIME, iPhone) unless [sentenceStart] says the first one is the sentence's ([userForm]).
     */
    @Synchronized fun addUserWord(word: String, sentenceStart: Boolean = false) {
        val key = word.lowercase()
        if (key.length < 2 || !key.all { it in 'a'..'z' || it == '\'' }) return
        val keep = userForm(word, sentenceStart)
        if (keep != key) display[key] = keep
        if (key !in rank) userKeys.add(key)
        put(key, USER_RANK)
    }

    /**
     * A user word kept in lower case (first typed at a sentence start) takes the capitals it is typed with
     * mid-sentence (Kotlin). Words from the list and ones already spelled keep theirs. True if it changed.
     */
    @Synchronized fun respell(word: String): Boolean {
        val key = word.lowercase()
        if (word == key || key !in userKeys || key in display) return false
        display[key] = word
        return true
    }

    /** Resamples polyline (px[0..m), py[0..m)) with precomputed cumulative lengths seg[0..m) into (ox, oy) of size n. */
    private fun resampleInto(px: FloatArray, py: FloatArray, seg: FloatArray, m: Int, ox: FloatArray, oy: FloatArray, n: Int) {
        val total = seg[m - 1]
        if (m == 1 || total == 0f) {
            val x0 = px[0]; val y0 = py[0]
            for (k in 0 until n) { ox[k] = x0; oy[k] = y0 }
            return
        }
        val invNm1 = 1f / (n - 1)
        var j = 1
        for (k in 0 until n) {
            val d = total * k * invNm1
            while (j < m - 1 && seg[j] < d) j++
            val prevSeg = seg[j - 1]
            val span = seg[j] - prevSeg
            val t = if (span == 0f) 0f else (d - prevSeg) / span
            val x0 = px[j - 1]; val y0 = py[j - 1]
            ox[k] = x0 + (px[j] - x0) * t
            oy[k] = y0 + (py[j] - y0) * t
        }
    }

    /** Centred and scaled to unit size (longest side of the bounding box). */
    private fun normShapeInto(px: FloatArray, py: FloatArray, n: Int, ox: FloatArray, oy: FloatArray) {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var sumX = 0f; var sumY = 0f
        for (i in 0 until n) {
            val x = px[i]; val y = py[i]
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            sumX += x; sumY += y
        }
        val cx = sumX / n; val cy = sumY / n
        val invSc = 1f / maxOf(maxX - minX, maxY - minY, 1e-3f)
        for (i in 0 until n) {
            ox[i] = (px[i] - cx) * invSc
            oy[i] = (py[i] - cy) * invSc
        }
    }

    /** The nearest few letters (always at least the closest two), within [radius], written into [out]. */
    private fun nearInto(px: Float, py: Float, keys: CharArray, kx: FloatArray, ky: FloatArray, nKeys: Int, radius: Float, out: CharArray): Int {
        val topC = CharArray(4)
        val topD = FloatArray(4)
        var count = 0
        for (i in 0 until nKeys) {
            val dx = kx[i] - px
            val dy = ky[i] - py
            val dSq = dx * dx + dy * dy
            if (count < 4 || dSq < topD[3]) {
                var pos = count
                if (pos == 4) pos = 3 else count++
                while (pos > 0 && dSq < topD[pos - 1]) {
                    topD[pos] = topD[pos - 1]
                    topC[pos] = topC[pos - 1]
                    pos--
                }
                topD[pos] = dSq
                topC[pos] = keys[i]
            }
        }
        val radSq = radius * radius
        var outN = 0
        for (i in 0 until count) {
            if (i < 2 || topD[i] <= radSq) out[outN++] = topC[i]
        }
        return outN
    }

    /**
     * Returns up to [limit] words, best first. Keys are usually taller than wide, so the
     * y axis is rescaled by [keyWidth]/[keyHeight] to make every key square before matching.
     */
    fun decode(path: List<P>, centers: Map<Char, P>, keyWidth: Float, keyHeight: Float = keyWidth, limit: Int = 8,
               previous: String = ""): List<String> {
        val m = path.size
        if (m < 2) return emptyList()
        val sy = keyWidth / keyHeight
        // the user's habitual offset (learned), taken out before matching
        val bx = biasX * keyWidth; val by = biasY * keyHeight
        val px = FloatArray(m)
        val py = FloatArray(m)
        val seg = FloatArray(m)
        for (i in 0 until m) {
            val p = path[i]
            val x = p.x - bx
            val y = (p.y - by) * sy
            px[i] = x; py[i] = y
            if (i > 0) {
                val dx = x - px[i - 1]; val dy = y - py[i - 1]
                seg[i] = seg[i - 1] + sqrt(dx * dx + dy * dy)
            }
        }
        val pv = previous.lowercase()
        prevWord = pv
        // Flat key center arrays for O(1) lookup without boxing
        val cx = FloatArray(26)
        val cy = FloatArray(26)
        val hasKey = BooleanArray(26)
        val keys = CharArray(centers.size)
        val kx = FloatArray(centers.size)
        val ky = FloatArray(centers.size)
        var nKeys = 0
        var hasOtherKeys = false
        for ((ch, p) in centers) {
            val sx = p.x; val syVal = p.y * sy
            keys[nKeys] = ch; kx[nKeys] = sx; ky[nKeys] = syVal; nKeys++
            val idx = ch.code - 'a'.code
            if (idx in 0..25) { cx[idx] = sx; cy[idx] = syVal; hasKey[idx] = true }
            else hasOtherKeys = true
        }
        val ux = FloatArray(SAMPLES); val uy = FloatArray(SAMPLES)
        val unx = FloatArray(SAMPLES); val uny = FloatArray(SAMPLES)
        resampleInto(px, py, seg, m, ux, uy, SAMPLES)
        normShapeInto(ux, uy, SAMPLES, unx, uny)
        val userLen = seg[m - 1]
        val startX = px[0]; val startY = py[0]
        val endX = px[m - 1]; val endY = py[m - 1]
        return decodeScaled(startX, startY, endX, endY, ux, uy, unx, uny, userLen,
            keys, kx, ky, nKeys, cx, cy, hasKey, hasOtherKeys, centers, sy, keyWidth, limit, pv, strict = true)
            .ifEmpty {
                decodeScaled(startX, startY, endX, endY, ux, uy, unx, uny, userLen,
                    keys, kx, ky, nKeys, cx, cy, hasKey, hasOtherKeys, centers, sy, keyWidth, limit, pv, strict = false)
            }
    }

    private fun decodeScaled(
        startX: Float, startY: Float, endX: Float, endY: Float,
        ux: FloatArray, uy: FloatArray, unx: FloatArray, uny: FloatArray, userLen: Float,
        keys: CharArray, kx: FloatArray, ky: FloatArray, nKeys: Int,
        cx: FloatArray, cy: FloatArray, hasKey: BooleanArray, hasOtherKeys: Boolean,
        centers: Map<Char, P>, sy: Float, keyWidth: Float, limit: Int, pv: String, strict: Boolean,
    ): List<String> {
        val n = SAMPLES
        val invN = 1f / n
        val invKeyW = 1f / keyWidth
        val invNKeyW = invN * invKeyW
        val missThresh = keyWidth * 0.7f
        val missThreshSq = missThresh * missThresh
        val minIdealLen = userLen * LEN_MIN - keyWidth
        val maxIdealLen = userLen * LEN_MAX + keyWidth
        val radius = keyWidth * (if (strict) 1.3f else 2.2f)
        val starts = CharArray(4)
        val ends = CharArray(4)
        val nStarts = nearInto(startX, startY, keys, kx, ky, nKeys, radius, starts)
        val nEnds = nearInto(endX, endY, keys, kx, ky, nKeys, radius, ends)

        val locW = LOC_W; val shapeW = SHAPE_W; val missW = MISS_W; val freqW = FREQ_W; val anchorW = ANCHOR_W
        val cornerCut = CORNER_CUT
        val canPrune = locW >= 0f && shapeW >= 0f && missW >= 0f
        val invLocScale = if (locW > 0f) 1f / (locW * invNKeyW) else Float.POSITIVE_INFINITY
        val invShapeScale = if (shapeW > 0f) 1f / (shapeW * invN) else Float.POSITIVE_INFINITY
        val hasCounts = counts.isNotEmpty()
        val prevPairs = if (pv.isEmpty() || pairsByPrev.isEmpty()) null else pairsByPrev[pv]
        val personalUniW = PERSONAL_UNI; val personalPairW = PERSONAL_PAIR

        // Scratch arrays reused across every candidate word (zero inner-loop allocations)
        var idealX = FloatArray(32)
        var idealY = FloatArray(32)
        var idealSeg = FloatArray(32)
        var denseX = FloatArray(64)
        var denseY = FloatArray(64)
        var denseSeg = FloatArray(64)
        val rx = FloatArray(n)
        val ry = FloatArray(n)

        // Small top-limit selection buffer (avoids allocating Pair + sorting all candidates)
        val cap = maxOf(limit, 1)
        val topW = arrayOfNulls<String>(cap)
        val topS = FloatArray(cap)
        var topCount = 0

        for (si in 0 until nStarts) {
            val s = starts[si]
            for (ei in 0 until nEnds) {
                val e = ends[ei]
                val bucket = endBucket(s, e, create = false) ?: continue
                val list = bucket.words
                val lnRanks = bucket.lnRanks
                val listSize = list.size
                for (wi in 0 until listSize) {
                    val w = list[wi]
                    val freq = freqW * lnRanks[wi]
                    var pers = 0f
                    if (hasCounts) {
                        val c = counts[w] ?: 0
                        if (c > 0) pers += personalUniW * ln(1f + c)
                    }
                    if (prevPairs != null) {
                        val p = prevPairs[w] ?: 0
                        if (p > 0) pers += personalPairW * ln(1f + p)
                    }
                    var anchor = 0f
                    if (anchorW > 0f) {
                        val si = s.code - 'a'.code
                        val ei = e.code - 'a'.code
                        if (si in 0..25 && hasKey[si]) {
                            val dx = startX - cx[si]; val dy = startY - cy[si]
                            anchor += sqrt(dx * dx + dy * dy)
                        }
                        if (ei in 0..25 && hasKey[ei]) {
                            val dx = endX - cx[ei]; val dy = endY - cy[ei]
                            anchor += sqrt(dx * dx + dy * dy)
                        }
                        anchor *= anchorW * invKeyW
                    }
                    val baseCost = freq - pers + anchor
                    val pruning = canPrune && topCount == cap
                    val cutoff = if (pruning) topS[cap - 1] else Float.POSITIVE_INFINITY
                    if (pruning && baseCost >= cutoff) continue

                    val wLen = w.length
                    if (wLen > idealX.size) {
                        idealX = FloatArray(wLen)
                        idealY = FloatArray(wLen)
                        idealSeg = FloatArray(wLen)
                    }
                    val denseCap = wLen * 8 + 8
                    if (denseCap > denseX.size) {
                        denseX = FloatArray(denseCap)
                        denseY = FloatArray(denseCap)
                        denseSeg = FloatArray(denseCap)
                    }
                    var im = 0
                    var prevCh = '\u0000'
                    var ok = true
                    var idealLen = 0f
                    for (ci in 0 until wLen) {
                        val ch = w[ci]
                        if (ch == '\'') continue
                        if (im > 0 && ch == prevCh) continue
                        val lx: Float; val ly: Float
                        val idx = ch.code - 'a'.code
                        if (idx in 0..25) {
                            if (!hasKey[idx]) { ok = false; break }
                            lx = cx[idx]; ly = cy[idx]
                        } else if (hasOtherKeys) {
                            val p = centers[ch]
                            if (p == null) { ok = false; break }
                            lx = p.x; ly = p.y * sy
                        } else {
                            ok = false; break
                        }
                        if (im > 0) {
                            val dx = lx - idealX[im - 1]; val dy = ly - idealY[im - 1]
                            idealLen += sqrt(dx * dx + dy * dy)
                            idealSeg[im] = idealLen
                        } else {
                            idealSeg[0] = 0f
                        }
                        idealX[im] = lx; idealY[im] = ly
                        prevCh = ch
                        im++
                    }
                    if (!ok || im < 2) continue
                    if (strict && (idealLen > maxIdealLen || idealLen < minIdealLen)) continue

                    // Build the ideal polyline (human gestures round corners), resample it into (rx, ry),
                    // then measure the location distance and the bounding box used by the shape channel.
                    val maxDRaw = if (pruning && locW > 0f) (cutoff - baseCost) * invLocScale + 1e-3f else Float.POSITIVE_INFINITY
                    var dm = 0
                    if (cornerCut > 0f && im > 2) {
                        denseX[0] = idealX[0]; denseY[0] = idealY[0]; denseSeg[0] = 0f; dm = 1
                        var j = 1
                        while (j < im - 1) {
                            val vx = idealX[j]; val vy = idealY[j]
                            val ex = vx + (idealX[j - 1] - vx) * cornerCut
                            val ey = vy + (idealY[j - 1] - vy) * cornerCut
                            val aDx = ex - denseX[dm - 1]; val aDy = ey - denseY[dm - 1]
                            denseSeg[dm] = denseSeg[dm - 1] + sqrt(aDx * aDx + aDy * aDy)
                            denseX[dm] = ex; denseY[dm] = ey; dm++
                            val xx = vx + (idealX[j + 1] - vx) * cornerCut
                            val yy = vy + (idealY[j + 1] - vy) * cornerCut
                            for (t in 1..6) {
                                val tt = t / 6f; val it = 1f - tt
                                val bx = it * it * ex + 2f * it * tt * vx + tt * tt * xx
                                val by = it * it * ey + 2f * it * tt * vy + tt * tt * yy
                                val bDx = bx - denseX[dm - 1]; val bDy = by - denseY[dm - 1]
                                denseSeg[dm] = denseSeg[dm - 1] + sqrt(bDx * bDx + bDy * bDy)
                                denseX[dm] = bx; denseY[dm] = by; dm++
                            }
                            j++
                        }
                        val lDx = idealX[im - 1] - denseX[dm - 1]; val lDy = idealY[im - 1] - denseY[dm - 1]
                        denseSeg[dm] = denseSeg[dm - 1] + sqrt(lDx * lDx + lDy * lDy)
                        denseX[dm] = idealX[im - 1]; denseY[dm] = idealY[im - 1]; dm++
                    } else {
                        for (k in 0 until im) { denseX[k] = idealX[k]; denseY[k] = idealY[k]; denseSeg[k] = idealSeg[k] }
                        dm = im
                    }
                    resampleInto(denseX, denseY, denseSeg, dm, rx, ry, n)
                    var dRaw = 0f
                    var pruned = false
                    var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
                    var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                    var sumX = 0f; var sumY = 0f
                    for (k in 0 until n) {
                        val x = rx[k]; val y = ry[k]
                        if (x < minX) minX = x; if (x > maxX) maxX = x
                        if (y < minY) minY = y; if (y > maxY) maxY = y
                        sumX += x; sumY += y
                        val dx = x - ux[k]; val dy = y - uy[k]
                        dRaw += sqrt(dx * dx + dy * dy)
                        if (dRaw >= maxDRaw) { pruned = true; break }
                    }
                    if (pruned) continue
                    val afterD = baseCost + locW * (dRaw * invNKeyW)
                    if (pruning && afterD >= cutoff) continue

                    // Shape channel (SHARK2): same gesture drawn smaller / bigger / shifted still matches
                    val maxDsRaw = if (pruning && shapeW > 0f) (cutoff - afterD) * invShapeScale + 1e-3f else Float.POSITIVE_INFINITY
                    val rcx = sumX * invN; val rcy = sumY * invN
                    val invSc = 1f / maxOf(maxX - minX, maxY - minY, 1e-3f)
                    var dsRaw = 0f
                    for (k in 0 until n) {
                        val dx = (rx[k] - rcx) * invSc - unx[k]
                        val dy = (ry[k] - rcy) * invSc - uny[k]
                        dsRaw += sqrt(dx * dx + dy * dy)
                        if (dsRaw >= maxDsRaw) { pruned = true; break }
                    }
                    if (pruned) continue
                    val afterDs = afterD + shapeW * (dsRaw * invN)
                    if (pruning && afterDs >= cutoff) continue

                    // Every letter's key should be visited somewhere along the path (squared distance in inner loop)
                    var miss = 0f
                    for (ci in 0 until im) {
                        val lx = idealX[ci]; val ly = idealY[ci]
                        var bestSq = Float.MAX_VALUE
                        for (k in 0 until n) {
                            val dx = lx - ux[k]; val dy = ly - uy[k]
                            val dSq = dx * dx + dy * dy
                            if (dSq < bestSq) bestSq = dSq
                        }
                        if (bestSq > missThreshSq) {
                            miss += sqrt(bestSq) * invKeyW
                            if (pruning && afterDs + missW * miss >= cutoff) { pruned = true; break }
                        }
                    }
                    if (pruned) continue

                    val score = afterDs + missW * miss
                    if (topCount < cap || score < topS[cap - 1]) {
                        var pos = topCount
                        if (pos == cap) pos = cap - 1 else topCount++
                        while (pos > 0 && score < topS[pos - 1]) {
                            topS[pos] = topS[pos - 1]
                            topW[pos] = topW[pos - 1]
                            pos--
                        }
                        topS[pos] = score
                        topW[pos] = w
                    }
                }
            }
        }
        val out = ArrayList<String>(topCount)
        for (i in 0 until topCount) {
            val w = topW[i]!!
            out.add(display[w] ?: w)
        }
        return out
    }

    /**
     * Completions of the word being typed, best first: the typed word itself when it is a word, then
     * longer words by frequency and this user's picks (more so after [previous]).
     */
    @Synchronized fun complete(prefix: String, previous: String = "", limit: Int = 6): List<String> {
        val p = prefix.lowercase()
        if (p.isEmpty() || limit <= 0) return emptyList()
        val pv = previous.lowercase()
        prevWord = pv
        val hasExact = p in rank && p !in blocked
        val keepOthers = if (hasExact) limit - 1 else limit
        val topW = arrayOfNulls<String>(maxOf(keepOthers, 1))
        val topS = FloatArray(maxOf(keepOthers, 1))
        var topCount = 0

        if (keepOthers > 0) {
            val bucket = sortedBucketFor(p[0])
            val rawIdx = bucket.binarySearch(p)
            var i = if (rawIdx >= 0) rawIdx else -(rawIdx + 1)
            val sz = bucket.size
            val pLen = p.length
            val hasBlocked = blocked.isNotEmpty()
            val hasCounts = counts.isNotEmpty()
            val prevPairs = if (pv.isEmpty() || pairsByPrev.isEmpty()) null else pairsByPrev[pv]
            val freqW = FREQ_W; val personalUniW = PERSONAL_UNI; val personalPairW = PERSONAL_PAIR
            while (i < sz) {
                val w = bucket[i++]
                if (!w.startsWith(p)) break
                if (hasExact && w == p) continue
                if (hasBlocked && w in blocked) continue
                var pers = 0f
                if (hasCounts) {
                    val c = counts[w] ?: 0
                    if (c > 0) pers += personalUniW * ln(1f + c)
                }
                if (prevPairs != null) {
                    val pc = prevPairs[w] ?: 0
                    if (pc > 0) pers += personalPairW * ln(1f + pc)
                }
                val score = freqW * ln((rank[w] ?: 40000) + 10f) - pers + 0.02f * (w.length - pLen)
                if (topCount < keepOthers || score < topS[keepOthers - 1]) {
                    var pos = topCount
                    if (pos == keepOthers) pos = keepOthers - 1 else topCount++
                    while (pos > 0 && score < topS[pos - 1]) {
                        topS[pos] = topS[pos - 1]
                        topW[pos] = topW[pos - 1]
                        pos--
                    }
                    topS[pos] = score
                    topW[pos] = w
                }
            }
        }
        val out = ArrayList<String>((if (hasExact) 1 else 0) + topCount)
        if (hasExact) out.add(display[p] ?: p)
        for (i in 0 until topCount) {
            val w = topW[i]!!
            out.add(display[w] ?: w)
        }
        return out
    }

    /** Words this user typed right after [previous], most frequent first (next-word prediction). */
    @Synchronized fun nextWords(previous: String, limit: Int = 5): List<String> {
        val pv = previous.lowercase()
        if (pv.isEmpty()) return emptyList()
        val m = pairsByPrev[pv] ?: return emptyList()
        return m.entries.filter { it.value >= 2 && it.key !in blocked }
            .sortedByDescending { it.value }.take(limit).map { display[it.key] ?: it.key }
    }

    // ---- personalisation: what this user glides, after which word, and where their finger lands ----
    private val counts = HashMap<String, Int>()
    private val pairs = HashMap<String, Int>()
    private val pairsByPrev = HashMap<String, HashMap<String, Int>>()
    @Volatile private var prevWord = ""
    @Volatile var biasX = 0f; private set
    @Volatile var biasY = 0f; private set
    var version = 0; private set

    private fun putPair(pv: String, w: String, v: Int) {
        pairs["$pv $w"] = v
        pairsByPrev.getOrPut(pv) { HashMap() }[w] = v
    }

    /**
     * The user ended up with [word] (kept the first candidate, picked another, or typed it): count it, and
     * when [path] is given, move the learned offset towards where this gesture started and ended
     * relative to the word's first and last keys.
     */
    @Synchronized fun learn(word: String, previous: String = "", path: List<P>? = null, centers: Map<Char, P>? = null,
                            keyWidth: Float = 1f, keyHeight: Float = keyWidth) {
        val w = word.lowercase()
        if (w.length < 2 || !w.all { it in 'a'..'z' || it == '\'' }) return
        counts[w] = minOf((counts[w] ?: 0) + 1, 1000)
        val pv = previous.lowercase()
        if (pv.isNotEmpty()) {
            val next = minOf((pairsByPrev[pv]?.get(w) ?: 0) + 1, 1000)
            putPair(pv, w, next)
        }
        if (!rank.containsKey(w)) put(w, USER_RANK)
        if (path != null && centers != null && path.size >= 2) {
            val a = centers[w.first()]; val b = centers[w.last { it != '\'' }]
            if (a != null && b != null) {
                val dx = ((path.first().x - a.x) + (path.last().x - b.x)) / 2 / keyWidth
                val dy = ((path.first().y - a.y) + (path.last().y - b.y)) / 2 / keyHeight
                biasX = (biasX * (1 - BIAS_RATE) + dx * BIAS_RATE).coerceIn(-0.6f, 0.6f)
                biasY = (biasY * (1 - BIAS_RATE) + dy * BIAS_RATE).coerceIn(-0.6f, 0.6f)
            }
        }
        version++
    }

    @Synchronized fun serialize(): String = buildString {
        append("B\t").append(biasX).append('\t').append(biasY).append('\n')
        counts.forEach { (w, c) -> append("U\t").append(w).append('\t').append(c).append('\n') }
        pairs.forEach { (k, c) -> append("P\t").append(k).append('\t').append(c).append('\n') }
        blocked.forEach { append("X\t").append(it).append('\n') }
    }

    @Synchronized fun load(text: String) {
        for (line in text.lineSequence()) {
            val f = line.split('\t')
            when (f.getOrNull(0)) {
                "B" -> if (f.size == 3) { biasX = f[1].toFloatOrNull() ?: 0f; biasY = f[2].toFloatOrNull() ?: 0f }
                "U" -> if (f.size == 3) { counts[f[1]] = f[2].toIntOrNull() ?: 0; if (!rank.containsKey(f[1])) put(f[1], USER_RANK) }
                "P" -> if (f.size == 3) {
                    val v = f[2].toIntOrNull() ?: 0
                    val sp = f[1].indexOf(' ')
                    if (sp > 0) putPair(f[1].substring(0, sp), f[1].substring(sp + 1), v)
                    else pairs[f[1]] = v
                }
                "X" -> if (f.size == 2) blocked.add(f[1])
            }
        }
    }

    companion object {
        /**
         * How a typed word is kept: a capital only on the first letter of a word that starts a sentence is the
         * sentence's (shift / auto-caps), not the word's, so "Gonna" there is kept as "gonna"; inner capitals
         * (FlickIME, iPhone, NASA) are the word's own.
         */
        fun userForm(word: String, sentenceStart: Boolean): String =
            if (sentenceStart && word.isNotEmpty() && word[0].isUpperCase() && word.drop(1).none { it.isUpperCase() }) word.lowercase()
            else word

        /** Whether a word typed right after [before] starts a sentence: nothing before it, or . ! ? or a line break. */
        fun startsSentence(before: String): Boolean {
            var i = before.length - 1
            while (i >= 0 && (before[i] == ' ' || before[i] == '\t' || before[i] in "\"'([{“‘「『（")) i--
            return i < 0 || before[i] == '\n' || before[i] in ".!?。！？"
        }

        private const val SAMPLES = 48
        const val USER_RANK = 300
        var LOC_W = 1f
        var SHAPE_W = 3f
        var MISS_W = 0.05f
        var FREQ_W = 0.15f
        var PERSONAL_UNI = 0.25f
        var PERSONAL_PAIR = 0.15f
        var ANCHOR_W = 0.6f
        var LEN_MIN = 0.6f
        var LEN_MAX = 1.5f
        var CORNER_CUT = 0.35f
        // learning a finger offset did not help in simulation (the shape channel already absorbs it): off
        var BIAS_RATE = 0f
    }
}
