package dev.flickime.engine

import dev.flickime.engine.Candidate.Source as S

class Converter(
    private val dict: Dictionary,
    private val english: Map<String, List<String>>,
    private val symbols: Map<String, List<String>> = emptyMap(),
    val history: UserHistory = UserHistory(),
    val userDict: UserDictionary = UserDictionary(),
    private val lm: LanguageModel? = null,
    /** POS ids allowed as dictionary predictions (assets/predict_ids.txt); null = all. */
    private val predictIds: Set<Int>? = null,
) {
    /** Kana numbers become digit nodes in the lattice ([JaNumbers]); cost = numberCost + numberCostPerChar per kana. */
    var numbers = true
    var numberCost = System.getenv("EVAL_NUMBER_COST")?.toInt() ?: 4000
    var numberCostPerChar = 0

    /** Cost of a bare one-kana node that keeps the lattice connected (tuning knob). */
    var unkNodeCost = 12000

    /** reading -> single kanji in Mozc's frequency order (assets/single_kanji.tsv), shown after the words. */
    @Volatile var singleKanji: Map<String, String> = emptyMap()

    private fun kanjiOf(reading: String): List<String> {
        val s = singleKanji[reading] ?: return emptyList()
        val out = ArrayList<String>(s.length); var i = 0
        while (i < s.length) { val n = Character.charCount(s.codePointAt(i)); out.add(s.substring(i, i + n)); i += n }
        return out
    }

    /** How much the language model counts against the dictionary costs when ranking sentences. */
    var lmWeight = DEFAULT_LM_WEIGHT
        set(v) { field = v; synchronized(this) { cache.clear(); zenzCache.clear(); zenzAllOrder.clear(); zenzSlipCache.clear(); slipCache.clear(); slipListCache.clear() } }

    /**
     * [entry] >= 0 points into the system dictionary; otherwise [text] holds the surface.
     * [fixedReading]: the word's reading with one slipped kana put back (a forgotten ゛ / ゜ / 小 or a neighbouring
     * key's kana; only in [build] with slips); the typed one otherwise.
     */
    private class Node(
        val start: Int, val end: Int, val entry: Int, val text: String?,
        val lid: Int, val rid: Int, val cost: Int, val fixedReading: String? = null,
    ) {
        var total = Int.MAX_VALUE
        var prev: Node? = null
        var surfaceCache: String? = null
        var hashCache = 0L
        var hashed = false
        var uniIdx = -2
    }

    private fun surfaceOf(n: Node): String = n.surfaceCache ?: (n.text ?: dict.surface(n.entry)).also { n.surfaceCache = it }
    /** The language model knows words by surface + reading (行っ/いっ ≠ 行っ/おこなっ). */
    private fun hashOf(n: Node, reading: String): Long {
        if (!n.hashed) {
            val s = surfaceOf(n)
            n.hashCache = if (n.fixedReading != null) LanguageModel.hash(s, n.fixedReading)
                else LanguageModel.hash(s, reading, n.start, n.end)
            n.hashed = true
        }
        return n.hashCache
    }

    private fun uniIdxOf(n: Node, reading: String, m: LanguageModel): Int {
        val u = n.uniIdx
        if (u != -2) return u
        val idx = m.unigramIndex(hashOf(n, reading))
        n.uniIdx = idx
        return idx
    }

    private class Lattice(val n: Int, val ends: Array<ArrayList<Node>>, val bos: Node)

    /**
     * A whole-reading conversion: its words and its score (lower is better); [zenz]: the score zenz ranked it by
     * (n-gram and zenz together, lower is better), NaN when zenz has not ranked it.
     */
    class Sentence(val segments: List<Pair<Int, String>>, val score: Int, val zenz: Float = Float.NaN) {
        val surface: String = when (segments.size) {
            0 -> ""
            1 -> segments[0].second
            else -> buildString { for (s in segments) append(s.second) }
        }
    }

    private fun boost(reading: String, surface: String) = history.score(reading, surface)

    /**
     * Cost of a dictionary entry the user has picked before (sc > 0) or passed over (sc < 0).
     * A picked word first becomes the cheapest of its reading, then gets a bonus that is small for
     * one- and two-kana readings: a flat bonus of up to 5400 on particles and single kana the user
     * types all the time made the lattice chop sentences into them (き|い|た…).
     */
    private fun learnedCost(len: Int, cost: Int, minCost: Int, sc: Int): Int {
        if (sc <= 0) return cost - sc
        val cap = when (len) { 1 -> boostCap1; 2 -> boostCap2; else -> Int.MAX_VALUE }
        return minOf(cost, minCost) - minOf(sc, cap)
    }
    var boostCap1 = 150
    var boostCap2 = 500
    private fun boosted(w: UserDictionary.Word): Int = USER_COST - boost(w.reading, w.surface)

    private fun punctuation(c: Char): Pair<Int, Int>? = when (c) {
        '？', '?' -> 2648 to 0
        '！', '!' -> 2646 to 0
        '…', '‥' -> 2651 to 0
        '「', '『', '（' -> 2656 to 0
        '」', '』', '）' -> 2655 to 0
        '・' -> 2644 to 500
        '〜', '～' -> 2654 to 500
        else -> null
    }

    // Reusable scratch buffers for build() (called under synchronized(this))
    private val bestCostByLid = IntArray(dict.connSize)
    private val bestNodeByLid = arrayOfNulls<Node>(dict.connSize)
    private val bestStampByLid = IntArray(dict.connSize)
    private val ridBestCost = IntArray(dict.connSize)
    private val ridBestNode = arrayOfNulls<Node>(dict.connSize)
    private val ridBestPos = IntArray(dict.connSize)
    private val ridStamp = IntArray(dict.connSize)
    private val uniqueRids = IntArray(dict.connSize)
    private var buildStamp = 0
    private val prefixRanges = LongArray(dict.maxReadingLen + 2)
    private val predictAllowed: BooleanArray? = predictIds?.let { ids ->
        BooleanArray(dict.connSize) { it in ids }
    }

    /**
     * [slips]: also dictionary words whose reading differs from what was typed in one kana that slipped
     * ([slipForms]: ひきだせ for ひきたせ, かいしゃ for かいしや, にほん for ひほん), at that slip's penalty each, for [slipFix].
     */
    private fun build(reading: String, slips: Boolean = false, wide: Boolean = true): Lattice {
        val n = reading.length
        val ends = Array(n + 1) { ArrayList<Node>() }
        val bos = Node(0, 0, -1, "", 0, 0, 0).also { it.total = 0; it.surfaceCache = "" }
        ends[0].add(bos)
        val userEmpty = userDict.isEmpty()
        val historyEmpty = history.isEmpty()
        val marked = if (slips) StringBuilder(reading) else null
        val slipChars = if (slips) arrayOfNulls<String>(n) else null
        val slipCosts = if (slips) arrayOfNulls<IntArray>(n) else null
        if (slips) for (j in 0 until n) slipForms(reading[j], wide)?.let { slipChars!![j] = it.first; slipCosts!![j] = it.second }
        for (i in 0 until n) {
            val prevs = ends[i]
            if (prevs.isEmpty()) continue
            var stamp = ++buildStamp
            if (stamp == Int.MAX_VALUE) {
                bestStampByLid.fill(0); ridStamp.fill(0); buildStamp = 1; stamp = 1
            }
            // Deduplicate prevs by rid (keeping minimum total, earliest on tie) while preserving cross-rid tie order
            var uniqCount = 0
            for (pi in 0 until prevs.size) {
                val p = prevs[pi]
                val rid = p.rid
                if (ridStamp[rid] != stamp) {
                    ridStamp[rid] = stamp
                    ridBestCost[rid] = p.total
                    ridBestNode[rid] = p
                    ridBestPos[rid] = pi
                    uniqueRids[uniqCount++] = rid
                } else if (p.total < ridBestCost[rid]) {
                    ridBestCost[rid] = p.total
                    ridBestNode[rid] = p
                    ridBestPos[rid] = pi
                }
            }
            fun place(node: Node) {
                val lid = node.lid
                if (bestStampByLid[lid] != stamp) {
                    var bc = Int.MAX_VALUE
                    var bn: Node = prevs[0]
                    var bPos = Int.MAX_VALUE
                    for (u in 0 until uniqCount) {
                        val rid = uniqueRids[u]
                        val v = ridBestCost[rid] + dict.connection(rid, lid)
                        if (v < bc || (v == bc && ridBestPos[rid] < bPos)) {
                            bc = v; bn = ridBestNode[rid]!!; bPos = ridBestPos[rid]
                        }
                    }
                    bestStampByLid[lid] = stamp
                    bestCostByLid[lid] = bc
                    bestNodeByLid[lid] = bn
                }
                node.total = bestCostByLid[lid] + node.cost
                node.prev = bestNodeByLid[lid]
                ends[node.end].add(node)
            }
            val ch0 = reading[i]
            punctuation(ch0)?.let { (id, cost) ->
                place(Node(i, i + 1, -1, ch0.toString(), id, id, cost))
            }
            // numbers read out in kana, as digits (ごげん → 5限); the connection to counters does the rest
            if (numbers) for ((len, digits) in JaNumbers.at(reading, i)) {
                val native = digits.endsWith("つ")
                place(Node(i, i + len, -1, digits, NUMBER_ID, if (native) COUNTER_ID else NUMBER_ID, numberCost + numberCostPerChar * len))
            }
            val maxLen = minOf(dict.maxReadingLen, n - i)
            // Compute incrementally narrowed dictionary prefix ranges for reading[i .. i + len)
            var pr = dict.prefixStart(ch0)
            prefixRanges[1] = pr
            var dictMax = if (Dictionary.isEmptyRange(pr)) 0 else 1
            if (dictMax == 1) {
                var len = 2
                while (len <= maxLen) {
                    pr = dict.prefixStep(pr, len - 1, reading[i + len - 1], ch0)
                    if (Dictionary.isEmptyRange(pr)) break
                    prefixRanges[len] = pr
                    dictMax = len
                    len++
                }
            }
            // One kana of the word as it was meant: a ゛ / ゜ / 小 the user forgot, or the kana of the key next to the
            // one hit (one per word; each costs its slip's penalty).
            // Outer j / inner len visits every (i, end) in the exact same (j, f, e) order as outer len / inner j,
            // while pruning empty prefix ranges immediately (still checking userDict when non-empty).
            if (marked != null) {
                val jLimit = if (userEmpty) minOf(i + maxLen, i + dictMax + 1) else i + maxLen
                for (j in i until jLimit) {
                    val forms = slipChars!![j] ?: continue
                    val costs = slipCosts!![j]!!
                    val k = j - i
                    val origJ = reading[j]
                    for (fi in 0 until forms.length) {
                        val f = forms[fi]
                        val pen = costs[fi]
                        var mr = when (k) {
                            0 -> dict.prefixStart(f)
                            1 -> if (dictMax >= 1) dict.prefixStep(prefixRanges[1], 1, f, ch0) else 0L
                            else -> if (dictMax >= k) dict.prefixStep(prefixRanges[k], k, f) else 0L
                        }
                        if (userEmpty && Dictionary.isEmptyRange(mr)) continue
                        marked.setCharAt(j, f)
                        var len = k + 1
                        val firstCh = if (k == 0) f else ch0
                        while (len <= maxLen) {
                            val rIdx = if (!Dictionary.isEmptyRange(mr)) dict.exactAt(mr, len) else -1
                            if (rIdx >= 0 || !userEmpty) {
                                val fr = marked.substring(i, i + len)
                                if (!userEmpty) {
                                    for (w in userDict.lookup(fr)) {
                                        place(Node(i, i + len, -1, w.surface, w.posId, w.posId, boosted(w) + pen, fr))
                                    }
                                }
                                if (rIdx >= 0) {
                                    val s0 = dict.entryStart(rIdx)
                                    val s1 = dict.entryEnd(rIdx)
                                    val scores = if (!historyEmpty) history.scoresFor(fr) else null
                                    var onlySurf: String? = null
                                    var onlySc = 0
                                    var lenMask = 0
                                    var minCost = 0
                                    if (scores != null) {
                                        if (scores.size == 1) {
                                            val entry = scores.entries.first()
                                            onlySurf = entry.key
                                            onlySc = entry.value
                                        } else {
                                            for (sk in scores.keys) lenMask = lenMask or (1 shl minOf(sk.length, 31))
                                        }
                                        minCost = Int.MAX_VALUE
                                        for (e in s0 until s1) { val ec = dict.cost(e); if (ec < minCost) minCost = ec }
                                    }
                                    for (e in s0 until s1) {
                                        val ec = dict.cost(e)
                                        val c = if (scores == null) ec else {
                                            val sc = if (onlySurf != null) {
                                                if (dict.surfaceLen(e) == onlySurf.length && dict.surfaceMatchLen(e, onlySurf, 0) == onlySurf.length) onlySc else 0
                                            } else if ((lenMask and (1 shl minOf(dict.surfaceLen(e), 31))) == 0) 0
                                            else scores[dict.surface(e)] ?: 0
                                            learnedCost(len, ec, minCost, sc)
                                        }
                                        place(Node(i, i + len, e, null, dict.lid(e), dict.rid(e), c + pen, fr))
                                    }
                                }
                            }
                            len++
                            if (len > maxLen) break
                            if (!Dictionary.isEmptyRange(mr)) {
                                mr = dict.prefixStep(mr, len - 1, reading[i + len - 1], firstCh)
                            }
                            if (userEmpty && Dictionary.isEmptyRange(mr)) break
                        }
                        marked.setCharAt(j, origJ)
                    }
                }
            }
            val lenLimit = if (userEmpty) maxOf(1, dictMax) else maxLen
            for (len in 1..lenLimit) {
                val rIdx = if (len <= dictMax) dict.exactAt(prefixRanges[len], len) else -1
                val needR = !userEmpty || len == 1 || (rIdx >= 0 && !historyEmpty)
                val r = if (needR) reading.substring(i, i + len) else null
                val user = if (r == null || userEmpty) emptyList() else userDict.lookup(r)
                if (rIdx < 0 && user.isEmpty() && len > 1) continue
                for (w in user) place(Node(i, i + len, -1, w.surface, w.posId, w.posId, boosted(w)))
                if (rIdx >= 0) {
                    val s0 = dict.entryStart(rIdx)
                    val s1 = dict.entryEnd(rIdx)
                    val scores = if (!historyEmpty && r != null) history.scoresFor(r) else null
                    var onlySurf: String? = null
                    var onlySc = 0
                    var lenMask = 0
                    var minCost = 0
                    if (scores != null) {
                        if (scores.size == 1) {
                            val entry = scores.entries.first()
                            onlySurf = entry.key
                            onlySc = entry.value
                        } else {
                            for (sk in scores.keys) lenMask = lenMask or (1 shl minOf(sk.length, 31))
                        }
                        minCost = Int.MAX_VALUE
                        for (e in s0 until s1) { val ec = dict.cost(e); if (ec < minCost) minCost = ec }
                    }
                    for (e in s0 until s1) {
                        val ec = dict.cost(e)
                        val cost = if (scores == null) ec else {
                            val sc = if (onlySurf != null) {
                                if (dict.surfaceLen(e) == onlySurf.length && dict.surfaceMatchLen(e, onlySurf, 0) == onlySurf.length) onlySc else 0
                            } else if ((lenMask and (1 shl minOf(dict.surfaceLen(e), 31))) == 0) 0
                            else scores[dict.surface(e)] ?: 0
                            learnedCost(len, ec, minCost, sc)
                        }
                        place(Node(i, i + len, e, null, dict.lid(e), dict.rid(e), cost))
                    }
                }
                if (len == 1) place(Node(i, i + 1, -1, r, UNK_ID, UNK_ID, unkNodeCost)) // keeps the lattice connected
            }
        }
        return Lattice(n, ends, bos)
    }

    private fun toSegments(nodes: List<Node>) = nodes.map { (it.end - it.start) to surfaceOf(it) }

    private fun viterbi(lat: Lattice): List<Node> {
        var best: Node? = null; var bc = Int.MAX_VALUE
        for (p in lat.ends[lat.n]) {
            val v = p.total + dict.connection(p.rid, 0)
            if (v < bc) { bc = v; best = p }
        }
        val out = ArrayList<Node>()
        var cur = best
        while (cur != null && cur !== lat.bos) { out.add(cur); cur = cur.prev }
        out.reverse()
        return out
    }

    // Reusable primitive pool + binary min-heap for nBest() / nBestOneFix() (used under synchronized(this))
    private var stNode = arrayOfNulls<Node>(2048)
    private var stUid = IntArray(2048)
    private var stNeed = IntArray(2048)
    private var stG = IntArray(2048)
    private var stF = IntArray(2048)
    private var stNext = IntArray(2048)
    private var heapIdx = IntArray(2048)
    private var heapF = IntArray(2048)
    private val ridBestCost1 = IntArray(dict.connSize)
    private val ridStamp1 = IntArray(dict.connSize)
    private val uniqueRids1 = IntArray(dict.connSize)
    private val bestCost1ByLid = IntArray(dict.connSize)
    // Reusable scratch buffers for nBestOneFix() (used under synchronized(this))
    private var ofPosOffset = IntArray(64)
    private var ofStartCounts = IntArray(64)
    private var ofStartPos = IntArray(64)
    private var ofFillCursor = IntArray(64)
    private var ofH0 = IntArray(2048)
    private var ofH1 = IntArray(2048)
    private var ofStartNodes = arrayOfNulls<Node>(2048)
    private var ofStartUids = IntArray(2048)

    // L1-resident direct-mapped exact caches for LM bigram/trigram costs (invalidated only if lm.unkScale changes)
    private val biCacheK = LongArray(64)
    private val biCacheV = IntArray(64)
    private val biCacheStamp = IntArray(64)
    private val triCacheK0 = LongArray(1024)
    private val triCacheK1 = LongArray(1024)
    private val triCacheK2 = LongArray(1024)
    private val triCacheV = IntArray(1024)
    private val triCacheStamp = IntArray(1024)
    private var lmCacheStamp = 0
    private var lmCachedUnkScale = Float.NaN

    private fun ensureLmCache(m: LanguageModel): Int {
        if (m.unkScale != lmCachedUnkScale) {
            lmCachedUnkScale = m.unkScale
            lmCacheStamp++
            if (lmCacheStamp == 0) {
                biCacheStamp.fill(0)
                triCacheStamp.fill(0)
                lmCacheStamp = 1
            }
        }
        return lmCacheStamp
    }

    /** Distinct-surface k-best paths by backward A* over the forward Viterbi costs. */
    private fun nBest(lat: Lattice, k: Int, maxF: Int = Int.MAX_VALUE): List<Pair<List<Node>, Int>> {
        var stCount = 0
        var heapSize = 0
        var sNode = stNode; var sG = stG; var sF = stF; var sNext = stNext
        var hIdx = heapIdx; var hF = heapF

        fun push(nd: Node, g: Int, f: Int, next: Int) {
            val id = stCount++
            if (id >= sF.size) {
                val nCap = sF.size shl 1
                sNode = sNode.copyOf(nCap); stNode = sNode
                sG = sG.copyOf(nCap); stG = sG
                sF = sF.copyOf(nCap); stF = sF
                sNext = sNext.copyOf(nCap); stNext = sNext
            }
            sNode[id] = nd; sG[id] = g; sF[id] = f; sNext[id] = next
            var pos = heapSize++
            if (pos >= hF.size) {
                val nCap = hF.size shl 1
                hIdx = hIdx.copyOf(nCap); heapIdx = hIdx
                hF = hF.copyOf(nCap); heapF = hF
            }
            while (pos > 0) {
                val parent = (pos - 1) ushr 1
                if (f >= hF[parent]) break
                hF[pos] = hF[parent]
                hIdx[pos] = hIdx[parent]
                pos = parent
            }
            hF[pos] = f
            hIdx[pos] = id
        }

        var best = Int.MAX_VALUE
        val lastEnds = lat.ends[lat.n]
        for (i in 0 until lastEnds.size) {
            val e = lastEnds[i]
            if (e.total == Int.MAX_VALUE) continue
            val g = dict.connection(e.rid, 0)
            val f = e.total + g
            if (f < best) best = f
            if (f <= maxF) push(e, g, f, -1)
        }
        if (best > maxF) {
            if (stCount > 0) sNode.fill(null, 0, stCount)
            return emptyList()
        }
        val marginLimit = if (best == Int.MAX_VALUE) Int.MAX_VALUE else best + NBEST_MARGIN
        val limit = if (maxF < marginLimit) maxF else marginLimit
        val out = ArrayList<Pair<List<Node>, Int>>(minOf(k, 24))
        val seen = HashSet<String>(minOf(k * 2, 64))
        var pops = 0
        val sb = StringBuilder()
        while (heapSize > 0 && out.size < k && pops < MAX_POPS) {
            val curId = hIdx[0]
            val curF = hF[0]
            val last = --heapSize
            if (last > 0) {
                val xF = hF[last]
                val xIdx = hIdx[last]
                val half = heapSize ushr 1
                var pos = 0
                while (pos < half) {
                    var child = (pos shl 1) + 1
                    var cF = hF[child]
                    var cIdx = hIdx[child]
                    val right = child + 1
                    if (right < heapSize && hF[right] < cF) {
                        child = right
                        cF = hF[right]
                        cIdx = hIdx[right]
                    }
                    if (xF <= cF) break
                    hF[pos] = cF
                    hIdx[pos] = cIdx
                    pos = child
                }
                hF[pos] = xF
                hIdx[pos] = xIdx
            }
            pops++
            val curNode = sNode[curId]!!
            if (curNode === lat.bos) {
                val nodes = ArrayList<Node>()
                sb.setLength(0)
                var t = sNext[curId]
                while (t >= 0) {
                    val nd = sNode[t]!!
                    nodes.add(nd)
                    sb.append(surfaceOf(nd))
                    t = sNext[t]
                }
                if (seen.add(sb.toString())) out.add(nodes to curF)
                continue
            }
            val g = sG[curId] + curNode.cost
            val lid = curNode.lid
            val prevList = lat.ends[curNode.start]
            val prevSize = prevList.size
            for (i in 0 until prevSize) {
                val p = prevList[i]
                val pt = p.total
                if (pt == Int.MAX_VALUE) continue
                val ng = g + dict.connection(p.rid, lid)
                val nf = pt + ng
                if (nf > limit) continue
                push(p, ng, nf, curId)
            }
        }
        if (stCount > 0) sNode.fill(null, 0, stCount)
        return out
    }

    private fun cachedBosBigram(m: LanguageModel, stamp: Int, h: Long, nd: Node?, reading: String): Int {
        val slot = ((h xor (h ushr 32)).toInt()) and 63
        if (biCacheStamp[slot] == stamp && biCacheK[slot] == h) return biCacheV[slot]
        val ui = if (nd != null) uniIdxOf(nd, reading, m) else m.unigramIndex(h)
        val v = m.costBigram(LanguageModel.BOS, m.bosUniIdx, h, ui)
        biCacheK[slot] = h
        biCacheV[slot] = v
        biCacheStamp[slot] = stamp
        return v
    }

    private fun cachedTrigram(
        m: LanguageModel, stamp: Int,
        k0: Long, k1: Long, k2: Long,
        prevNode: Node?, curNode: Node?, reading: String,
        curUiHint: Int = -2,
    ): Int {
        val mix = (k0 xor (k0 ushr 32)).toInt() * 31 + (k1 xor (k1 ushr 32)).toInt() * 131 + (k2 xor (k2 ushr 32)).toInt()
        val slot = mix and 1023
        if (triCacheStamp[slot] == stamp && triCacheK0[slot] == k0 && triCacheK1[slot] == k1 && triCacheK2[slot] == k2) {
            return triCacheV[slot]
        }
        val pi = if (prevNode != null) uniIdxOf(prevNode, reading, m) else m.unigramIndex(k1)
        val wi = if (curUiHint != -2) curUiHint else if (curNode != null) uniIdxOf(curNode, reading, m) else m.unigramIndex(k2)
        val v = m.costTrigram(k0, k1, k2, pi, wi)
        triCacheK0[slot] = k0
        triCacheK1[slot] = k1
        triCacheK2[slot] = k2
        triCacheV[slot] = v
        triCacheStamp[slot] = stamp
        return v
    }

    /**
     * The word the user committed last (the learner sets it). While the text before the composition ends with it, the
     * language model reads a sentence as following that word instead of starting one ([leftContext]).
     */
    @Volatile var leftWord: CommitLearning.Word? = null
    /**
     * 0 = sentences always start fresh; 1 = the left word (when the LM knows it) is the first word's bigram context,
     * and the user's pair (left word, first word) counts as the pairs inside a sentence do; 2 = as 1, but the n-gram
     * cost is the better of the two starts. Off: the context applies to about half the commits of the author's log
     * (12/04 / 12/07 dev 55 / 44%), but zenz already reads the text before the composition, so the conversions did
     * not get better (one 95.3 / 94.3 → 95.3 / 94.3, top1 87.4 / 86.1 → 87.4 / 85.9 with 2 and without the pairs; zenz
     * off: one ±0.2, top1 ±0.5 in every mode).
     */
    var leftContext = System.getenv("EVAL_LEFT_CONTEXT")?.toInt() ?: 0
    /** The user's pair (left word, first word) counts ([leftContext] 1 and 2). */
    var leftPairs = (System.getenv("EVAL_LEFT_PAIRS") ?: "1") == "1"
    /** The n-gram reads a sentence after the left word at all (else only [leftPairs]). */
    var leftLm = (System.getenv("EVAL_LEFT_LM") ?: "1") == "1"

    /** The left word for a sentence typed after [context]: its surface and its LM hash (0 when the LM lacks it). */
    private class Left(val surface: String, val hash: Long) {
        val key get() = "\u0001" + surface + "\u0001" + hash
    }

    private fun leftOf(context: String): Left? {
        if (leftContext == 0 || context.isEmpty()) return null
        val w = leftWord ?: return null
        if (w.surface.isEmpty() || !context.endsWith(w.surface)) return null
        val h = LanguageModel.hash(w.surface, w.reading)
        val known = leftLm && lm?.knows(h) == true
        if (!known && (!leftPairs || history.isEmpty() || !history.hasPairs())) return null
        return Left(w.surface, if (known) h else 0L)
    }

    /** n-gram cost of a sentence's words ([hashes]), from the start of a sentence or after the word [left] (bigram). */
    private inline fun ngramCost(m: LanguageModel, stamp: Int, n: Int, reading: String, left: Long, hashAt: (Int) -> Long, nodeAt: (Int) -> Node?): Int {
        var c = 0
        var prev2 = 0L
        var prev = if (left != 0L) left else LanguageModel.BOS
        var prevNode: Node? = null
        var first = left == 0L
        for (i in 0 until n) {
            val nd = nodeAt(i)
            val h = hashAt(i)
            c += if (first) cachedBosBigram(m, stamp, h, nd, reading)
                else cachedTrigram(m, stamp, prev2, prev, h, prevNode, nd, reading)
            first = false
            prev2 = prev; prev = h; prevNode = nd
        }
        c += if (first) cachedBosBigram(m, stamp, LanguageModel.EOS, null, reading)
            else cachedTrigram(m, stamp, prev2, prev, LanguageModel.EOS, prevNode, null, reading, m.eosUniIdx)
        return c
    }

    private inline fun startCost(m: LanguageModel, stamp: Int, n: Int, reading: String, left: Left?, hashAt: (Int) -> Long, nodeAt: (Int) -> Node?): Int {
        if (left == null || left.hash == 0L) return ngramCost(m, stamp, n, reading, 0L, hashAt, nodeAt)
        val after = ngramCost(m, stamp, n, reading, left.hash, hashAt, nodeAt)
        return if (leftContext == 2) minOf(ngramCost(m, stamp, n, reading, 0L, hashAt, nodeAt), after) else after
    }

    private inline fun pairBonus(n: Int, left: Left?, surfaceAt: (Int) -> String): Int {
        if (history.isEmpty() || !history.hasPairs() || n == 0) return 0
        var bonus = 0
        var prevSurface = if (leftPairs) left?.surface else null
        for (i in 0 until n) {
            val s = surfaceAt(i)
            if (prevSurface != null) bonus += minOf(history.pair(prevSurface, s), 5) * PAIR_BONUS
            prevSurface = s
        }
        return bonus
    }

    private fun lmScore(nodes: List<Node>, reading: String, left: Left? = null): Int {
        val m = lm ?: return 0
        val stamp = ensureLmCache(m)
        val n = nodes.size
        val c = startCost(m, stamp, n, reading, left, { hashOf(nodes[it], reading) }, { nodes[it] })
        return (c * lmWeight).toInt() - pairBonus(n, left) { surfaceOf(nodes[it]) }
    }

    /** [lmScore] of a sentence given as its words (readingLength, surface). */
    private fun lmScoreOf(segs: List<Pair<Int, String>>, reading: String, left: Left? = null): Int {
        val m = lm ?: return 0
        val stamp = ensureLmCache(m)
        val n = segs.size
        val offs = IntArray(n + 1)
        for (i in 0 until n) offs[i + 1] = offs[i] + segs[i].first
        val c = startCost(m, stamp, n, reading, left, { LanguageModel.hash(segs[it].second, reading, offs[it], offs[it + 1]) }, { null })
        return (c * lmWeight).toInt() - pairBonus(n, left) { segs[it].second }
    }

    private val cache = object : LinkedHashMap<String, List<Sentence>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Sentence>>?) = size > 24
    }
    /**
     * N-best paths the ranking did not need (beyond [nbestKeep]), kept per reading so [candidates] can still
     * list them at the very end: reachable without giving up a place in the bar.
     */
    private val surplus = object : LinkedHashMap<String, List<Sentence>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Sentence>>?) = size > 24
    }
    private var cacheVersion = -1L

    /** Neural re-ranker (optional). */
    @Volatile var zenz: Zenz? = null
    private val segGenCache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
    }

    /** Paths taken from the lattice, and how many of them (best by the LM) are kept for zenz. */
    // search wider than what zenz scores: the cheapest path can hide from the 8-path A* behind its
    // Viterbi heuristic (真空|ライン vs 真空|ら|院), and the extra paths only cost trigram lookups
    // 24 (from the GLM loop of 11/29): full log ksr +0.4 / +0.5, one +0.1 / +0.2 (dev / test)
    var nbestSearch = 24
    var nbestKeep = NBEST

    /** Add zenz's greedy generation to the candidates it scores (tuning knobs). */
    var zenzGenerate = false
    var zenzGenPenalty = -2000

    /**
     * The whole-reading word buckets (dictionary words, English, symbols, single kanji) follow zenz's order: the
     * order of the one-word sentences it scored with the others, then the words it did not score, as before.
     * 0 = off (dictionary order); 1 = zenz's NLL alone for words added to the batch ([zenzAllWords]), 2 = their own
     * n-gram cost counts too ([zenzRerank]'s formula), 3 = the best sentence's cost stands in for theirs.
     * Overnight loop of 12/09 (DeepSeek), re-measured on both logs (12/04, 12/08), dev and test, zenz on: with no
     * word added to the batch ([zenzAllWords] 0, [zenzAllRank] 0) the answer is visible in the bar in 4 more rows
     * (one +0.1 / +0.2 / +0.1 / 0 pt), first places do not move and zenz scores the same batch as before.
     */
    var zenzAll = System.getenv("EVAL_ZENZ_ALL")?.toInt() ?: 1
    /**
     * How many whole-reading words the N-best lacks join the zenz batch (they take the re-conversions' room; at most
     * 15 in all). 0 (default): none. 8 (DeepSeek's pick, with [zenzAllRank] 1 and [zenzAllKata]) gains on 12/08
     * dev, the split it was tuned on (top1 86.3 -> 86.6%), but loses first places on the other three splits
     * (12/04 dev 87.4 -> 86.9, 12/04 test 86.6 -> 86.3, 12/08 test 83.9 -> 83.4%; 18 first places lost, 11 won);
     * with [zenzAllRank] 0 it still costs 3 first places, as fewer re-conversions get scored.
     */
    var zenzAllWords = System.getenv("EVAL_ZENZ_ALL_K")?.toInt() ?: 0
    /** 1 = a word whose zenz total beats the best sentence's joins the sentence ranking (it can come first). */
    var zenzAllRank = System.getenv("EVAL_ZENZ_ALL_RANK")?.toInt() ?: 0
    /** Also score the reading written in katakana as a word, when words join the batch ([zenzAllWords] > 0). */
    var zenzAllKata = (System.getenv("EVAL_ZENZ_ALL_KATA") ?: "1") != "0"
    /**
     * The reading in katakana takes the first place when the best sentence looks broken ([looksBroken]: an unknown
     * katakana word the n-gram cut into kana and kanji) and zenz scores the katakana at least [zenzKataGap] nats
     * better. zenz scores it alone, only then, so every other reading is ranked as before.
     * Both logs (12/04, 12/08), dev and test, zenz on: the check fires for 7 of 3218 conversions; with
     * [zenzKataCost] 0 the katakana answer comes first in 4 more rows (12/08 dev 2, 12/08 test 2), no first place
     * is lost, AJIMEE / casual / prediction the same, no speed change; with 1, 2 more rows. The shapes were drawn
     * from those very rows (the misses of DeepSeek's [zenzAllWords] run), so new logs have to confirm them.
     */
    var zenzKataFirst = (System.getenv("EVAL_ZENZ_KATA_FIRST") ?: "1") != "0"
    var zenzKataGap = System.getenv("EVAL_ZENZ_KATA_GAP")?.toFloat() ?: 0f
    /**
     * The n-gram cost the katakana counts with: 0 (default) = none (the broken sentence's high cost counts against
     * it), 1 = the best sentence's (only zenz decides).
     */
    var zenzKataCost = System.getenv("EVAL_ZENZ_KATA_COST")?.toInt() ?: 0
    /**
     * Round-5 experiments, off by default. [zenzKataShape]: which best sentences let the reading in katakana be
     * scored: 1 = broken-looking ([looksBroken], 1.46), 2 = any with a kanji (Savant), 3 = every one.
     * [zenzKataSeg] (DeepSeek): when the whole reading did not go first, the best sentence with a kanji segment written
     * in katakana (a reading of 2+ hiragana), scored by zenz and put first when [zenzKataSegGap] nats better:
     * 1 = the first such segment, 2 = the better of the first two.
     * Measured after 1.49 (both logs, dev and test, zenz on, gap 0 and cost 0, i.e. the loosest): first places won /
     * lost against shape 1: shape 2 +1 / -4, shape 3 +2 / -5, seg 1 +0 / -9, seg 2 +1 / -10; 5-13% slower. A larger gap
     * or cost only lets the katakana ahead in fewer rows, so no setting reaches +4: both left off.
     */
    var zenzKataShape = System.getenv("EVAL_ZENZ_KATA_SHAPE")?.toInt() ?: 1
    var zenzKataSeg = System.getenv("EVAL_KATA_SEG")?.toInt() ?: 0
    var zenzKataSegGap = System.getenv("EVAL_KATA_SEG_GAP")?.toFloat() ?: 0f

    /** Weight of the n-gram score (per 1000) against zenz's log-likelihood (nats). */
    var zenzWeight = 0.15f
    private val zenzCache = object : LinkedHashMap<String, List<Sentence>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Sentence>>?) = size > 24
    }
    /**
     * Every surface zenz scored for a reading (sentences and whole-reading words), best total first: the order
     * [candidates] gives the word buckets. Keyed like [zenzCache].
     */
    private val zenzAllOrder = object : LinkedHashMap<String, List<String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > 24
    }

    /** zenz judges slip repairs ([slipRepair]): the repair is scored with the reading as it was meant. */
    var zenzSlipFixes = (System.getenv("EVAL_ZENZ_SLIPS") ?: "1") == "1"
        // a verdict made with the switch the other way must not stand (it is not part of the key)
        set(v) { if (field != v) { field = v; synchronized(this) { zenzSlipCache.clear() } } }
    /** How much more natural (n-gram) a repair must read to be shown to zenz at all (looser than [slipPenalty]). */
    var zenzSlipGate = System.getenv("EVAL_ZENZ_SLIP_GATE")?.toInt() ?: 0
    /**
     * A repair is offered (second place) when its zenz total is at least this much below the best sentence's (nats),
     * and takes the first place when it is [zenzSlipFirst] below. Author's log, dev (12/04 / 12/07), with the narrow
     * repairs as the fallback: the conversion of a slipped reading is in the top two for 48.6 / 50.2% (forgotten mark),
     * 40.2 / 40.9% (neighbouring key), 60.7 / 61.6% (ま / わ ⇄ ゛), first for 14.5 / 15.7, 10.1 / 14.7, 33.3 / 33.4%;
     * a wrong repair is in the bar for 2.4 / 3.0% of correctly typed readings, first for 0.3 / 0.0%. Offered at 0
     * instead: about 5 pt more in the top two, but a wrong repair for about 7-8% (docs/HANDOFF.md 1.39).
     */
    var zenzSlipShow = System.getenv("EVAL_ZENZ_SLIP_SHOW")?.toFloat() ?: -1f
    var zenzSlipFirst = System.getenv("EVAL_ZENZ_SLIP_FIRST")?.toFloat() ?: 3f
    /**
     * How many repairs (distinct conversions, best n-gram first) zenz scores; it offers the one it finds most natural
     * (the n-gram's best is often not the one meant: ひほん → 資本 before 日本). 3 instead of 1, dev 12/04 / 12/07: in the
     * top two 48.4 / 50.2 → 51.9 / 51.7% (forgotten mark), 40.2 / 40.9 → 44.6 / 45.2% (neighbouring key), 60.7 / 61.6 →
     * 61.6 / 61.3% (ま / わ ⇄ ゛); a wrong repair for 2.4 / 3.0 → 2.7 / 3.0% of correctly typed readings. 4 with
     * [flickSlipPenalty] on: about 0.5 pt more of each kind in the top two, but zenz's ranking (which waits for the
     * repairs' verdict) takes 8-12% longer than with 1 (AJIMEE / casual), 3 only 2-3%.
     */
    var zenzSlipCandidates = System.getenv("EVAL_ZENZ_SLIP_K")?.toInt() ?: 3

    /**
     * What zenz made of the slip repairs of a reading: the one it liked best, [margin] = its total minus the best
     * sentence's, its n-gram [gain]; [tried] = every repair it scored, n-gram order.
     */
    private class ZenzSlip(
        val missed: Set<Int>, val repair: Sentence?, val margin: Float, val gain: Int = 0,
        val tried: List<TriedRepair> = emptyList(),
    )
    /** For evaluation: a repair zenz scored: its conversion, its margin over the best sentence, its n-gram gain, its reading. */
    data class TriedRepair(val surface: String, val margin: Float, val gain: Int, val reading: String)
    // larger than zenzCache, so a ranked reading never loses its repair verdict first
    private val zenzSlipCache = object : LinkedHashMap<String, ZenzSlip>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ZenzSlip>?) = size > 48
    }

    private fun checkVersion() {
        val v = history.version.toLong() * 1_000_003L + userDict.version
        if (v != cacheVersion) {
            cache.clear(); zenzCache.clear(); zenzAllOrder.clear(); zenzSlipCache.clear(); surplus.clear()
            // repairs are scored with the user's pairs too
            slipCache.clear(); slipListCache.clear()
            synchronized(phraseCache) { phraseCache.clear() }
            cacheVersion = v
        }
    }

    /** zenz results depend on the text before the composition (and the n-gram's [leftWord]), so it is part of the key. */
    private fun zkey(reading: String, context: String, left: Left? = leftOf(context)) =
        context.takeLast(40) + "\u0000" + reading + (left?.key ?: "")

    /** Whole-reading conversions, best first (zenz order when it has run for this reading in this context). */
    @Synchronized fun sentences(reading: String, context: String = ""): List<Sentence> {
        if (reading.isEmpty()) return emptyList()
        checkVersion()
        zenzCache[zkey(reading, context)]?.let { return it }
        return ngramSentences(reading, leftOf(context))
    }

    /** Has zenz already ranked this reading in this context (with the ゛ presses that did nothing as they are now)? */
    @Synchronized fun zenzRanked(reading: String, context: String): Boolean {
        checkVersion()
        val k = zkey(reading, context)
        return zenzCache.containsKey(k) && zenzSlipCache[k]?.missed == missedMaAt
    }

    /** The order zenz gave every surface it scored for [reading] (sentences and words); null before it ran. */
    @Synchronized private fun zenzWordOrder(reading: String, context: String): Map<String, Int>? {
        if (zenzAll <= 0) return null
        val o = zenzAllOrder[zkey(reading, context)] ?: return null
        val m = HashMap<String, Int>(o.size * 2 + 2)
        o.forEachIndexed { i, s -> m.putIfAbsent(s, i) }
        return m
    }

    /** zenz's verdict on the slip repairs of [reading] when it has ranked it as it is typed now, else null. */
    @Synchronized private fun zenzSlipVerdict(reading: String, context: String): ZenzSlip? {
        val k = zkey(reading, context)
        return zenzSlipCache[k]?.takeIf { it.missed == missedMaAt && zenzCache.containsKey(k) }
    }

    /**
     * For evaluation: zenz's verdict on [reading]'s best slip repair: its surface, its margin over the best sentence
     * (zenz), and its n-gram gain ([SlipRepair.gain]).
     */
    fun zenzSlipOf(reading: String, context: String): Triple<String, Float, Int>? =
        zenzSlipVerdict(reading, context)?.let { v -> v.repair?.let { Triple(it.surface, v.margin, v.gain) } }

    /** For evaluation: every repair zenz scored for [reading], n-gram order. */
    fun zenzSlipTried(reading: String, context: String): List<TriedRepair> =
        zenzSlipVerdict(reading, context)?.tried ?: emptyList()

    /**
     * The best [zenzSlipCandidates] slip repairs, each scored by zenz with the reading as it was meant (plus the n-gram
     * score of its own reading, as the typed reading's sentences are scored); the one zenz finds most natural, against
     * the best of [ranked]. Null if there is none.
     */
    /** [zenzSlip]'s answer when zenz stopped scoring (cancelled): not a verdict. */
    private val slipCancelled = ZenzSlip(emptySet(), null, Float.NaN)

    private fun zenzSlip(z: Zenz, reading: String, context: String, ranked: List<Sentence>, missed: Set<Int>): ZenzSlip? {
        if (ranked.isEmpty()) return null
        val fixes = slipRepairs(reading, zenzSlipGate, missed, zenzSlipCandidates)
            .filter { f -> ranked.none { it.surface == f.sentence.surface } }
        if (fixes.isEmpty()) return null
        val lead = ranked.first().zenz
        val totals = HashMap<SlipRepair, Float>(fixes.size * 2)
        // repairs of the same meant reading share one prompt
        for ((meant, group) in fixes.groupBy { it.reading }) {
            val nll = z.score(meant, context, group.map { it.sentence.surface }) ?: return slipCancelled
            for (i in group.indices) totals[group[i]] = group[i].sentence.score * zenzWeight / 1000f + nll[i]
        }
        val pick = fixes.minBy { totals.getValue(it) }
        val total = totals.getValue(pick)
        return ZenzSlip(
            missed, Sentence(pick.sentence.segments, pick.sentence.score, total), total - lead, pick.gain,
            fixes.map { TriedRepair(it.sentence.surface, totals.getValue(it) - lead, it.gain, it.reading) },
        )
    }

    /**
     * Whole-reading words the n-gram N-best does not hold (so zenz has not scored them yet), in the order
     * [candidates] would list them: the katakana reading (its own bucket), dictionary words, English, symbols
     * and single kanji.
     */
    private fun zenzWordsOf(reading: String, base: List<Sentence>, room: Int): List<Sentence> {
        if (room <= 0 || zenzAllWords <= 0) return emptyList()
        val take = minOf(room, zenzAllWords)
        val have = HashSet<String>(base.size * 2 + 8)
        for (s in base) have.add(s.surface)
        val out = ArrayList<Sentence>(take)
        fun add(w: String) {
            if (out.size >= take || w.isEmpty() || w == reading || !have.add(w)) return
            // 1: zenz alone decides the order of these words; 2: their own n-gram cost counts too, as for sentences;
            // 3: the best sentence's cost stands in for the word's (unbiased: only a better zenz NLL puts it ahead)
            val cost = when {
                zenzAll >= 3 -> base.first().score
                zenzAll == 2 -> {
                    val u = lm?.unigramCost(w, reading) ?: -1
                    if (u < 0) Int.MAX_VALUE / 8 else u
                }
                else -> 0
            }
            out.add(Sentence(listOf(reading.length to w), cost))
        }
        if (zenzAllKata) add(Kana.toKatakana(reading))
        for (w in words(reading)) add(w)
        for (w in english[reading].orEmpty()) add(w)
        for (w in symbols[reading].orEmpty()) add(w)
        for (w in kanjiOf(reading)) add(w)
        return out
    }

    /**
     * Re-ranks the sentence candidates of [reading] with zenz (slow: call off the typing thread).
     * Returns true if the best sentence changed.
     */
    fun zenzRerank(reading: String, context: String): Boolean {
        val z = zenz ?: return false
        val missed = missedMaAt
        val left: Left?
        val base: List<Sentence>
        val version: Long
        synchronized(this) { checkVersion(); left = leftOf(context); base = ngramSentences(reading, left); version = cacheVersion }
        if (base.size < 2) return false
        val wordSents = if (zenzAll > 0) synchronized(this) {
            zenzWordsOf(reading, base, ZENZ_MAX_CANDIDATES - base.size)
        } else emptyList()
        /** the sentences (first) and the words zenz has not scored (last), without a surface twice */
        fun withWords(sents: List<Sentence>): Pair<List<Sentence>, Int> {
            if (wordSents.isEmpty()) return sents to sents.size
            val have = HashSet<String>(sents.size * 2 + 8)
            for (s in sents) have.add(s.surface)
            return (sents + wordSents.filter { have.add(it.surface) }) to sents.size
        }
        val all: List<Sentence>
        val sentN: Int
        val nll: FloatArray
        if (zenzGenerate && reading.length >= 2) {
            // Score base + base's reconversions AND walk zenz's greedy path in ONE batch pass.
            // When zenz's greedy output is already in base (or plain kana, ~70-80% of conversions),
            // this eliminates the separate autoregressive generate() call completely.
            val baseRoom = minOf(reconvertZenz, ZENZ_MAX_CANDIDATES - base.size - wordSents.size)
            val baseExtra = if (baseRoom <= 0) emptyList() else synchronized(this) {
                reconversions(reading, listOf(base.first()), left).filter { v -> base.none { it.surface == v.surface } }.take(baseRoom)
            }
            val initial = withWords(base + baseExtra)
            val sg = z.scoreAndGenerate(reading, context, initial.first.map { it.surface }) ?: return false
            val gen = sg.generated
                ?.takeIf { g -> g != reading && g != Kana.toKatakana(reading) && base.none { it.surface == g } }
                ?.let { g -> align(reading, g) }
            if (gen == null) {
                all = initial.first
                sentN = initial.second
                nll = sg.nlls
            } else {
                // optionally zenz's own greedy output joins the candidates (it can be outside the N-best);
                // it has no n-gram score, so it gets the worst one plus a penalty
                val genSentence = Sentence(gen, base.last().score + zenzGenPenalty)
                val scored = base + genSentence
                val room = minOf(reconvertZenz, ZENZ_MAX_CANDIDATES - scored.size - wordSents.size)
                val extra = if (room <= 0) emptyList() else synchronized(this) {
                    reconversions(reading, listOf(base.first(), genSentence), left).filter { v -> scored.none { it.surface == v.surface } }.take(room)
                }
                val joined = withWords(scored + extra)
                all = joined.first
                sentN = joined.second
                // Reuse already-computed NLLs from `initial` (and greedy genNll when available);
                // prompt KV stays hot in seq 0 for any remaining newly added reconversions
                val knownNll = HashMap<String, Float>(initial.first.size * 2 + 2)
                for (i in initial.first.indices) knownNll[initial.first[i].surface] = sg.nlls[i]
                if (!sg.genNll.isNaN()) knownNll.putIfAbsent(genSentence.surface, sg.genNll)
                val missingIdx = ArrayList<Int>(4)
                val missingSurfaces = ArrayList<String>(4)
                nll = FloatArray(all.size)
                for (i in all.indices) {
                    val cached = knownNll[all[i].surface]
                    if (cached != null) nll[i] = cached
                    else { missingIdx.add(i); missingSurfaces.add(all[i].surface) }
                }
                if (missingSurfaces.isNotEmpty()) {
                    val extraNll = z.score(reading, context, missingSurfaces) ?: return false
                    for (k in missingIdx.indices) nll[missingIdx[k]] = extraNll[k]
                }
            }
        } else {
            val room = minOf(reconvertZenz, ZENZ_MAX_CANDIDATES - base.size - wordSents.size)
            val extra = if (room <= 0) emptyList() else synchronized(this) {
                reconversions(reading, listOf(base.first()), left).filter { v -> base.none { it.surface == v.surface } }.take(room)
            }
            val joined = withWords(base + extra)
            all = joined.first
            sentN = joined.second
            nll = z.score(reading, context, all.map { it.surface }) ?: return false
        }
        val total = FloatArray(all.size) { all[it].score * zenzWeight / 1000f + nll[it] }
        val order = all.indices.sortedBy { total[it] }
        // words only change the order inside their own buckets ([candidates]) unless zenzAllRank puts them among
        // the sentences: a word zenz finds better than every sentence should be able to take the first place
        val sentenceOrder = if (zenzAllRank > 0) order else order.filter { it < sentN }
        val ranked = sentenceOrder.map { Sentence(all[it].segments, all[it].score, total[it]) }
        val slip = if (slipFixes && zenzSlipFixes) zenzSlip(z, reading, context, ranked, missed) else null
        // slip repairs are judged against the best sentence before the katakana may go ahead of it
        val shown = kataFirst(z, reading, context, ranked)
        synchronized(this) {
            if (version != cacheVersion) return false
            val k = zkey(reading, context, left)
            zenzCache[k] = shown
            zenzAllOrder[k] = order.map { all[it].surface }
            // scoring the repairs was cut short (zenz cancelled): no verdict, so the reading is ranked again
            if (slip === slipCancelled) zenzSlipCache.remove(k) else zenzSlipCache[k] = slip ?: ZenzSlip(missed, null, Float.NaN)
        }
        return shown.first().surface != base.first().surface
    }

    /** [ranked] with the reading in katakana first, when [zenzKataFirst] lets it ahead of a broken-looking best. */
    private fun kataFirst(z: Zenz, reading: String, context: String, ranked: List<Sentence>): List<Sentence> {
        if (!zenzKataFirst || ranked.isEmpty()) return ranked
        val best = ranked.first().surface
        val gate = when (zenzKataShape) {
            2 -> best.any { isHan(it) }
            3 -> true
            else -> looksBroken(best)
        }
        if (!gate) return kataSegment(z, reading, context, ranked)
        val kata = Kana.toKatakana(reading)
        if (kata == reading || ranked.any { it.surface == kata }) return kataSegment(z, reading, context, ranked)
        val nll = z.score(reading, context, listOf(kata))?.firstOrNull() ?: return ranked
        val cost = if (zenzKataCost > 0) ranked.first().score else 0
        val total = cost * zenzWeight / 1000f + nll
        if (!(total < ranked.first().zenz - zenzKataGap)) return kataSegment(z, reading, context, ranked)
        return listOf(Sentence(listOf(reading.length to kata), cost, total)) + ranked
    }

    /** [zenzKataSeg]: the best sentence with a kanji segment written in katakana first, when zenz scores it better. */
    private fun kataSegment(z: Zenz, reading: String, context: String, ranked: List<Sentence>): List<Sentence> {
        if (zenzKataSeg <= 0 || ranked.isEmpty()) return ranked
        val best = ranked.first()
        val tries = ArrayList<Sentence>(2)
        var off = 0
        for ((i, seg) in best.segments.withIndex()) {
            val (len, surf) = seg
            if (off + len > reading.length) break
            val r = reading.substring(off, off + len)
            off += len
            if (len < 2 || !surf.any { isHan(it) } || !r.all { it in 'ぁ'..'ゖ' || it == 'ー' }) continue
            val segs = best.segments.toMutableList()
            segs[i] = len to Kana.toKatakana(r)
            val s = Sentence(segs, best.score)
            if (ranked.none { it.surface == s.surface }) tries.add(s)
            if (tries.size >= (if (zenzKataSeg >= 2) 2 else 1)) break
        }
        if (tries.isEmpty()) return ranked
        val nll = z.score(reading, context, tries.map { it.surface }) ?: return ranked
        val i = nll.indices.minByOrNull { nll[it] } ?: return ranked
        val cost = if (zenzKataCost > 0) best.score else 0
        val total = cost * zenzWeight / 1000f + nll[i]
        if (!(total < best.zenz - zenzKataSegGap)) return ranked
        return listOf(Sentence(tries[i].segments, cost, total)) + ranked
    }

    private fun isHan(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    /** [ascii] matches [surface] at [j], accepting half- or full-width ASCII, optionally ignoring ASCII case. */
    private fun matchesAsciiOrFw(surface: String, j: Int, ascii: String, ignoreCase: Boolean): Boolean {
        val al = ascii.length
        if (al == 0 || j + al > surface.length) return false
        for (k in 0 until al) {
            var a = ascii[k]
            var b = surface[j + k]
            if (b in '\uFF01'..'\uFF5E') b = (b.code - 0xFEE0).toChar()
            if (ignoreCase) {
                if (a in 'A'..'Z') a = (a.code + 32).toChar()
                if (b in 'A'..'Z') b = (b.code + 32).toChar()
            }
            if (a != b) return false
        }
        return true
    }

    /**
     * Splits [surface] into words that each spell a piece of [reading] (dictionary or user words, the kana
     * themselves in hiragana or katakana, English words, symbols, or the same character); null if it cannot.
     */
    fun align(reading: String, surface: String): List<Pair<Int, String>>? {
        val n = reading.length; val m = surface.length
        // back[i][j]: how (i, j) was reached; -1 = not reachable
        val prevI = Array(n + 1) { IntArray(m + 1) { -1 } }
        val prevJ = Array(n + 1) { IntArray(m + 1) { -1 } }
        val seen = Array(n + 1) { BooleanArray(m + 1) }
        seen[0][0] = true
        val jsBuf = IntArray(m + 1)
        val dictExact = IntArray(33)
        val subs = arrayOfNulls<String>(33)
        val userEmpty = userDict.isEmpty()
        val hasSingleKanji = singleKanji.isNotEmpty()
        val hasEn = english.isNotEmpty()
        val hasSym = symbols.isNotEmpty()
        for (i in 0 until n) {
            var jsLen = 0
            val seenI = seen[i]
            for (jj in 0..m) if (seenI[jj]) jsBuf[jsLen++] = jj
            if (jsLen == 0) continue
            val maxLen = minOf(n - i, 32)
            // Precompute dictionary exact reading indices via prefix narrowing
            val ch0 = reading[i]
            var pr = dict.prefixStart(ch0)
            var dictMax = 0
            for (len in 1..maxLen) {
                if (len == 1) {
                    if (Dictionary.isEmptyRange(pr)) { dictExact[1] = -1; break }
                    dictExact[1] = dict.exactAt(pr, 1)
                    dictMax = 1
                } else {
                    pr = dict.prefixStep(pr, len - 1, reading[i + len - 1], ch0)
                    if (Dictionary.isEmptyRange(pr)) break
                    dictExact[len] = dict.exactAt(pr, len)
                    dictMax = len
                }
            }
            for (len in dictMax + 1..maxLen) dictExact[len] = -1
            for (len in 1..maxLen) subs[len] = null
            fun sub(len: Int): String = subs[len] ?: reading.substring(i, i + len).also { subs[len] = it }
            val jaAt = if (ch0 in 'ぁ'..'ゖ') JaNumbers.at(reading, i) else emptyList()

            for (ji in 0 until jsLen) {
                val j = jsBuf[ji]
                fun mark(i2: Int, j2: Int) {
                    if (!seen[i2][j2]) { seen[i2][j2] = true; prevI[i2][j2] = i; prevJ[i2][j2] = j }
                }
                for ((l, num) in jaAt) {
                    if (surface.startsWith(num, j) || matchesAsciiOrFw(surface, j, num, ignoreCase = false))
                        mark(i + l, j + num.length)
                }
                if (j < m && surface[j] == ch0) mark(i + 1, j + 1)
                for (len in 1..maxLen) {
                    val i2 = i + len
                    if (j + len <= m) {
                        var hOk = true
                        for (k in 0 until len) if (surface[j + k] != reading[i + k]) { hOk = false; break }
                        if (hOk) mark(i2, j + len)
                        var kOk = true
                        for (k in 0 until len) {
                            val rc = reading[i + k]
                            val kc = if (rc in 'ぁ'..'ゖ') rc + 0x60 else rc
                            if (surface[j + k] != kc) { kOk = false; break }
                        }
                        if (kOk) mark(i2, j + len)
                    }
                    val rIdx = dictExact[len]
                    if (rIdx >= 0) {
                        val s0 = dict.entryStart(rIdx)
                        val s1 = dict.entryEnd(rIdx)
                        for (e in s0 until s1) {
                            val sl = dict.surfaceMatchLen(e, surface, j)
                            if (sl > 0) mark(i2, j + sl)
                        }
                    }
                    val r = sub(len)
                    if (!userEmpty) for (w in userDict.lookup(r)) {
                        val ws = w.surface
                        if (ws.isNotEmpty() && surface.startsWith(ws, j)) mark(i2, j + ws.length)
                    }
                    if (hasEn) english[r]?.let { list ->
                        for (w in list) if (w.isNotEmpty() && matchesAsciiOrFw(surface, j, w, ignoreCase = true)) mark(i2, j + w.length)
                    }
                    if (len <= 5) LetterSpell.lookup(r)?.let { ls ->
                        if (matchesAsciiOrFw(surface, j, ls, ignoreCase = true)) mark(i2, j + ls.length)
                    }
                    if (hasSym) symbols[r]?.let { list ->
                        for (w in list) if (w.isNotEmpty() && surface.startsWith(w, j)) mark(i2, j + w.length)
                    }
                    JaNumbers.small[r]?.let { num ->
                        val nl = num.length
                        if (nl > 0 && j + nl <= m) {
                            if (surface.startsWith(num, j)) mark(i2, j + nl)
                            var fwOk = true
                            for (k in 0 until nl) {
                                val c = num[k]
                                val fc = if (c in '0'..'9') c + 0xFEE0 else c
                                if (surface[j + k] != fc) { fwOk = false; break }
                            }
                            if (fwOk) mark(i2, j + nl)
                        }
                    }
                    JaNumbers.man[r]?.let { hi ->
                        val d = (hi * 10000).toString()
                        if (matchesAsciiOrFw(surface, j, d, ignoreCase = false)) mark(i2, j + d.length)
                        val hiStr = hi.toString()
                        if (matchesAsciiOrFw(surface, j, hiStr, ignoreCase = false) &&
                            j + hiStr.length < m && surface[j + hiStr.length] == '万'
                        ) mark(i2, j + hiStr.length + 1)
                    }
                    JaNumbers.words[r]?.let { w ->
                        if (w.isNotEmpty() && surface.startsWith(w, j)) mark(i2, j + w.length)
                    }
                    // single kanji by their readings: a new word zenz knows but the dictionary lacks (院進, 鬼滅)
                    // is still checked character by character
                    if (len <= 4 && hasSingleKanji && j < m) {
                        val sk = singleKanji[r]
                        if (sk != null) {
                            val cp = surface.codePointAt(j)
                            val cpLen = Character.charCount(cp)
                            var pos = 0
                            while (pos < sk.length) {
                                val scp = sk.codePointAt(pos)
                                val scLen = Character.charCount(scp)
                                if (scp == cp) { mark(i2, j + cpLen); break }
                                pos += scLen
                            }
                        }
                    }
                }
            }
        }
        if (!seen[n][m]) return null
        val segs = ArrayList<Pair<Int, String>>()
        var i = n; var j = m
        while (i > 0) { val pi = prevI[i][j]; val pj = prevJ[i][j]; segs.add((i - pi) to surface.substring(pj, j)); i = pi; j = pj }
        segs.reverse()
        // runs of single kanji become one word (院|進 -> 院進), so learning keeps the compound
        fun single(w: String) = w.codePointCount(0, w.length) == 1 && Character.isIdeographic(w.codePointAt(0))
        val merged = ArrayList<Pair<Int, String>>(); var lastSingleRun = false
        for (sg in segs) {
            if (single(sg.second) && lastSingleRun) {
                val last = merged.removeAt(merged.size - 1)
                merged.add((last.first + sg.first) to (last.second + sg.second))
            } else { merged.add(sg); lastSingleRun = single(sg.second) }
        }
        return merged
    }

    /** The key of [reading]'s n-gram sentences (and their [surplus]) after [left]. */
    private fun nkey(reading: String, left: Left?) = if (left == null) reading else reading + left.key

    private fun ngramSentences(reading: String, left: Left? = null): List<Sentence> {
        val key = nkey(reading, left)
        cache[key]?.let { return it }
        val lat = build(reading)
        val result = if (lm == null) {
            listOf(Sentence(toSegments(viterbi(lat)), 0))
        } else {
            // a wider A* search, narrowed by the trigram LM to what zenz gets to score
            val all = nBest(lat, nbestSearch)
                .map { (nodes, cost) -> Sentence(toSegments(nodes), cost + lmScore(nodes, reading, left)) }
                .sortedBy { it.score }
            surplus[key] = all.drop(nbestKeep)
            all.take(nbestKeep)
        }.ifEmpty { listOf(Sentence(listOf(reading.length to reading), 0)) }
        val withDigits = if (numbers) withDigitVariants(result, reading) else result
        cache[key] = withDigits
        return withDigits
    }

    /**
     * Re-conversion (Gboard-style): each of [sens] with one word, or two neighbouring words taken together, swapped
     * for another word of the same piece of the reading (先生の講演 → 先生の公演, 小|銭入れ → 小銭入れ). The words
     * come from the dictionary and the user's own words, the user's picks first; only words the language model has
     * seen or the user has written (to the LM every unseen word costs the same, which makes rare entries look as
     * good as common ones). Scored as the sentence it came from plus the LM's change, minus the user's liking of the
     * new word; best first. Pieces of one kana (particles) are left alone.
     */
    var reconvertFrom = 2
    var reconvertPerWord = 4
    var reconvertTake = 4
    /** How many re-conversions zenz scores along with the N-best (at most [ZENZ_MAX_CANDIDATES] in all). */
    var reconvertZenz = 4

    private fun reconversions(reading: String, sens: List<Sentence>, left: Left? = null): List<Sentence> {
        val m = lm ?: return emptyList()
        val res = ArrayList<Sentence>()
        for (sen in sens) {
            val segs = sen.segments
            if (segs.size < 2) continue
            val offs = IntArray(segs.size + 1)
            for (i in segs.indices) offs[i + 1] = offs[i] + segs[i].first
            if (offs[segs.size] != reading.length) continue
            val base = lmScoreOf(segs, reading, left)
            for (k in segs.indices) for (span in 1..2) {
                if (k + span > segs.size) break
                val start = offs[k]; val end = offs[k + span]
                if (end - start < 2) continue
                val r = reading.substring(start, end)
                val cur = if (span == 1) segs[k].second else segs[k].second + segs[k + 1].second
                for (w in words(r, reconvertPerWord + 1)) {
                    if (w == cur) continue
                    if (!(m.knows(w, r) || history.count(r, w) > 0 || userDict.lookup(r).any { it.surface == w })) continue
                    val v = ArrayList<Pair<Int, String>>(segs.size - span + 1)
                    for (t in 0 until k) v.add(segs[t])
                    v.add(r.length to w)
                    for (t in k + span until segs.size) v.add(segs[t])
                    res.add(Sentence(v, sen.score + lmScoreOf(v, reading, left) - base - boost(r, w)))
                }
            }
        }
        return res.sortedBy { it.score }.distinctBy { it.surface }
    }

    /** 一時 / 三桁 / 十八 → 1時 / 3桁 / 18: each sentence with kanji numbers gets a digit twin (just behind it). */
    private fun withDigitVariants(list: List<Sentence>, reading: String): List<Sentence> {
        var out: ArrayList<Sentence>? = null
        val seen = HashSet<String>()
        list.forEach { seen.add(it.surface) }
        for ((idx, sen) in list.withIndex()) {
            if (idx >= 6) break
            val v = digitVariant(sen, reading) ?: continue
            if (!seen.add(v.surface)) continue
            if (out == null) out = ArrayList(list)
            out.add(v)
        }
        return out?.sortedBy { it.score } ?: list
    }

    private fun isCounter(reading: String, surface: String): Boolean {
        val range = dict.range(reading, 0, reading.length) ?: return false
        return range.any { dict.lid(it) in COUNTER_IDS && dict.surface(it) == surface }
    }

    private fun digitVariant(sen: Sentence, reading: String): Sentence? {
        val segs = sen.segments
        var off = 0; var changed = false
        val out = ArrayList<Pair<Int, String>>(segs.size)
        for ((k, seg) in segs.withIndex()) {
            val (len, w) = seg
            if (off + len > reading.length) return null
            val r = reading.substring(off, off + len); off += len
            val run = w.takeWhile { it in KANJI_DIGITS }
            val value = if (run.isEmpty()) null else kanjiValue(run)
            if (value == null) { out.add(seg); continue }
            // the reading must start with that number read out (いち / いっ … for 1)
            val numLen = (r.length downTo 1).firstOrNull { JaNumbers.small[r.substring(0, it)] == value.toString() }
            if (numLen == null) { out.add(seg); continue }
            val rest = w.substring(run.length); val restR = r.substring(numLen)
            val ok = if (rest.isEmpty()) restR.isEmpty() && (k == segs.size - 1 || segs[k + 1].let { (nl, nw) -> isCounter(reading.substring(off, off + nl), nw) } || segs[k + 1].second.all { it in 'ぁ'..'ゖ' })
                else isCounter(restR, rest)
            if (!ok) { out.add(seg); continue }
            out.add(len to value.toString() + rest); changed = true
        }
        return if (changed) Sentence(out, sen.score + DIGIT_VARIANT_COST) else null
    }

    /** 一 .. 九千九百九十九 (and 〇 / 零) → value; null for anything else. */
    private fun kanjiValue(s: String): Int? {
        if (s == "〇" || s == "零") return 0
        var total = 0; var cur = -1
        for (c in s) {
            val d = KANJI_DIGITS.indexOf(c)
            when {
                d in 1..9 -> { if (cur != -1) return null; cur = d }
                c == '十' || c == '百' || c == '千' -> {
                    val unit = when (c) { '十' -> 10; '百' -> 100; else -> 1000 }
                    if (total % (unit * 10) != 0 && total != 0 && total < unit * 10) return null
                    total += (if (cur == -1) 1 else cur) * unit; cur = -1
                }
                else -> return null
            }
        }
        return total + (if (cur == -1) 0 else cur)
    }

    // ---- slips onto a key next to the one aimed at. On the 12-key pad ま sits right above the ゛゜小 key and
    // わ right of it, so a ゛ can come out as ま / わ and the other way round; any kana can land on a neighbour ----

    /** Positions in the reading where the ゛ key was pressed and did nothing (a ま / わ that hit ゛), from the IME. */
    @Volatile var missedMaAt: Set<Int> = emptySet()
    /** How much more natural (lattice + LM cost) the repaired reading must be before it is offered. */
    // synthetic slips from the author's log (11/23-28): 79.8% repaired into the top two, and a repair shown
    // in the top three for 0.2% of correctly typed readings; one / ksr unchanged
    var slipPenalty = 2000
    /** ゛ ⇄ わ slips as well as ゛ ⇄ ま (わ sits right of the ゛゜小 key). */
    var waSlipFixes = (System.getenv("EVAL_WA_SLIPS") ?: "1") == "1"

    /**
     * Readings one ま / わ ⇄ ゛ slip away from [reading]: X + ま where ゛ was meant (ありかまとう → ありがとう),
     * a ゛ / ゜ / 小 where ま was meant (いぎす → いきます), and a ま dropped where ゛ did nothing; the same with わ
     * (がいい → かわいい; only when [wide]).
     */
    fun slipReadings(reading: String, missed: Set<Int> = missedMaAt, wide: Boolean = true): List<String> {
        val out = LinkedHashSet<String>()
        val waToo = wide && waSlipFixes
        val ms = if (waToo) "まわ" else "ま"
        // where ゛ was pressed and did nothing is the best evidence: first, so the cap below never drops it
        for (m in ms) for (p in missed) if (p in 0..reading.length) out.add(reading.substring(0, p) + m + reading.substring(p))
        for (m in ms) {
            for (i in 0 until reading.length - 1) if (reading[i + 1] == m) {
                for (f in Kana.lastKanaForms(reading.substring(i, i + 1)).drop(1)) out.add(reading.substring(0, i) + f + reading.substring(i + 2))
            }
            for (i in reading.indices) {
                val b = Kana.baseForm(reading[i]) ?: continue
                out.add(reading.substring(0, i) + b + m + reading.substring(i + 1))
            }
        }
        out.remove(reading)
        return out.take(if (waToo) 12 else 8)
    }

    private val slipCache = object : LinkedHashMap<String, SlipRepair?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SlipRepair?>?) = size > 32
    }

    private fun bestNgramSentence(reading: String, maxF: Int = Int.MAX_VALUE): Sentence? {
        cache[reading]?.firstOrNull()?.let { return it }
        val lat = build(reading)
        val paths = nBest(lat, nbestSearch, maxF)
        var bestNodes: List<Node>? = null
        var bestScore = Int.MAX_VALUE
        for (i in 0 until paths.size) {
            val (nodes, cost) = paths[i]
            val sc = cost + lmScore(nodes, reading)
            if (sc < bestScore) { bestScore = sc; bestNodes = nodes }
        }
        return bestNodes?.let { Sentence(toSegments(it), bestScore) }
    }

    /**
     * A repair of a slip: the best conversion, the reading as it was meant (what zenz is shown), and how much more
     * natural (lattice + LM cost) it reads than the best conversion of what was typed.
     */
    class SlipRepair(val sentence: Sentence, val reading: String, val gain: Int = 0)

    /** The repaired reading's best conversion when it reads far more naturally than what was typed, else null. */
    fun slipFix(reading: String, wide: Boolean = true): Sentence? = slipRepair(reading, wide = wide)?.sentence

    /**
     * Without zenz's verdict only the narrow repairs (a forgotten ゛ / ゜ / 小, ま ⇄ ゛) are offered: from the n-gram
     * score alone the wide ones (a neighbouring key, わ ⇄ ゛) put a wrong repair in the bar far too often (12/04 dev:
     * noise 1.5 → 9.5%). With zenz loaded, its verdict replaces this as soon as it has ranked the reading.
     */
    var ngramWideSlips = (System.getenv("EVAL_NGRAM_WIDE") ?: "0") == "1"

    /**
     * The best repair of one slip in [reading] when it reads at least [gate] more naturally (lattice + LM cost)
     * than what was typed, else null. [missed]: where ゛ did nothing. [wide]: also a neighbouring key's kana, わ ⇄ ゛
     * (else only a forgotten ゛ / ゜ / 小 and ま ⇄ ゛).
     */
    fun slipRepair(reading: String, gate: Int = slipPenalty, missed: Set<Int> = missedMaAt, wide: Boolean = true): SlipRepair? {
        if (reading.length < 3) return null
        // the knobs are part of the key: switching a kind of slip on or off must not reuse what it found
        val key = reading + "\u0001" + gate + "\u0001" + (if (forgotMarkFixes) forgotPenalty else -1) + "," +
            (if (keySlipFixes) keySlipPenalty else -1) + "," + diagSlipPenalty + "," + flickSlipPenalty + "," + waSlipFixes + "," + bracketSlipFixes + "," + wide +
            (if (missed.isEmpty()) "" else "\u0000" + missed.joinToString(","))
        synchronized(this) { checkVersion(); if (slipCache.containsKey(key)) return slipCache[key] }
        val alts = slipReadings(reading, missed, wide)
        val res = if (lm == null) null else synchronized(this) {
            val orig = ngramSentences(reading).first()
            val canClamp = !history.hasPairs() && lmWeight >= 0f
            var bestAlt: SlipRepair? = null
            var bestLimit = orig.score - gate
            for (i in 0 until alts.size) {
                val maxF = if (canClamp) bestLimit - 1 else Int.MAX_VALUE
                val cand = bestNgramSentence(alts[i], maxF) ?: continue
                if (cand.surface != orig.surface && cand.score < bestLimit) {
                    bestAlt = SlipRepair(cand, alts[i], orig.score - cand.score)
                    bestLimit = cand.score
                }
            }
            if (forgotMarkFixes || (wide && (keySlipFixes || diagSlipPenalty >= 0 || flickSlipPenalty >= 0))) {
                val maxF = if (canClamp) bestLimit - 1 else Int.MAX_VALUE
                val cand = oneSlipFix(reading, orig.surface, maxF, wide)
                if (cand != null && cand.sentence.score < bestLimit) {
                    bestAlt = SlipRepair(cand.sentence, cand.reading, orig.score - cand.sentence.score)
                }
            }
            bestAlt
        }
        synchronized(this) { slipCache[key] = res }
        return res
    }

    private val slipListCache = object : LinkedHashMap<String, List<SlipRepair>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SlipRepair>>?) = size > 32
    }

    /**
     * Up to [k] repairs of one slip in [reading] (all kinds; distinct conversions, best first) that read at least
     * [gate] more naturally (lattice + LM cost) than what was typed: what zenz chooses from.
     */
    fun slipRepairs(reading: String, gate: Int, missed: Set<Int>, k: Int): List<SlipRepair> {
        if (reading.length < 3 || lm == null || k < 1) return emptyList()
        val key = reading + "\u0001" + gate + "\u0001" + k + "\u0001" + (if (forgotMarkFixes) forgotPenalty else -1) + "," +
            (if (keySlipFixes) keySlipPenalty else -1) + "," + diagSlipPenalty + "," + flickSlipPenalty + "," + waSlipFixes + "," + bracketSlipFixes +
            (if (missed.isEmpty()) "" else "\u0000" + missed.joinToString(","))
        synchronized(this) { checkVersion(); slipListCache[key]?.let { return it } }
        val alts = slipReadings(reading, missed)
        val res = synchronized(this) {
            val orig = ngramSentences(reading).first()
            val limit = orig.score - gate
            val maxF = if (!history.hasPairs() && lmWeight >= 0f) limit - 1 else Int.MAX_VALUE
            val out = ArrayList<SlipRepair>()
            for (alt in alts) {
                val cand = bestNgramSentence(alt, maxF) ?: continue
                if (cand.surface != orig.surface && cand.score < limit) out.add(SlipRepair(cand, alt, orig.score - cand.score))
            }
            if (forgotMarkFixes || keySlipFixes || diagSlipPenalty >= 0 || flickSlipPenalty >= 0) {
                for (c in oneSlipFixes(reading, orig.surface, maxF, true, k)) {
                    if (c.sentence.score < limit) out.add(SlipRepair(c.sentence, c.reading, orig.score - c.sentence.score))
                }
            }
            out.sortedBy { it.sentence.score }.distinctBy { it.sentence.surface }.take(k)
        }
        synchronized(this) { slipListCache[key] = res }
        return res
    }

    /** Repairs ゛ / ゜ / 小 the user forgot anywhere in the reading (ひきたせたら → 引き出せたら, いかりて → 怒りで). */
    var forgotMarkFixes = true
    /** What each word with a mark put back costs on top of its dictionary cost. */
    var forgotPenalty = 300
    /** Repairs a kana that landed on the key above / below / left / right with the flick meant ([KeySlips]: ひほん → 日本). */
    var keySlipFixes = (System.getenv("EVAL_KEY_SLIPS") ?: "1") == "1"
    /** What each word with a neighbouring key's kana put back costs on top of its dictionary cost. */
    var keySlipPenalty = System.getenv("EVAL_KEY_SLIP_PENALTY")?.toInt() ?: 1000
    /** The same for the kana of a diagonal key (negative: not tried; 8 of the 96 one-kana slips of the 12/07 log). */
    var diagSlipPenalty = System.getenv("EVAL_DIAG_SLIP_PENALTY")?.toInt() ?: -1
    /**
     * The same for another flick of the same key (きょう for きょお; negative: not tried; 23 of the 96 one-kana slips of
     * the 12/07 log, after 47 on a neighbouring key). Only zenz's verdict offers these ([ngramWideSlips]). At 2000 (4
     * repairs) instead of off (zenz, dev 12/04 / 12/07): such slips in the top two 0 → 37.1 / 38.3%; forgotten mark
     * 51.9 / 51.7 → 51.9 / 50.7, neighbouring key 44.6 / 45.2 → 43.6 / 43.1, ま / わ ⇄ ゛ 61.6 / 61.3 → 61.4 / 61.3%;
     * a wrong repair in the bar for 2.7 / 3.0 → 3.2 / 3.3% of correctly typed readings (first 0.3 / 0.0%, the same).
     * At 1000 the other kinds lose more to its repairs (forgotten mark 49.3 / 49.9, neighbouring key 42.1 / 41.1%).
     */
    var flickSlipPenalty = System.getenv("EVAL_FLICK_SLIP_PENALTY")?.toInt() ?: 2000
    /** A 「」 typed for a kana of a key next to や's, or for や / ゆ / よ, is repaired too (だ」が → 誰が). */
    var bracketSlipFixes = (System.getenv("EVAL_BRACKET_SLIPS") ?: "1") == "1"

    /** What [c] may have been meant as (one slip), and what each costs; null if nothing. */
    private fun slipForms(c: Char, wide: Boolean): Pair<String, IntArray>? {
        var forms: StringBuilder? = null
        var costs: IntArray? = null
        var size = 0
        fun add(cands: String?, pen: Int) {
            if (cands == null || pen < 0) return
            for (f in cands) {
                if (f == c || KeySlips.isBracket(f)) continue
                val sb = forms ?: StringBuilder().also { forms = it; costs = IntArray(12) }
                if (sb.indexOf(f.toString()) >= 0) continue
                if (size == costs!!.size) costs = costs!!.copyOf(size * 2)
                sb.append(f); costs!![size++] = pen
            }
        }
        if (forgotMarkFixes) add(Kana.markedForms(c), forgotPenalty)
        if (KeySlips.isBracket(c) && !bracketSlipFixes) return null
        if (wide) {
            if (keySlipFixes) add(KeySlips.neighbours(c), keySlipPenalty)
            add(KeySlips.diagonals(c), diagSlipPenalty)
            add(KeySlips.sameKey(c), flickSlipPenalty)
        }
        val sb = forms ?: return null
        return sb.toString() to costs!!.copyOf(size)
    }

    /**
     * Exact 2-state `(node, fixed in {0, 1})` forward DP + backward A* returning up to [k] distinct-surface
     * paths (excluding [origSurface]) that contain exactly ONE slip replacement node.
     */
    private fun nBestOneFix(
        lat: Lattice,
        k: Int,
        origSurface: String,
        maxF: Int = Int.MAX_VALUE,
    ): List<Pair<List<Node>, Int>> {
        val n = lat.n
        if (ofPosOffset.size <= n) {
            val posCap = maxOf(ofPosOffset.size shl 1, n + 1)
            ofPosOffset = IntArray(posCap)
            ofStartCounts = IntArray(posCap)
            ofStartPos = IntArray(posCap)
            ofFillCursor = IntArray(posCap)
        }
        val posOffset = ofPosOffset
        var totalNodes = 0
        var hasFixed = false
        for (pos in 0..n) {
            posOffset[pos] = totalNodes
            val list = lat.ends[pos]
            val sz = list.size
            if (pos > 0 && !hasFixed) {
                for (i in 0 until sz) if (list[i].fixedReading != null) { hasFixed = true; break }
            }
            totalNodes += sz
        }
        if (totalNodes <= 1 || !hasFixed) return emptyList()

        if (ofH0.size < totalNodes) {
            val nodeCap = maxOf(ofH0.size shl 1, totalNodes)
            ofH0 = IntArray(nodeCap)
            ofH1 = IntArray(nodeCap)
            ofStartNodes = arrayOfNulls(nodeCap)
            ofStartUids = IntArray(nodeCap)
        }
        val inf = Int.MAX_VALUE
        val h0 = ofH0; h0.fill(inf, 0, totalNodes)
        val h1 = ofH1; h1.fill(inf, 0, totalNodes)
        h0[0] = 0

        val startCounts = ofStartCounts; startCounts.fill(0, 0, n)
        for (pos in 1..n) {
            val list = lat.ends[pos]
            for (i in 0 until list.size) startCounts[list[i].start]++
        }
        val startPos = ofStartPos
        startPos[0] = 0
        for (pos in 0 until n) startPos[pos + 1] = startPos[pos] + startCounts[pos]
        val startNodes = ofStartNodes
        val startUids = ofStartUids
        val fillCursor = ofFillCursor
        System.arraycopy(startPos, 0, fillCursor, 0, n + 1)
        for (pos in 1..n) {
            val list = lat.ends[pos]
            val off = posOffset[pos]
            for (i in 0 until list.size) {
                val nd = list[i]
                val idx = fillCursor[nd.start]++
                startNodes[idx] = nd
                startUids[idx] = off + i
            }
        }

        for (pos in 0 until n) {
            val prevs = lat.ends[pos]
            if (prevs.isEmpty()) continue
            var stamp = ++buildStamp
            if (stamp == Int.MAX_VALUE) {
                bestStampByLid.fill(0); ridStamp.fill(0); ridStamp1.fill(0); buildStamp = 1; stamp = 1
            }
            var uniq0 = 0
            var uniq1 = 0
            val off = posOffset[pos]
            for (pi in 0 until prevs.size) {
                val p = prevs[pi]
                val pid = off + pi
                val rid = p.rid
                val c0 = h0[pid]
                if (c0 < inf) {
                    if (ridStamp[rid] != stamp) {
                        ridStamp[rid] = stamp; ridBestCost[rid] = c0; uniqueRids[uniq0++] = rid
                    } else if (c0 < ridBestCost[rid]) {
                        ridBestCost[rid] = c0
                    }
                }
                val c1 = h1[pid]
                if (c1 < inf) {
                    if (ridStamp1[rid] != stamp) {
                        ridStamp1[rid] = stamp; ridBestCost1[rid] = c1; uniqueRids1[uniq1++] = rid
                    } else if (c1 < ridBestCost1[rid]) {
                        ridBestCost1[rid] = c1
                    }
                }
            }
            if (uniq0 == 0 && uniq1 == 0) continue

            val sFrom = startPos[pos]
            val sTo = startPos[pos + 1]
            for (si in sFrom until sTo) {
                val u = startNodes[si]!!
                val uid = startUids[si]
                val lid = u.lid
                if (bestStampByLid[lid] != stamp) {
                    var bc0 = inf
                    for (ui in 0 until uniq0) {
                        val rid = uniqueRids[ui]
                        val v = ridBestCost[rid] + dict.connection(rid, lid)
                        if (v < bc0) bc0 = v
                    }
                    var bc1 = inf
                    for (ui in 0 until uniq1) {
                        val rid = uniqueRids1[ui]
                        val v = ridBestCost1[rid] + dict.connection(rid, lid)
                        if (v < bc1) bc1 = v
                    }
                    bestStampByLid[lid] = stamp
                    bestCostByLid[lid] = bc0
                    bestCost1ByLid[lid] = bc1
                }
                val b0 = bestCostByLid[lid]
                val b1 = bestCost1ByLid[lid]
                if (u.fixedReading != null) {
                    if (b0 < inf) h1[uid] = b0 + u.cost
                } else {
                    if (b0 < inf) h0[uid] = b0 + u.cost
                    if (b1 < inf) h1[uid] = b1 + u.cost
                }
            }
        }

        var stCount = 0
        var heapSize = 0
        var sNode = stNode; var sUid = stUid; var sNeed = stNeed
        var sG = stG; var sF = stF; var sNext = stNext
        var hIdx = heapIdx; var hF = heapF

        fun push(nd: Node, uid: Int, needFix: Int, g: Int, f: Int, next: Int) {
            val id = stCount++
            if (id >= sF.size || id >= sUid.size || id >= sNeed.size) {
                val nCap = maxOf(sF.size, sUid.size, sNeed.size) shl 1
                if (sNode.size < nCap) { sNode = sNode.copyOf(nCap); stNode = sNode }
                if (sUid.size < nCap) { sUid = sUid.copyOf(nCap); stUid = sUid }
                if (sNeed.size < nCap) { sNeed = sNeed.copyOf(nCap); stNeed = sNeed }
                if (sG.size < nCap) { sG = sG.copyOf(nCap); stG = sG }
                if (sF.size < nCap) { sF = sF.copyOf(nCap); stF = sF }
                if (sNext.size < nCap) { sNext = sNext.copyOf(nCap); stNext = sNext }
            }
            sNode[id] = nd; sUid[id] = uid; sNeed[id] = needFix; sG[id] = g; sF[id] = f; sNext[id] = next
            var pos = heapSize++
            if (pos >= hF.size) {
                val nCap = hF.size shl 1
                hIdx = hIdx.copyOf(nCap); heapIdx = hIdx
                hF = hF.copyOf(nCap); heapF = hF
            }
            while (pos > 0) {
                val parent = (pos - 1) ushr 1
                if (f >= hF[parent]) break
                hF[pos] = hF[parent]; hIdx[pos] = hIdx[parent]; pos = parent
            }
            hF[pos] = f; hIdx[pos] = id
        }

        var best = inf
        val lastEnds = lat.ends[n]
        val lastOff = posOffset[n]
        for (i in 0 until lastEnds.size) {
            val e = lastEnds[i]
            val eid = lastOff + i
            val he = h1[eid]
            if (he == inf) continue
            val g = dict.connection(e.rid, 0)
            val f = he + g
            if (f < best) best = f
            if (f <= maxF) push(e, eid, 1, g, f, -1)
        }
        if (best > maxF) {
            if (stCount > 0) sNode.fill(null, 0, stCount)
            return emptyList()
        }
        val marginLimit = if (best == inf) inf else best + NBEST_MARGIN
        val limit = if (maxF < marginLimit) maxF else marginLimit
        val out = ArrayList<Pair<List<Node>, Int>>(minOf(k, 24))
        val seen = HashSet<String>(minOf(k * 2 + 2, 64))
        seen.add(origSurface)
        var pops = 0
        val sb = StringBuilder()
        while (heapSize > 0 && out.size < k && pops < MAX_POPS) {
            val curId = hIdx[0]
            val curF = hF[0]
            val last = --heapSize
            if (last > 0) {
                val xF = hF[last]; val xIdx = hIdx[last]
                val half = heapSize ushr 1
                var pos = 0
                while (pos < half) {
                    var child = (pos shl 1) + 1
                    var cF = hF[child]; var cIdx = hIdx[child]
                    val right = child + 1
                    if (right < heapSize && hF[right] < cF) {
                        child = right; cF = hF[right]; cIdx = hIdx[right]
                    }
                    if (xF <= cF) break
                    hF[pos] = cF; hIdx[pos] = cIdx; pos = child
                }
                hF[pos] = xF; hIdx[pos] = xIdx
            }
            pops++
            val curNode = sNode[curId]!!
            if (curNode === lat.bos) {
                val nodes = ArrayList<Node>()
                sb.setLength(0)
                var t = sNext[curId]
                while (t >= 0) {
                    val nd = sNode[t]!!
                    nodes.add(nd)
                    sb.append(surfaceOf(nd))
                    t = sNext[t]
                }
                if (seen.add(sb.toString())) out.add(nodes to curF)
                continue
            }
            val needFix = sNeed[curId]
            val curFix = if (curNode.fixedReading != null) 1 else 0
            val nextNeed = needFix - curFix
            val g = sG[curId] + curNode.cost
            val lid = curNode.lid
            val prevList = lat.ends[curNode.start]
            val prevOff = posOffset[curNode.start]
            for (i in 0 until prevList.size) {
                val p = prevList[i]
                val pFix = if (p.fixedReading != null) 1 else 0
                if (nextNeed == 0 && pFix == 1) continue
                val pid = prevOff + i
                val pt = if (nextNeed == 0) h0[pid] else h1[pid]
                if (pt == inf) continue
                val ng = g + dict.connection(p.rid, lid)
                val nf = pt + ng
                if (nf > limit) continue
                push(p, pid, nextNeed, ng, nf, curId)
            }
        }
        if (totalNodes > 1) startNodes.fill(null, 0, totalNodes - 1)
        if (stCount > 0) sNode.fill(null, 0, stCount)
        return out
    }

    /**
     * The best conversion (excluding [origSurface]) that repairs one slipped kana ([slipForms]), or null. One only:
     * with two the lattice finds far-fetched readings (はくし → ばくし and か → が together: 研究科博士 → 研究が爆死).
     */
    private fun oneSlipFix(reading: String, origSurface: String, maxF: Int = Int.MAX_VALUE, wide: Boolean = true): SlipRepair? {
        val lat = build(reading, slips = true, wide = wide)
        val paths = nBestOneFix(lat, nbestSearch, origSurface, maxF)
        var bestNodes: List<Node>? = null
        var bestScore = Int.MAX_VALUE
        for (i in 0 until paths.size) {
            val (nodes, cost) = paths[i]
            val sc = cost + lmScore(nodes, reading)
            if (sc < bestScore) { bestScore = sc; bestNodes = nodes }
        }
        val nodes = bestNodes ?: return null
        return SlipRepair(Sentence(toSegments(nodes), bestScore), meantReading(nodes, reading))
    }

    /** The [k] best of [oneSlipFix]'s repairs (distinct conversions, best first). */
    private fun oneSlipFixes(reading: String, origSurface: String, maxF: Int, wide: Boolean, k: Int): List<SlipRepair> {
        val lat = build(reading, slips = true, wide = wide)
        val scored = nBestOneFix(lat, nbestSearch, origSurface, maxF).map { (nodes, cost) -> nodes to cost + lmScore(nodes, reading) }
        val out = ArrayList<SlipRepair>(k)
        val seen = HashSet<String>()
        for ((nodes, sc) in scored.sortedBy { it.second }) {
            val s = Sentence(toSegments(nodes), sc)
            if (!seen.add(s.surface)) continue
            out.add(SlipRepair(s, meantReading(nodes, reading)))
            if (out.size >= k) break
        }
        return out
    }

    /** The reading as it was meant: each repaired word's own reading put back. */
    private fun meantReading(nodes: List<Node>, reading: String) =
        buildString { for (nd in nodes) append(nd.fixedReading ?: reading.substring(nd.start, nd.end)) }

    /** Best segmentation. Returns list of (readingLen, surface). */
    fun bestPath(reading: String): List<Pair<Int, String>> = sentences(reading).firstOrNull()?.segments ?: emptyList()

    /**
     * Is a word of an accepted sentence worth learning? Not a piece left in kana that is no word at all: zenz's
     * sentences are split into words by [align], and a kana stretch running over several words comes out as one
     * piece (about 1.5% of the words learned from sentences in the author's log).
     */
    fun worthLearning(reading: String, surface: String): Boolean =
        surface != reading || dict.range(reading, 0, reading.length) != null || userDict.lookup(reading).isNotEmpty()

    /** Dictionary-only Viterbi (no language model); for comparisons. */
    fun viterbiPath(reading: String): List<Pair<Int, String>> =
        if (reading.isEmpty()) emptyList() else synchronized(this) { toSegments(viterbi(build(reading))) }

    /** Imported words first, then the system dictionary; both reordered by the user's history. */
    private fun words(reading: String, limit: Int = Int.MAX_VALUE): List<String> {
        val user = userDict.lookup(reading).sortedBy { boosted(it) }.map { it.surface }
        val range = dict.range(reading, 0, reading.length)
        val learnedReading = history.has(reading)
        val sys: List<String> = if (range == null) emptyList() else if (learnedReading) {
            range.map { dict.surface(it) to dict.cost(it) - boost(reading, dict.surface(it)) }.sortedBy { it.second }.map { it.first }
        } else {
            // entries are stored cost-sorted per reading, so only decode what is needed
            val out = ArrayList<String>(); val seen = HashSet<String>()
            for (e in range) { val s = dict.surface(e); if (seen.add(s)) out.add(s); if (out.size >= limit) break }
            out
        }
        val learned = if (learnedReading) (user + sys).filter { boost(reading, it) > 0 }.sortedByDescending { boost(reading, it) } else emptyList()
        return (learned + user + sys).distinct().take(limit)
    }

    /**
     * Sum of the dictionary's connection costs for the words of [segs] (BOS and EOS included), or null when a
     * piece is not a dictionary word (kana / user word / zenz alignment), where the POS chain cannot be judged.
     * Comparing it with the leading conversion's is how [candidates] spots a structurally broken alternative.
     */
    private fun structureCost(reading: String, segs: List<Pair<Int, String>>): Int? {
        var off = 0; var prevRid = -1; var sum = 0
        for ((len, surf) in segs) {
            val e = dict.entry(reading, off, len, surf)
            if (e < 0) return null
            val lid = dict.lid(e)
            sum += if (prevRid < 0) dict.connection(0, lid) else dict.connection(prevRid, lid)
            prevRid = dict.rid(e); off += len
        }
        if (prevRid < 0 || off != reading.length) return null
        return sum + dict.connection(prevRid, 0)
    }

    /**
     * How much worse zenz must score a previously picked candidate than the leading sentence before
     * [reorder] stops jumping it to the front (0 = off).
     */
    var reorderZenzGap = 3.0f
    /**
     * The same for readings of one or two kana, which are typed for many different words: a pick of the kana or of
     * a kanji there that zenz finds clearly worse in this context than the first stays behind it (12/08 dev top1
     * 86.1 -> 86.3%, 12/04 and both tests the same; 0.5 / 0.0 the same as 1.0, 2.0 no change).
     */
    var reorderZenzGapShort = System.getenv("EVAL_REORDER_ZGAP_SHORT")?.toFloat() ?: 1.0f

    /**
     * How far the best conversion must trail the plain kana (when the kana is the best sentence) in the
     * word model's cost, and by how much zenz must also disfavor it (its total score), before the kana
     * keeps the first slot. Below either margin the conversion keeps it, as before.
     */
    var kanaFirstCostGap = 3000
    var kanaFirstZenzGap = 4.0f

    /** Is [conv] clearly less likely than the plain-kana sentence [kana], by both the word model and zenz? */
    private fun conversionFarBehind(kana: Sentence, conv: Sentence): Boolean =
        conv.score - kana.score >= kanaFirstCostGap && !kana.zenz.isNaN() && !conv.zenz.isNaN() &&
            conv.zenz - kana.zenz >= kanaFirstZenzGap

    /**
     * Sort key for a history-boosted candidate at [index] within its group, with history weight
     * [score] (UserHistory: 450 per weight point, an explicit pick counts 2). A repeated pick
     * (two picks or more) goes to the front; a weaker pick only moves up by its weight, and one
     * already in the first three slots keeps the old jump to the front.
     */
    internal fun historyRankKey(index: Int, score: Int, readingLen: Int = Int.MAX_VALUE): Double = when {
        score <= 0 -> index.toDouble()
        score >= 1800 -> -1_000_000.0 - score
        // a short reading (け, なく, てん) is typed for many words: one pick moves up but stays behind the first
        // until it is picked again (unless the first was passed over, which moves it down)
        readingLen < historyJumpMinLen -> maxOf(index - score / 450.0, if (index == 0) 0.0 else 0.5)
        index <= 2 -> -1_000_000.0 - score
        else -> index - score / 450.0
    }

    /**
     * Readings shorter than this need two picks before a picked candidate jumps ahead of the first. Off (1): at 3
     * it fixed one 12/08 dev case that [reorderZenzGapShort] fixes too and lost another (2 the same as off).
     */
    var historyJumpMinLen = System.getenv("EVAL_HIST_MINLEN")?.toInt() ?: 1

    /**
     * Within each group of candidates covering the same reading length, things the user picked
     * before come first (any kind: words, English, symbols, katakana) and things they passed over
     * move a few places down; the groups themselves keep their order.
     */
    private fun reorder(list: List<Candidate>, reading: String, ranked: List<Sentence> = emptyList()): List<Candidate> {
        if (history.isEmpty()) return list
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        list.forEachIndexed { i, c -> groups.getOrPut(c.consumed) { ArrayList() }.add(i) }
        val out = arrayOfNulls<Candidate>(list.size)
        // zenz confidence: when the leading sentence has a zenz score, a whole-reading history pick
        // that zenz strongly disfavors in this context keeps its natural rank instead of jumping first
        val leadZenz = if (reorderZenzGap > 0f && list.isNotEmpty() && list[0].source == S.FIRST_SENTENCE)
            ranked.firstOrNull { it.surface == list[0].surface }?.takeIf { !it.zenz.isNaN() }?.zenz else null
        val zenzBySurface = if (leadZenz != null) HashMap<String, Float>(ranked.size * 2).apply {
            for (s in ranked) if (!s.zenz.isNaN()) putIfAbsent(s.surface, s.zenz)
        } else null
        for ((len, slots) in groups) {
            val r = reading.substring(0, len)
            if (!history.has(r)) { slots.forEach { out[it] = list[it] }; continue }
            // picked before: to the front (most picked first); passed over: a few places down per penalty.
            // The sorted members go back into the slots the group held, so groups of different lengths
            // stay interleaved the way candidates() laid them out.
            val sorted = slots.withIndex().sortedBy {
                val c = list[it.value]
                val sc = boost(r, c.surface)
                if (sc > 0) {
                    val cz = if (len == reading.length) zenzBySurface?.get(c.surface) else null
                    if (cz != null && leadZenz != null && cz - leadZenz > (if (len <= 2) reorderZenzGapShort else reorderZenzGap)) it.index.toDouble()
                    else historyRankKey(it.index, sc, len)
                } else it.index + (if (sc < 0) 3.5 * (-sc) / 600.0 else 0.0)
            }.map { list[it.value] }
            slots.forEachIndexed { k, slot -> out[slot] = sorted[k] }
        }
        return out.map { it!! }
    }

    /**
     * One slot of the candidate list's plan: take up to [take] items from [source]'s bucket (counting every item
     * the bucket hands out, also one already in the list), only if [ifTaken] has handed out at least one so far.
     */
    private data class Slot(val source: Candidate.Source, val take: Int = Int.MAX_VALUE, val ifTaken: Candidate.Source? = null)

    /**
     * The candidate list, in three steps:
     *  1. buckets: each source of candidates as a lazy sequence (computed when its slot comes up; some look at
     *     what is in the list by then), in its own order
     *  2. the slot plan: which bucket fills the next places and how many, decided from the reading's state
     *  3. assembly: the slots in order, skipping what is already listed; then learning moves picked candidates
     *     forward among those of the same length ([reorder])
     * A bucket that appears in several slots continues where it stopped (the dictionary predictions come once,
     * at the first of their slots that is reached). Every candidate keeps its [Candidate.source].
     */
    fun candidates(reading: String, context: String = "", limit: Int = 200): List<Candidate> {
        val n = reading.length
        if (n == 0) return emptyList()
        val out = LinkedHashMap<Pair<String, Int>, Candidate>()

        // ---- what the buckets and the plan are decided from
        val ranked = sentences(reading, context)
        // zenz's order for the whole-reading words, when it has scored them with the sentences (EVAL_ZENZ_ALL)
        val wordOrder = zenzWordOrder(reading, context)
        fun zSorted(list: List<String>) = zenzOrdered(list, wordOrder)
        val kata = Kana.toKatakana(reading)
        // the reading itself (plain kana) is one press of Enter away, so the first slot goes to a real
        // conversion; the kana sentence follows it (log: one-action commits 97.1 -> 97.4 dev, 97.7 -> 98.7 test)
        val top = ranked.first()
        val lead = if (top.surface == reading) ranked.firstOrNull { it.surface != reading && it.surface != kata } ?: top else top
        val path = lead.segments
        val multi = path.size >= 2
        // the bare kana reading has its own candidate further down; as a word it only wastes a bar slot
        val full = zSorted(words(reading, limit).filter { it != reading })
        // The first candidate is what gets tapped without looking. When the reading itself is the best
        // sentence and only the leading conversion disagrees, the kana keeps the first slot: the same
        // sentence with its one-kana words left in kana (と→十 / で→出) if there are any, else the plain
        // reading for one- and two-kana readings; the conversion follows after any typing predictions.
        val particleVariant = kanaParticles(reading, lead)
        val kanaFirst = when {
            lead === top -> null
            particleVariant != null -> particleVariant
            reading.length <= 2 -> top
            // a conversion that both the word model and zenz put clearly behind the plain kana is far
            // more likely a mis-conversion of what was typed in kana than a sentence that was wanted
            top.surface == reading && conversionFarBehind(top, lead) -> top
            else -> null
        }
        val spelled = LetterSpell.spell(reading)?.joinToString("")
        val topIsKana = top.surface == reading || top.surface == kata
        // the completed last word is listed among the predictions and also offered on its own (TAIL_FIRST)
        val tails = if (tailPredictions) tailCompletions(reading, context) else emptyList()
        val preds = predictions(reading, context, 4, tails)

        // dictionary words the language model never saw are rarely what is being typed
        fun plausible(p: Candidate): Boolean {
            val fr = p.fullReading!!
            return lm == null || lm.knows(p.surface, fr) ||
                history.count(fr, p.surface) > 0 || userDict.lookup(fr).any { w -> w.surface == p.surface }
        }
        fun sentence(s: Sentence) = Candidate(s.surface, n, Candidate.Kind.SENTENCE, s.segments)
        // a slip repaired: the one zenz finds natural enough once it has ranked the reading; otherwise the narrow
        // n-gram repair (a forgotten mark, ま ⇄ ゛) as without zenz, so what that found is never lost
        val zslip = if (slipFixes && zenzSlipFixes) zenzSlipVerdict(reading, context) else null
        val zenzRepair = zslip?.repair?.takeIf { zslip.margin <= zenzSlipShow }?.let { Candidate(it.surface, n, Candidate.Kind.WORD) }
        val repair: Candidate? by lazy {
            if (!slipFixes) null
            else zenzRepair ?: slipFix(reading, wide = zslip == null && ngramWideSlips)?.let { Candidate(it.surface, n, Candidate.Kind.WORD) }
        }
        // zenz finds the repair far more natural than anything the typed reading converts to: it goes first
        val repairFirst = zenzRepair != null && zslip!!.margin <= -zenzSlipFirst
        val deferredAlts = ArrayList<Candidate>()
        val tail = ArrayList<Candidate>()
        // the next-best sentence when it is nearly as likely as the lead (a likelier pick than a partial commit)
        val closeSecond = ranked.firstOrNull {
            it !== lead && it.surface != reading && it.surface != kata && !(altSkip && trivialVariant(path, it.segments))
        }?.takeIf { closeRunnerUp(lead, it) }
        // A whole sentence whose POS/connection chain costs much more than the leading conversion's is a broken
        // alternative (a suffix that does not fit its prefix, a particle turned into a kanji, ...). It keeps its
        // place at the end of the list (never dropped, so miss cannot grow) but does not take a bar slot; a word
        // the user has picked before is always kept, and sentences whose words cannot all be resolved are kept.
        val leadStructure = if (lead.surface == reading || lead.surface == kata) null else structureCost(reading, lead.segments)
        fun brokenAlternative(s: Sentence): Boolean {
            val ref = leadStructure ?: return false
            if (boost(reading, s.surface) > 0) return false
            val st = structureCost(reading, s.segments) ?: return false
            return st - ref > ALT_STRUCTURE_GAP
        }

        // ---- 1. buckets
        val buckets: Map<Candidate.Source, Sequence<Candidate>> = mapOf(
            S.FIRST_SENTENCE to sequence { yield(if (repairFirst) repair!! else sentence(kanaFirst ?: lead)) },
            // a slip (a forgotten mark, ま / わ ⇄ ゛, a neighbouring key), repaired (only when it reads far better);
            // when zenz puts the repair first, the leading conversion takes its place
            S.REPAIR to sequence { if (repairFirst) yield(sentence(kanaFirst ?: lead)) else repair?.let { yield(it) } },
            // English spelled in kana (いーえるあいふぁいぶ → eli5)
            S.LETTERS to sequence { if (spelled != null) { yield(Candidate(spelled, n, Candidate.Kind.ENGLISH)); yield(Candidate(spelled.uppercase(), n, Candidate.Kind.ENGLISH)) } },
            // what the user has picked for this exact reading before, dictionary or not
            S.HISTORY_PICK to sequence { history.picks(reading, 3).forEach { yield(Candidate(it, n, Candidate.Kind.WORD)) } },
            // nothing converts the reading (ありが, よろし): a word still being typed, so its best completions
            S.TYPING_PRED to preds.asSequence().filter(::plausible),
            // the kana itself (Enter commits it anyway) or the deferred leading conversion
            S.SECOND_SENTENCE to sequence {
                yield(sentence(if (kanaFirst != null) lead else top))
                if (kanaFirst != null && kanaFirst !== top && kanaFirst.surface != reading) yield(sentence(top))
            },
            // the runner-up sentence when it is nearly as likely as the best one: a likelier pick than a partial commit
            S.RUNNER_UP to sequence {
                closeSecond?.let { yield(sentence(it)) }
            },
            // typed on past one word: the first word of the best split (what a partial commit takes), then the first
            // word the next best sentences start with instead (another spelling or split) when it spans two kana or
            // more (a one-kana difference is mostly a particle turned into a kanji)
            S.FIRST_WORD to sequence {
                val (l, w) = path.first()
                if (l >= n) return@sequence
                yield(Candidate(w, l, Candidate.Kind.WORD))
                for (r in ranked.take(5)) {
                    if (r === lead || r.segments.size < 2) continue
                    val (l2, w2) = r.segments.first()
                    if (l2 < 2 || l2 >= n || (l2 == l && w2 == w) || w2 == reading.substring(0, l2) || out.containsKey(w2 to l2)) continue
                    // a different first word pays off when another sentence nearly ties the lead (the user may be
                    // stopping after one split's first word); otherwise it is mostly n-gram noise and waits at the end
                    val cand = Candidate(w2, l2, Candidate.Kind.WORD)
                    if (closeSecond != null) yield(cand) else deferredAlts.add(cand)
                }
            },
            // the lead cut after its 2nd, 3rd, ... word (a partial commit of more than one word; the first word alone is
            // FIRST_WORD): longest first, or shortest first with prefixOrder = 1
            S.LEAD_PREFIX to sequence {
                if (path.size < 3) return@sequence
                val cuts = ArrayList<Candidate>()
                var off = path[0].first
                val sb = StringBuilder(path[0].second)
                for (k in 1 until path.size - 1) {
                    off += path[k].first; sb.append(path[k].second)
                    cuts.add(Candidate(sb.toString(), off, Candidate.Kind.SENTENCE, path.subList(0, k + 1).toList()))
                }
                yieldAll(if (prefixOrder == 0) cuts.asReversed() else cuts)
            },
            // the lead cut right before its first unsure word (unsureSpans): the part it is sure of, to commit first
            S.UNSURE_PREFIX to sequence {
                if (!prefixBeforeUnsure || path.size < 2) return@sequence
                val at = unsureSpans(reading, lead.surface, context).firstOrNull()?.first ?: return@sequence
                var off = 0; var chars = 0; var k = 0
                while (k < path.size && chars + path[k].second.length <= at) { chars += path[k].second.length; off += path[k].first; k++ }
                if (k == 0 || off >= n) return@sequence
                yield(Candidate(path.subList(0, k).joinToString("") { it.second }, off, Candidate.Kind.SENTENCE, path.subList(0, k).toList()))
            },
            // split into several words although the reading as a whole is no word, and a word starts with all of it:
            // most likely a long word still being typed (けいたいでん on the way to 携帯電話). When the reading is a
            // word too, only completions the language model finds more common than any of its first three words
            S.LONG_WORD_PRED to sequence {
                if (full.isEmpty()) yieldAll(preds.filter(::plausible))
                else if (lm != null) {
                    var exact = Int.MAX_VALUE
                    val lim = minOf(3, full.size)
                    for (idx in 0 until lim) {
                        val u = lm.unigramCost(full[idx], reading)
                        if (u >= 0 && u < exact) exact = u
                    }
                    yieldAll(preds.filter { p ->
                        val u = lm.unigramCost(p.surface, p.fullReading!!)
                        u >= 0 && u < exact
                    })
                }
            },
            // the reading as a whole is a word, but the best guess splits it
            S.WHOLE_WORD to full.asSequence().take(1).map { Candidate(it, n, Candidate.Kind.WORD) },
            // other whole-sentence readings: zenz's top five in all (GLM loop of 11/29; N-best 24: test one 98.0 -> 98.3);
            // trivial variants of one already shown, broken POS chains, and excess same-split variants wait at the end
            S.ALT_SENTENCE to sequence {
                val shown = ArrayList<List<Pair<Int, String>>>().apply { add(path) }
                val pathLens = path.map { it.first }
                var sameChars = 0
                var k = 0
                for (r in ranked.drop(1)) {
                    if (r === lead) continue
                    if (k >= 4) { deferredAlts.add(sentence(r)); continue }
                    val seg = r.segments
                    if (altSkip && shown.any { trivialVariant(it, seg) }) { deferredAlts.add(sentence(r)); continue }
                    if (brokenAlternative(r)) { deferredAlts.add(sentence(r)); continue }
                    if (seg.map { it.first } == pathLens) {
                        // the first one is kept even when long: it is still another wording of the lead's split
                        if (sameChars > 0 && sameChars + r.surface.length > singleSegmentCharBudget) { deferredAlts.add(sentence(r)); continue }
                        sameChars += r.surface.length
                    }
                    shown.add(seg); k++
                    yield(sentence(r))
                }
            },
            // the last word of a longer reading completed (きょうはさぶえ → 今日はサブエージェント), when it is two
            // or more kana longer (one more kana saves no press) and the typed tail is no word, or the language model
            // finds the completed word more common than its words
            S.TAIL_FIRST to sequence {
                if (!(predictionsFirst && multi && lm != null)) return@sequence
                val t = tails.firstOrNull { t ->
                    val tail = reading.substring(t.start)
                    if (t.wordReading.length < tail.length + 2) return@firstOrNull false
                    val known = lm.unigramCost(t.word, t.wordReading)
                    val exact = words(tail, 3)
                    if (exact.isEmpty()) known >= 0 || history.count(t.wordReading, t.word) > 0
                    else if (known < 0) false
                    else {
                        var minExact = Int.MAX_VALUE
                        var anyKnown = false
                        for (w in exact) {
                            val u = lm.unigramCost(w, tail)
                            if (u >= 0) {
                                anyKnown = true
                                if (u < minExact) minExact = u
                            }
                        }
                        anyKnown && known < minExact
                    }
                } ?: return@sequence
                yieldAll(tailCandidates(listOf(t), n))
            },
            S.OWN_PRED to preds.asSequence().filter { history.count(it.fullReading!!, it.surface) > 0 || userDict.lookup(it.fullReading).any { w -> w.surface == it.surface } },
            S.DICT_PRED to preds.asSequence(),
            // the best sentences with one word converted differently, for when only that word is wrong
            S.RECONVERT to sequence {
                val from = listOf(lead) + ranked.filter { it !== lead && it.surface != reading && it.surface != kata }.take(reconvertFrom - 1)
                yieldAll(reconversions(reading, from, leftOf(context)).take(reconvertTake).map(::sentence))
            },
            // one-kana words of the lead left in kana, so particles turned kanji stay reachable
            S.PARTICLE_KANA to sequence { if (particleVariant != null && particleVariant.surface != reading) yield(sentence(particleVariant)) },
            S.EXACT_WORD to full.asSequence().map { Candidate(it, n, Candidate.Kind.WORD) },
            S.ENGLISH to zSorted(english[reading].orEmpty()).asSequence().map { Candidate(it, n, Candidate.Kind.ENGLISH) },
            S.SYMBOL to zSorted(symbols[reading].orEmpty()).asSequence().map { Candidate(it, n, Candidate.Kind.SYMBOL) },
            S.SINGLE_KANJI to sequence { kanjiOf(reading).let(::zSorted).forEach { yield(Candidate(it, n, Candidate.Kind.WORD)) } },
            S.TAIL_PRED to sequence { yieldAll(tailCandidates(tails, n)) },
            S.KANA to sequenceOf(Candidate(reading, n, Candidate.Kind.KANA), Candidate(kata, n, Candidate.Kind.KANA)),
            // the first segment of the best path, then other prefixes (longest first)
            S.PREFIX to sequence {
                val firstLen = path.firstOrNull()?.first ?: n
                if (firstLen < n) path.firstOrNull()?.let { yield(Candidate(it.second, firstLen, Candidate.Kind.WORD)) }
                val prefixLens = buildList {
                    if (firstLen < n) add(firstLen)
                    for (l in minOf(n - 1, dict.maxReadingLen) downTo 1) if (l != firstLen) add(l)
                }
                for ((idx, l) in prefixLens.withIndex()) {
                    val r = reading.substring(0, l)
                    words(r, if (idx == 0) 12 else 4).forEach { yield(Candidate(it, l, Candidate.Kind.WORD)) }
                    english[r]?.forEach { yield(Candidate(it, l, Candidate.Kind.ENGLISH)) }
                    if (idx == 0) symbols[r]?.take(8)?.forEach { yield(Candidate(it, l, Candidate.Kind.SYMBOL)) }
                }
            },
            S.DEFERRED_ALT to sequence {
                yieldAll(deferredAlts)
                // N-best paths past the ranking, and more words at the boundaries the best sentences
                // agree on: kept after reorder at the very end, so no place in the bar can change
                val extra: List<Sentence> = synchronized(this@Converter) { surplus[nkey(reading, leftOf(context))] } ?: emptyList()
                for (s in extra) tail.add(sentence(s))
                val bounds = LinkedHashSet<Int>()
                for (s in ranked.take(3)) {
                    var off = 0
                    for ((len, _) in s.segments) { off += len; if (off in 1 until n) bounds.add(off) }
                }
                for (l in bounds) {
                    val r = reading.substring(0, l)
                    words(r, 8).forEach { tail.add(Candidate(it, l, Candidate.Kind.WORD)) }
                    tail.add(Candidate(r, l, Candidate.Kind.KANA))
                    tail.add(Candidate(Kana.toKatakana(r), l, Candidate.Kind.KANA))
                    for (s in synchronized(this@Converter) { ngramSentences(r) }.take(1)) tail.add(Candidate(s.surface, l, Candidate.Kind.PREDICTION, s.segments, fullReading = r))
                }
            },
        )

        // ---- 2. the slot plan
        val plan = buildList {
            add(Slot(S.FIRST_SENTENCE))
            add(Slot(S.REPAIR))
            // two or more letters: right after the best guess; a single letter name (あい → i) only after the words
            if (spelled != null && spelled.length >= 2) add(Slot(S.LETTERS))
            add(Slot(S.HISTORY_PICK))
            if (prefixBeforeUnsure) add(Slot(S.UNSURE_PREFIX))
            // a word still being typed: its two best completions next; otherwise exact conversions come first
            if (topIsKana) add(Slot(S.TYPING_PRED, 2))
            if (lead !== top) add(Slot(S.SECOND_SENTENCE))
            if (path.size >= firstWordMinWords) {
                add(Slot(S.RUNNER_UP))
                add(Slot(S.FIRST_WORD, 1 + altFirstWords))
                if (prefixTake > 0) add(Slot(S.LEAD_PREFIX, prefixTake))
            }
            if (predictionsFirst && multi) add(Slot(S.LONG_WORD_PRED, if (full.isEmpty()) Int.MAX_VALUE else 1))
            if (multi) {
                add(Slot(S.WHOLE_WORD))
                // one other way to split the reading (in reach for a partial commit), then the completed last word
                add(Slot(S.ALT_SENTENCE, 1))
                add(Slot(S.TAIL_FIRST, ifTaken = S.ALT_SENTENCE))
                if (path.size == 2) add(Slot(S.FIRST_WORD, 1))
                add(Slot(S.ALT_SENTENCE))
            }
            add(Slot(S.OWN_PRED))
            // while typing several words, predictions matter more than the exact words of the whole reading
            if (predictionsFirst && multi) add(Slot(S.DICT_PRED))
            if (multi && reconvertTake > 0) add(Slot(S.RECONVERT))
            add(Slot(S.PARTICLE_KANA))
            // from three chars on, exact words deserve the slots before the guesses (word#4 answers like 気体/以降);
            // one- and two-char states keep predictions closer for ksr
            val predAt = if (n >= 3) 3 else 2
            for (i in full.indices) {
                add(Slot(S.EXACT_WORD, 1))
                if (i == 1) add(Slot(S.ENGLISH))
                if (i == predAt) add(Slot(S.DICT_PRED))
                if (i == 3) add(Slot(S.SYMBOL, 6))
            }
            add(Slot(S.ENGLISH))
            add(Slot(S.SYMBOL))
            if (!multi) add(Slot(S.ALT_SENTENCE))
            add(Slot(S.SINGLE_KANJI))
            if (spelled != null && spelled.length == 1) add(Slot(S.LETTERS))
            add(Slot(S.DICT_PRED))
            if (tailPos == 1) add(Slot(S.TAIL_PRED))
            add(Slot(S.KANA))
            if (tailPos == 2) add(Slot(S.TAIL_PRED))
            add(Slot(S.DEFERRED_ALT))
            add(Slot(S.PREFIX))
        }

        // ---- 3. assembly
        val iters = HashMap<Candidate.Source, Iterator<Candidate>>()
        val handedOut = HashMap<Candidate.Source, Int>()
        for (slot in plan) {
            if (slot.ifTaken != null && (handedOut[slot.ifTaken] ?: 0) == 0) continue
            val it = iters.getOrPut(slot.source) { buckets.getValue(slot.source).iterator() }
            var taken = 0
            while (taken < slot.take && it.hasNext()) {
                val c = it.next(); taken++
                handedOut[slot.source] = (handedOut[slot.source] ?: 0) + 1
                if (out.size < limit && !c.surface.any { ch -> ch == '゙' || ch == '゚' || ch == '゜' && c.surface.length > 1 } &&
                    out.putIfAbsent(c.surface to c.consumed, c) == null) c.source = slot.source
            }
        }
        val res = reorder(out.values.toList(), reading, ranked)
        if (tail.isEmpty()) return res
        val tailed = ArrayList<Candidate>(res.size + tail.size)
        tailed.addAll(res)
        val seen = HashSet<Pair<String, Int>>(out.size * 2)
        for (c in res) seen.add(c.surface to c.consumed)
        for (c in tail) {
            if (tailed.size >= limit) break
            if (!c.surface.any { ch -> ch == '゙' || ch == '゚' || ch == '゜' && c.surface.length > 1 } && seen.add(c.surface to c.consumed)) {
                c.source = S.DEFERRED_ALT
                tailed.add(c)
            }
        }
        return tailed
    }

    /** [conv] with its one-kana words left in kana (a particle turned into a single kanji), or null. */
    private fun kanaParticles(reading: String, conv: Sentence): Sentence? {
        var off = 0
        val segs = ArrayList<Pair<Int, String>>()
        var changed = false
        for ((len, w) in conv.segments) {
            if (off + len > reading.length) return null
            val r = reading.substring(off, off + len); off += len
            if (len == 1 && w != r) { segs.add(len to r); changed = true } else segs.add(len to w)
        }
        if (off != reading.length || !changed) return null
        return Sentence(segs, conv.score)
    }

    /**
     * Completions of the reading typed so far (Gboard-style prediction):
     * the user's own words / phrases and imported words from the first character,
     * frequent dictionary words from the second.
     */
    fun predictions(reading: String, context: String = "", limit: Int = 4): List<Candidate> =
        predictions(reading, context, limit, null)

    private fun predictions(reading: String, context: String, limit: Int, precomputedTails: List<Tail>?): List<Candidate> {
        if (reading.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, Candidate>()
        fun add(r: String, s: String) {
            if (history.isBlocked(r, s)) return
            if (out.size < limit && s !in out) out[s] = Candidate(s, reading.length, Candidate.Kind.PREDICTION, fullReading = r)
        }
        // on a 12-key pad ゛ / ゜ / 小 come after the kana (し → じ, つ → っ): while the last kana may still change,
        // its other forms predict too (まし already finds 真面目にやって, which まじ will). Own words only:
        // with key-by-key replay (11/23-28) ksr 9.8 -> 10.4 dev, 4.2 -> 4.3 test; dictionary words too
        // added 0.1 ksr but cost 0.1 of one-action commits

        val alts = Kana.lastKanaForms(reading)
        alts.flatMap { history.completions(it, limit) }.sortedByDescending { it.third }.forEach { (r, s, _) -> add(r, s) }
        alts.flatMap { userDict.completions(it).take(limit) }.forEach { (r, s) -> add(r, s) }
        // from the third kana, also words the user wrote only inside longer sentences so far (weight 1): two at most
        if (reading.length >= 3) alts.flatMap { history.completions(it, limit, minWeight = 1) }.sortedByDescending { it.third }
            .filter { it.second !in out && !history.isBlocked(it.first, it.second) }.take(2).forEach { (r, s, _) -> add(r, s) }
        if (reading.length >= 2) {
            val best = sentences(reading, context).firstOrNull()
            // the converted text so far + a likely particle / auxiliary (聞いた → 聞いたけど), ranked by the LM
            if (phrasePredictions && best != null && best.segments.isNotEmpty()) phrases(reading, best).forEach { (r, s) -> add(r, s) }
            // chat-style endings: the sentence with ？ / ！
            if (punctPredictions && best != null && reading.last() !in "？！。、") endMark(reading, best)?.let { mark ->
                val conv = sentences(reading + mark, context).firstOrNull()?.surface
                if (conv != null && conv.startsWith(best.surface) && conv.length > best.surface.length) add(reading + mark, conv)
            }
        }
        dictPredictions(reading).forEach { (r, s, _) -> add(r, s) }
        if (tailPredictions && tailPos == 0 && out.size < limit) {
            val ts = precomputedTails ?: tailCompletions(reading, context)
            ts.forEach { add(it.reading, it.surface) }
        }
        return out.values.toList()
    }

    /** Words offered right after a commit, before anything is typed (zero query, Mozc's next-word prediction). */
    var nextWordPredictions = (System.getenv("EVAL_ZQ") ?: "1") == "1"
    /** Learn what comes after a word ([UserHistory.learnNext]). */
    var nextWordLearning = (System.getenv("EVAL_ZQ_LEARN") ?: "1") == "1"
    /** Also learn the next words inside one composition (a sentence's words), not only from one composition to the next. */
    var nextWordWithin = (System.getenv("EVAL_ZQ_WITHIN") ?: "1") == "1"
    var nextWordLimit = System.getenv("EVAL_ZQ_LIMIT")?.toInt() ?: 6
    /** How often a word must have come next before it is offered. */
    var nextWordMinCount = System.getenv("EVAL_ZQ_MIN")?.toInt() ?: 1
    /**
     * Which next words are not offered: 0 = none left out, 1 = particles / auxiliaries and other words the
     * dictionary does not predict (by part of speech; the author turned particle endings off), 2 = also plain
     * kana of 1–2 characters. PredEval dev ksr (12/04 / 12/07 logs): off 7.0 / 12.0%, 0: 7.9 / 13.7%,
     * 1: 7.6 / 12.8%, 2: 7.6 / 12.7%; learning only from one composition to the next: 7.3 / 12.3%;
     * at least 2 sightings: 7.3 / 12.4%. With the bar narrowed by its buttons (244 dp), 0: 7.7 / 13.7%,
     * 1: 7.5 / 12.8%. 0 from 1.38 at the author's request (the app's setting can switch back to 1).
     */
    var nextWordFilter = System.getenv("EVAL_ZQ_FILTER")?.toInt() ?: 0

    /**
     * Words that came right after the word [context] ends with (the longest such word): the user's own
     * history only, most often first, then most recent. Each is a prediction of its whole reading that
     * consumes nothing of the (empty) reading.
     */
    fun nextWords(context: String, limit: Int = nextWordLimit): List<Candidate> {
        if (!nextWordPredictions || context.isEmpty()) return emptyList()
        var w1: String? = null
        for (k in minOf(context.length, 20) downTo 1) {
            val s = context.substring(context.length - k)
            if (history.hasNexts(s)) { w1 = s; break }
        }
        if (w1 == null) return emptyList()
        val out = ArrayList<Candidate>(limit)
        for ((r, s, n) in history.nexts(w1)) {
            if (out.size >= limit || n < nextWordMinCount) break
            // one key press saves nothing over the tap
            if (Kana.keyStates(r).size < 2 || out.any { it.surface == s }) continue
            if (history.isBlocked(r, s) || notNextWord(r, s)) continue
            out.add(Candidate(s, 0, Candidate.Kind.PREDICTION, fullReading = r).also { it.source = Candidate.Source.NEXT_WORD })
        }
        return out
    }

    private fun notNextWord(r: String, s: String): Boolean {
        if (nextWordFilter <= 0) return false
        val allowed = predictAllowed
        if (allowed != null && r.length <= dict.maxReadingLen) {
            val e = dict.entry(r, 0, r.length, s)
            if (e >= 0) {
                val id = dict.lid(e)
                if (id < 0 || id >= allowed.size || !allowed[id]) return true
            }
        }
        return nextWordFilter >= 2 && s == r && s.length <= 2
    }

    /** Complete the word still being typed at the end of a longer reading (きょうはさぶえ → 今日はサブエージェント). */
    var tailPredictions = (System.getenv("EVAL_TAIL") ?: "1") == "1"
    var tailMin = System.getenv("EVAL_TAIL_MIN")?.toInt() ?: 2
    var tailMax = System.getenv("EVAL_TAIL_MAX")?.toInt() ?: 6
    var tailTake = System.getenv("EVAL_TAIL_TAKE")?.toInt() ?: 2
    var tailOwnOnly = System.getenv("EVAL_TAIL_OWN") == "1"
    /**
     * Where the completion of the last word is offered: 0 = with the other predictions (and on its own at
     * TAIL_FIRST), 1 = after the exact words, 2 = after the kana.
     */
    var tailPos = System.getenv("EVAL_TAIL_POS")?.toInt() ?: 0

    fun tailCandidates(reading: String, context: String): List<Candidate> =
        if (!tailPredictions) emptyList() else tailCandidates(tailCompletions(reading, context), reading.length)

    private fun tailCandidates(tails: List<Tail>, n: Int): List<Candidate> =
        tails.filter { !history.isBlocked(it.reading, it.surface) }
            .map { Candidate(it.surface, n, Candidate.Kind.PREDICTION, fullReading = it.reading) }

    /** A completion of the last word of a longer reading: the whole text, where the word starts, and the word itself. */
    private class Tail(val reading: String, val surface: String, val start: Int, val wordReading: String, val word: String)

    private fun tailPredictions(reading: String, context: String): List<Pair<String, String>> =
        tailCompletions(reading, context).map { it.reading to it.surface }

    private fun tailCompletions(reading: String, context: String): List<Tail> {
        val n = reading.length
        if (n < tailMin + 2) return emptyList()
        val best = sentences(reading, context).firstOrNull() ?: return emptyList()
        // split points: where the best conversion starts a word, leaving tailMin..tailMax chars still being typed
        val starts = ArrayList<Int>(); var off = 0
        for ((len, _) in best.segments) { starts.add(off); off += len }
        val res = ArrayList<Pair<Tail, Int>>()
        for (s in starts.filter { it >= 2 && n - it in tailMin..tailMax }.sortedDescending().take(2)) {
            val head = reading.substring(0, s); val tail = reading.substring(s)
            val headConv = sentences(head, context).firstOrNull()?.surface ?: continue
            val alts = Kana.lastKanaForms(tail)
            // own words first (by how much they are used), then dictionary words
            alts.flatMap { history.completions(it, 4) }.sortedByDescending { it.third }.take(2)
                .forEach { (r, sf, _) -> res.add(Tail(head + r, headConv + sf, s, r, sf) to 0) }
            if (!tailOwnOnly) dictPredictions(tail).take(2).forEach { (r, sf, cost) -> res.add(Tail(head + r, headConv + sf, s, r, sf) to cost) }
        }
        return res.sortedBy { it.second }.distinctBy { it.first.surface }.take(tailTake).map { it.first }
    }

    /** The first word of the best split is offered on its own (for a partial commit) from this many words on. */
    var firstWordMinWords = 3
    /**
     * Partial commits (12/08 review, experiment 1): how many cuts of the lead after its 2nd, 3rd, ... word follow the
     * first-word slots ([Candidate.Source.LEAD_PREFIX]; 0 = none), longest first ([prefixOrder] 0) or shortest first
     * (1); and whether the lead cut right before its first unsure word follows the first candidates.
     * Measured off (1.45): 1 slot gains one partial commit on 12/08 dev (21.6 -> 24.3%) but costs 0.2-0.4 pt of
     * answers visible in the bar on both dev splits; the unsure cut loses a partial commit on 12/04.
     */
    var prefixTake = System.getenv("EVAL_PREFIX_TAKE")?.toInt() ?: 0
    var prefixOrder = System.getenv("EVAL_PREFIX_ORDER")?.toInt() ?: 0
    var prefixBeforeUnsure = System.getenv("EVAL_PREFIX_UNSURE") == "1"
    /** How many first words of the next best sentences follow it (when they start with another word). */
    var altFirstWords = 1
    /**
     * A runner-up sentence this close to the best one comes before the first words: zenz's score (nats), or the
     * n-gram score when zenz has not ranked the reading.
     */
    var runnerUpGapZenz = 2.0f
    var runnerUpGapNgram = 800

    private fun closeRunnerUp(best: Sentence, second: Sentence): Boolean =
        if (!best.zenz.isNaN() && !second.zenz.isNaN()) second.zenz - best.zenz < runnerUpGapZenz
        else second.score - best.score < runnerUpGapNgram

    /**
     * An alternative that only re-spells one-kana pieces of a sentence already shown (a particle / auxiliary turned
     * into a single kanji or katakana) is n-gram noise: [candidates] skips it so the slots go to real variants, and
     * [unsureSpans] does not count it as a doubt.
     */
    private fun trivialVariant(a: List<Pair<Int, String>>, b: List<Pair<Int, String>>): Boolean {
        if (a.size != b.size) return false
        var diff = false
        for (i in a.indices) {
            if (a[i].first != b[i].first) return false
            if (a[i].second != b[i].second) { if (a[i].first != 1) return false; diff = true }
        }
        return diff
    }

    /**
     * How close (zenz total, or n-gram cost when zenz has not ranked the reading) another sentence has to come for
     * the first conversion to count as unsure where the two differ ([unsureSpans]).
     */
    var unsureGapZenz = System.getenv("EVAL_UNSURE_GAP")?.toFloat() ?: 1.0f
    var unsureGapNgram = System.getenv("EVAL_UNSURE_GAP_NGRAM")?.toInt() ?: 300
    /** At most this many rivals are compared (the closest ones). */
    var unsureRivals = 2

    /**
     * The parts of [shown] (the conversion shown first for the whole of [reading]) that a nearly-as-likely sentence
     * writes differently: worth a second look before committing. Ranges index [shown]; adjacent words are merged.
     * Empty when [shown] is not one of the ranked sentences (a repair, a learned pick, the kana), when nothing comes
     * within [unsureGapZenz] / [unsureGapNgram], and for rivals that only re-spell one-kana words.
     */
    @Synchronized fun unsureSpans(reading: String, shown: String, context: String = ""): List<IntRange> {
        if (reading.length < 2) return emptyList()
        val ranked = sentences(reading, context)
        val me = ranked.firstOrNull { it.surface == shown } ?: return emptyList()
        if (shown == reading || me.segments.isEmpty()) return emptyList()
        val kata = Kana.toKatakana(reading)
        val zenzRanked = !me.zenz.isNaN()
        fun gap(o: Sentence) = if (zenzRanked && !o.zenz.isNaN()) o.zenz - me.zenz else (o.score - me.score).toFloat()
        val limit = if (zenzRanked) unsureGapZenz else unsureGapNgram.toFloat()
        val rivals = ranked.asSequence()
            .filter { it !== me && it.surface != shown && it.surface != reading && it.surface != kata && !trivialVariant(me.segments, it.segments) }
            .filter { gap(it) < limit }
            .sortedBy { gap(it) }
            .take(unsureRivals).toList()
        if (rivals.isEmpty()) return emptyList()
        // each word of [shown] that a rival writes the same way at the same place is sure
        val unsure = BooleanArray(me.segments.size)
        for (o in rivals) {
            val same = HashSet<Triple<Int, Int, String>>()
            var off = 0
            for ((len, w) in o.segments) { same.add(Triple(off, len, w)); off += len }
            // only what differs from this rival's text: shared leading / trailing characters stay sure
            var pre = 0
            while (pre < shown.length && pre < o.surface.length && shown[pre] == o.surface[pre]) pre++
            var suf = 0
            while (suf < shown.length - pre && suf < o.surface.length - pre && shown[shown.length - 1 - suf] == o.surface[o.surface.length - 1 - suf]) suf++
            off = 0
            var at = 0
            for ((i, seg) in me.segments.withIndex()) {
                val (len, w) = seg
                val end = at + w.length
                if (Triple(off, len, w) !in same && end > pre && at < shown.length - suf) unsure[i] = true
                off += len; at = end
            }
        }
        val out = ArrayList<IntRange>()
        var at = 0
        for ((i, seg) in me.segments.withIndex()) {
            val end = at + seg.second.length
            if (unsure[i] && end > at) {
                val last = out.lastOrNull()
                if (last != null && last.last + 1 == at) out[out.size - 1] = last.first until end else out.add(at until end)
            }
            at = end
        }
        return out
    }

    var predictionsFirst = true
    var altSkip = true
    /**
     * How many characters of alternative sentences with the lead sentence's split are worth prime bar places
     * (one same-split alternative is always kept; the rest wait at the end). A different split may be what
     * the user meant, so those are not counted.
     */
    var singleSegmentCharBudget = 10
    var slipFixes = true
    // particle / auxiliary endings (聞いた → 聞いたけど): off at the author's request
    var phrasePredictions = false
    // ？ / ！ endings: off — on the author's full log (11/23–28) they cost ksr 0.1 / 0.3 pt (dev / test)
    var punctPredictions = false

    /** Function words a converted word can grow into while typing (generic grammar, not vocabulary). */
    private val phraseTails = listOf(
        "て", "に", "は", "を", "が", "と", "も", "で", "の", "へ", "から", "まで", "より",
        "して", "した", "する", "って", "た", "ない", "ます", "です", "けど", "なら", "たら", "れば", "よう", "そう",
    )
    private val phraseCache = object : LinkedHashMap<String, List<Pair<String, String>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Pair<String, String>>>?) = size > 256
    }

    /** ？ or ！ when [best] reads like a finished sentence (the LM expects 。 after its last word), else null. */
    private fun endMark(reading: String, best: Sentence): Char? {
        val m = lm ?: return null
        val (len, word) = best.segments.last()
        val head = LanguageModel.hash(word, reading, reading.length - len, reading.length)
        if (m.cost(head, HASH_PERIOD) > 1000) return null
        val q = m.cost(head, HASH_QUESTION); val e = m.cost(head, HASH_EXCLAMATION)
        return if (q <= e) '？' else '！'
    }

    /** Two likely continuations of the last word of [best]; each is converted as a whole so inflection stays right. */
    private fun phrases(reading: String, best: Sentence): List<Pair<String, String>> {
        val m = lm ?: return emptyList()
        val (len, word) = best.segments.last()
        val rFrom = reading.length - len
        if (word.length == len && reading.regionMatches(rFrom, word, 0, len) && word.all { it in 'ぁ'..'ゖ' }) return emptyList() // ends in plain kana: nothing to grow
        val head = LanguageModel.hash(word, reading, rFrom, reading.length)
        if (!m.knows(head)) return emptyList() // half-typed word (兼キュ): wait
        val key = reading + "\u0000" + best.surface
        synchronized(phraseCache) { phraseCache[key]?.let { return it } }
        val res = phraseTails.asSequence()
            .map { t -> t to m.cost(head, LanguageModel.hash(t, t)) }
            .sortedBy { it.second }.take(3)
            .mapNotNull { (t, _) ->
                val c = sentences(reading + t).firstOrNull()?.surface ?: return@mapNotNull null
                if (c.startsWith(best.surface) && c.length > best.surface.length) (reading + t) to c else null
            }
            .distinctBy { it.second }.take(2).toList()
        synchronized(phraseCache) { phraseCache[key] = res }
        return res
    }

    // from one character the whole range of readings is scanned once and kept
    private val firstCharPredictions = HashMap<String, List<Triple<String, String, Int>>>()
    private val dictPredCache = object : LinkedHashMap<String, List<Triple<String, String, Int>>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Triple<String, String, Int>>>?) = size > 512
    }

    private fun dictPredictions(reading: String): List<Triple<String, String, Int>> {
        val one = reading.length == 1
        if (one) synchronized(firstCharPredictions) { firstCharPredictions[reading]?.let { return it } }
        else synchronized(dictPredCache) { dictPredCache[reading]?.let { return it } }
        val allowed = predictAllowed
        val posOk: (Int) -> Boolean = if (allowed == null) { _ -> true } else { id -> id >= 0 && id < allowed.size && allowed[id] }
        val pLen = reading.length
        val minExtra = if (pLen >= 3) 1 else 2
        val res = if (lm != null) {
            // ranked by how often the language model's corpus uses the word (its unigram cost), which already
            // favours short words; a word the model never saw ranks by its dictionary cost plus a margin.
            // Dictionary costs put names and rare compounds first: on the author's log (12/04) ksr 1.8 -> 2.8 dev
            val topR = IntArray(8)
            val topE = IntArray(8)
            val topScore = IntArray(8)
            val topDict = IntArray(8)
            var count = 0
            dict.forEachCompletion(reading, maxExtra = if (one) 4 else 6, pos = posOk, scan = if (one) Int.MAX_VALUE else 4000) { rIdx, eIdx ->
                val extra = dict.readingLen(rIdx) - pLen
                if (extra >= minExtra || !dict.isSurfaceHiragana(eIdx)) {
                    val dCost = dict.cost(eIdx)
                    val u = lm.unigramCost(dict.hashForLm(rIdx, eIdx))
                    val score = if (u >= 0) u else dCost + 2000
                    if (count < 8 || score < topScore[7] || (score == topScore[7] && dCost < topDict[7])) {
                        var pos = count
                        if (pos == 8) pos = 7 else count++
                        while (pos > 0) {
                            val prevScore = topScore[pos - 1]
                            if (score < prevScore || (score == prevScore && dCost < topDict[pos - 1])) {
                                topScore[pos] = prevScore
                                topDict[pos] = topDict[pos - 1]
                                topR[pos] = topR[pos - 1]
                                topE[pos] = topE[pos - 1]
                                pos--
                            } else break
                        }
                        topScore[pos] = score
                        topDict[pos] = dCost
                        topR[pos] = rIdx
                        topE[pos] = eIdx
                    }
                }
            }
            val out = ArrayList<Triple<String, String, Int>>(count)
            for (k in 0 until count) out.add(Triple(dict.reading(topR[k]), dict.surface(topE[k]), topScore[k]))
            out
        } else {
            // short completions first: each extra character costs a bit
            val all = dict.completions(reading, maxExtra = if (one) 4 else 6, limit = 24, pos = posOk, scan = if (one) Int.MAX_VALUE else 4000)
            all.filter { it.third < (if (one) 6000 else 7500) }
                .filter { (r, s, _) -> !s.all { it in 'ぁ'..'ゖ' } || r.length - pLen >= minExtra }
                .sortedBy { (r, _, cost) -> cost + 350 * (r.length - pLen) }
                .take(8)
        }
        if (one) synchronized(firstCharPredictions) { firstCharPredictions[reading] = res }
        else synchronized(dictPredCache) { dictPredCache[reading] = res }
        return res
    }

    /** Reading length of the first segment the converter would pick on its own. */
    fun firstSegmentLength(reading: String): Int = bestPath(reading).firstOrNull()?.first ?: reading.length

    /**
     * Candidates when the user has set the first segment to [len] chars (Gboard-style ◀▶).
     * The first entry converts the whole reading with that boundary; the rest cover only the segment.
     */
    fun segmentCandidates(reading: String, len: Int, limit: Int = 120, context: String = ""): List<Candidate> {
        val n = reading.length
        val l = len.coerceIn(1, n)
        val seg = reading.substring(0, l)
        val out = LinkedHashMap<Pair<String, Int>, Candidate>()
        fun add(c: Candidate) { if (out.size < limit && !c.surface.any { it == '\u3099' || it == '\u309a' || it == '゜' && c.surface.length > 1 }) out.putIfAbsent(c.surface to c.consumed, c) }
        val path = bestPath(reading)
        val sameAsAuto = path.firstOrNull()?.first == l
        var ws = words(seg, limit).ifEmpty { listOf(bestPath(seg).joinToString("") { it.second }) }
        // keep the converter's own choice first when the boundary is where it put it
        if (sameAsAuto) ws = (listOf(path.first().second) + ws).distinct()
        if (l < n) {
            val segments = if (sameAsAuto) path else listOf(l to ws.first()) + bestPath(reading.substring(l)).map { (a, b) -> a to b }
            add(Candidate(segments.joinToString("") { it.second }, n, Candidate.Kind.SENTENCE, segments))
        }
        // zenz's own conversion of the segment: words the dictionary lacks (院進) show up here
        val gen = if (zenzGenerate && seg.length >= 2) zenz?.let { z ->
            synchronized(segGenCache) { segGenCache[context + "\u0000" + seg] } ?: (z.generate(seg, context)
                ?.takeIf { g -> align(seg, g) != null } ?: "").also { g -> synchronized(segGenCache) { segGenCache[context + "\u0000" + seg] = g } }
        }?.takeIf { it.isNotEmpty() } else null
        ws.forEachIndexed { i, w ->
            add(Candidate(w, l, Candidate.Kind.WORD))
            if (i == 0 && gen != null) add(Candidate(gen, l, Candidate.Kind.WORD))
            if (i == 1) english[seg]?.forEach { add(Candidate(it, l, Candidate.Kind.ENGLISH)) }
        }
        english[seg]?.forEach { add(Candidate(it, l, Candidate.Kind.ENGLISH)) }
        symbols[seg]?.forEach { add(Candidate(it, l, Candidate.Kind.SYMBOL)) }
        kanjiOf(seg).forEach { add(Candidate(it, l, Candidate.Kind.WORD)) }
        add(Candidate(seg, l, Candidate.Kind.KANA))
        add(Candidate(Kana.toKatakana(seg), l, Candidate.Kind.KANA))
        return reorder(out.values.toList(), reading)
    }

    /** Result of splitting [reading] at a forced cursor boundary during live conversion. */
    data class LiveSplit(val leftSurface: String, val rightSurface: String, val candidates: List<Candidate>, val joined: Candidate? = null)

    /**
     * Where the joined sentence goes in [liveSplit]'s bar: after this many of the left half's candidates (0 = first,
     * the default 99 = after all of them, before the kana).
     * The live display and Enter take it from [LiveSplit.joined] wherever it is.
     * Partial commits scored in this bar (ConvEval `split=`; 12/04 dev / test, 12/08 dev / test, zenz on): first
     * 81.5 / 69.2 / 78.4 / 75.5%; after 1: 81.5 / 80.8 / 81.1 / 79.2%; after 2: 85.2 / 80.8 / 81.1 / 81.1%; after all
     * (99): 88.9 / 84.6 / 83.8 / 92.5% (17 more rows, none lost). The cost, the joined sentence leaving the bar for
     * whoever taps it rather than pressing Enter, is not in the old logs (1.45's `bar=split` will show it).
     */
    var splitJoinedAt = System.getenv("EVAL_SPLIT_JOINED_AT")?.toInt() ?: 99

    /**
     * Converts [reading] split at [splitAt] into two independently converted halves (`[0..k]` + `[k..n]`)
     * for live conversion boundary sliding. Returns the full joined sentence first, followed by alternatives
     * for the left half so tapping one commits `[0..k]` cleanly and leaves `[k..n]`.
     */
    fun liveSplit(reading: String, splitAt: Int, limit: Int = 120, context: String = ""): LiveSplit {
        val n = reading.length
        val k = splitAt.coerceIn(1, n - 1)
        val left = reading.substring(0, k)
        val right = reading.substring(k)
        val leftCands = candidates(left, context)
        val leftLead = pickLiveCandidate(leftCands, left.length)
        val leftSurface = leftLead?.surface ?: left
        val leftSegs = leftLead?.segments ?: listOf(k to leftSurface)
        val rightCtx = (context + leftSurface).takeLast(40)
        val rightCands = candidates(right, rightCtx)
        val rightLead = pickLiveCandidate(rightCands, right.length)
        val rightSurface = rightLead?.surface ?: right
        val rightSegs = rightLead?.segments ?: listOf((n - k) to rightSurface)
        val out = LinkedHashMap<Pair<String, Int>, Candidate>()
        fun add(c: Candidate, maxSize: Int = limit) { if (out.size < maxSize) out.putIfAbsent(c.surface to c.consumed, c) }
        val joined = Candidate(leftSurface + rightSurface, n, Candidate.Kind.SENTENCE, leftSegs + rightSegs)
        val leftCap = (limit - 3).coerceAtLeast(1)
        val lefts = leftCands.filter { it.consumed == k && it.kind != Candidate.Kind.PREDICTION && it.fullReading == null }
        val at = splitJoinedAt.coerceIn(0, lefts.size)
        for (c in lefts.subList(0, at)) add(c, leftCap)
        add(joined)
        for (c in lefts.subList(at, lefts.size)) add(c, leftCap)
        add(Candidate(left, k, Candidate.Kind.KANA))
        add(Candidate(Kana.toKatakana(left), k, Candidate.Kind.KANA))
        add(Candidate(reading, n, Candidate.Kind.KANA))
        return LiveSplit(leftSurface, rightSurface, out.values.toList(), out[joined.surface to n] ?: joined)
    }

    /**
     * Live Conversion: skip the zenz pass when the exact reading+surface has been committed this many
     * times (0 = off). A pick repeated this often is already the n-gram top, and zenz rarely overrides it.
     */
    var liveZenzSkipPicks = 3

    /**
     * Whether Live Conversion should spend a zenz pass on [reading]: false when zenz cannot reorder anything
     * (fewer than two whole-reading sentences), when it already ranked this reading in this context, or when
     * the live top-1 is a strongly learned pick (the exact reading+surface committed [liveZenzSkipPicks] times).
     * Live mode only; standard conversion never calls this.
     */
    fun shouldRunLiveZenz(reading: String, context: String = ""): Boolean {
        if (reading.length < 2) return false
        if (zenzRanked(reading, context)) return false
        if (synchronized(this) { ngramSentences(reading) }.size < 2) return false
        val top = pickLiveCandidate(candidates(reading, context), reading.length)?.surface ?: return true
        return liveZenzSkipPicks <= 0 || history.count(reading, top) < liveZenzSkipPicks
    }

    companion object {
        /**
         * Where the ゛ presses that did nothing ([missedMaAt]) are after [delta] kana were typed (or taken away) at
         * [at]: the ま / わ that hit ゛ goes before whatever is typed right after it, so only the points past [at] move.
         */
        fun missedAfterEdit(missed: Set<Int>, at: Int, delta: Int): Set<Int> =
            missed.mapTo(HashSet()) { if (it > at) (it + delta).coerceAtLeast(0) else it }

        const val UNK_ID = 1851 // 名詞,一般
        const val NUMBER_ID = 2044 // 名詞,数,アラビア数字
        const val COUNTER_ID = 2011 // 名詞,接尾,助数詞
        val COUNTER_IDS = 2011..2018
        const val KANJI_DIGITS = "〇一二三四五六七八九十百千"
        const val DIGIT_VARIANT_COST = 300
        const val USER_COST = 3000
        const val DEFAULT_LM_WEIGHT = 0.35f
        const val NBEST = 8
        /** zenz_jni.cpp scores at most 15 candidates in one call (MAX_SEQ 16; sequence 0 holds the prompt). */
        const val ZENZ_MAX_CANDIDATES = 15

        /**
         * [words] in the order zenz ranked them ([order]: surface -> place among everything it scored), the words
         * it did not score after them in their own order. Null [order] (zenz has not run): [words] as they are.
         */
        internal fun zenzOrdered(words: List<String>, order: Map<String, Int>?): List<String> =
            if (order == null) words
            else words.withIndex().sortedBy { iv -> order[iv.value] ?: (1_000_000 + iv.index) }.map { it.value }

        private val BROKEN_SHAPES = listOf(
            Regex("[一-鿿々]ー"), // a long mark after a kanji (素ーぱー)
            Regex("[ぁ-ゖ]ー+[ァ-ヺ]"), // kana, long mark, katakana (もーニング)
            Regex("^[ぁ-ゖ&&[^のにでがをとはもへやからよねな]][ァ-ヺ]"), // one kana, not a particle, then katakana (ぷロンプト)
            Regex("[A-Za-z][0-9]+[[ぁ-ゖァ-ヺ]&&[^のにでがをとはもへやからよねな]]"), // letters, digits, kana, not a particle (Ze2す)
        )

        /** Does [surface] look like a reading the n-gram could not read (an unknown katakana word cut into pieces)? */
        internal fun looksBroken(surface: String): Boolean = BROKEN_SHAPES.any { it.containsMatchIn(surface) }
        const val NBEST_MARGIN = 5000
        const val MAX_POPS = 4000
        const val PAIR_BONUS = 800
        /** How much worse an alternative sentence's connection chain may be before it leaves the bar (see [candidates]). */
        const val ALT_STRUCTURE_GAP = 1500
        private val HASH_PERIOD = LanguageModel.hash("。\u0001。")
        private val HASH_QUESTION = LanguageModel.hash("？\u0001？")
        private val HASH_EXCLAMATION = LanguageModel.hash("！\u0001！")

        /** Picks the leading full-reading conversion candidate suitable for live display (never a prediction). */
        fun pickLiveCandidate(candidates: List<Candidate>, readingLen: Int): Candidate? =
            candidates.firstOrNull { it.consumed == readingLen && it.kind != Candidate.Kind.PREDICTION && it.fullReading == null }

        /**
         * Maps a tapped cursor offset [surfacePos] inside the displayed composing text (length [surfaceLen])
         * back to the corresponding index in the hiragana reading (length [readingLen]) using [segments]
         * (`(readingLen, surface)` pairs) when available, interpolating proportionally inside multi-char segments.
         */
        fun surfaceToReadingOffset(
            surfacePos: Int,
            surfaceLen: Int,
            readingLen: Int,
            segments: List<Pair<Int, String>>?,
        ): Int {
            if (readingLen <= 0 || surfacePos <= 0) return 0
            if (surfaceLen <= 0 || surfacePos >= surfaceLen) return readingLen
            if (!segments.isNullOrEmpty()) {
                var sAcc = 0
                var rAcc = 0
                for ((rLen, segSurf) in segments) {
                    val sLen = segSurf.length
                    if (surfacePos <= sAcc + sLen) {
                        if (sLen <= 0 || rLen <= 0) return rAcc.coerceIn(0, readingLen)
                        val pInSeg = surfacePos - sAcc
                        if (pInSeg == 0) return rAcc.coerceIn(0, readingLen)
                        if (pInSeg == sLen) return (rAcc + rLen).coerceIn(0, readingLen)
                        val delta = ((pInSeg * rLen + sLen / 2) / sLen)
                            .coerceIn(if (rLen >= 2) 1 else 0, if (rLen >= 2) rLen - 1 else rLen)
                        return (rAcc + delta).coerceIn(0, readingLen)
                    }
                    sAcc += sLen
                    rAcc += rLen
                }
                return (rAcc + (surfacePos - sAcc)).coerceIn(0, readingLen)
            }
            val mapped = (surfacePos * readingLen + surfaceLen / 2) / surfaceLen
            return mapped.coerceIn(if (readingLen >= 2) 1 else 0, if (readingLen >= 2) readingLen - 1 else readingLen)
        }
    }
}
