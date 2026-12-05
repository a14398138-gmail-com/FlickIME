package dev.flickime.engine

import dev.flickime.engine.Candidate.Source as S
import java.util.PriorityQueue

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
    var numberCost = 4000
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
        set(v) { field = v; synchronized(this) { cache.clear(); zenzCache.clear() } }

    /**
     * [entry] >= 0 points into the system dictionary; otherwise [text] holds the surface.
     * [fixedReading]: the word's reading with a ゛ / ゜ / 小 the user forgot put back (only in [build] with
     * forgotMarks); the typed one otherwise.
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
    }

    private fun surfaceOf(n: Node): String = n.surfaceCache ?: (n.text ?: dict.surface(n.entry)).also { n.surfaceCache = it }
    /** The language model knows words by surface + reading (行っ/いっ ≠ 行っ/おこなっ). */
    private fun hashOf(n: Node, reading: String): Long {
        if (!n.hashed) {
            n.hashCache = LanguageModel.hash(surfaceOf(n) + '\u0001' + (n.fixedReading ?: reading.substring(n.start, n.end)))
            n.hashed = true
        }
        return n.hashCache
    }

    private class Lattice(val n: Int, val ends: Array<ArrayList<Node>>, val bos: Node)

    /**
     * A whole-reading conversion: its words and its score (lower is better); [zenz]: the score zenz ranked it by
     * (n-gram and zenz together, lower is better), NaN when zenz has not ranked it.
     */
    class Sentence(val segments: List<Pair<Int, String>>, val score: Int, val zenz: Float = Float.NaN) {
        val surface: String get() = segments.joinToString("") { it.second }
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

    /**
     * [forgotMarks]: also system dictionary words whose reading has one ゛ / ゜ / 小 more than what was typed
     * (ひきだせ for ひきたせ), at [forgotPenalty] each, for [slipFix].
     */
    private fun build(reading: String, forgotMarks: Boolean = false): Lattice {
        val n = reading.length
        val ends = Array(n + 1) { ArrayList<Node>() }
        val bos = Node(0, 0, -1, "", 0, 0, 0).also { it.total = 0; it.surfaceCache = "" }
        ends[0].add(bos)
        val userEmpty = userDict.isEmpty()
        val historyEmpty = history.isEmpty()
        val marked = if (forgotMarks) StringBuilder(reading) else null
        for (i in 0 until n) {
            val prevs = ends[i]
            if (prevs.isEmpty()) continue
            val bestByLid = HashMap<Int, Pair<Int, Node>>()
            fun bestFor(lid: Int): Pair<Int, Node> = bestByLid.getOrPut(lid) {
                var bc = Int.MAX_VALUE; var bn = prevs[0]
                for (p in prevs) {
                    val v = p.total + dict.connection(p.rid, lid)
                    if (v < bc) { bc = v; bn = p }
                }
                bc to bn
            }
            fun place(node: Node) {
                val (bc, bn) = bestFor(node.lid)
                node.total = bc + node.cost; node.prev = bn
                ends[node.end].add(node)
            }
            punctuation(reading[i])?.let { (id, cost) ->
                place(Node(i, i + 1, -1, reading[i].toString(), id, id, cost))
            }
            // numbers read out in kana, as digits (ごげん → 5限); the connection to counters does the rest
            if (numbers) for ((len, digits) in JaNumbers.at(reading, i)) {
                val native = digits.endsWith("つ")
                place(Node(i, i + len, -1, digits, NUMBER_ID, if (native) COUNTER_ID else NUMBER_ID, numberCost + numberCostPerChar * len))
            }
            val maxLen = minOf(dict.maxReadingLen, n - i)
            for (len in 1..maxLen) {
                // one kana of the word with the ゛ / ゜ / 小 the user forgot (one per word; each costs extra)
                if (marked != null) for (j in i until i + len) {
                    val forms = Kana.markedForms(reading[j]) ?: continue
                    for (f in forms) {
                        marked.setCharAt(j, f)
                        dict.range(marked, i, len)?.let { vr ->
                            val fr = marked.substring(i, i + len)
                            for (e in vr) place(Node(i, i + len, e, null, dict.lid(e), dict.rid(e), dict.cost(e) + forgotPenalty, fr))
                        }
                    }
                    marked.setCharAt(j, reading[j])
                }
                val range = dict.range(reading, i, len)
                val needR = !userEmpty || len == 1 || (range != null && !historyEmpty)
                val r = if (needR) reading.substring(i, i + len) else null
                val user = if (r == null || userEmpty) emptyList() else userDict.lookup(r)
                if (range == null && user.isEmpty() && len > 1) continue
                for (w in user) place(Node(i, i + len, -1, w.surface, w.posId, w.posId, boosted(w)))
                if (range != null) {
                    val learned = r != null && history.has(r)
                    val minCost = if (learned) range.minOf { dict.cost(it) } else 0
                    for (e in range) {
                        val cost = if (learned) learnedCost(len, dict.cost(e), minCost, boost(r!!, dict.surface(e))) else dict.cost(e)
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

    private class State(val node: Node, val g: Int, val next: State?) {
        val f get() = node.total + g
    }

    /** Distinct-surface k-best paths by backward A* over the forward Viterbi costs. */
    private fun nBest(lat: Lattice, k: Int): List<Pair<List<Node>, Int>> {
        val pq = PriorityQueue<State>(64, compareBy { it.f })
        var best = Int.MAX_VALUE
        for (e in lat.ends[lat.n]) {
            if (e.total == Int.MAX_VALUE) continue
            val s = State(e, dict.connection(e.rid, 0), null)
            best = minOf(best, s.f)
            pq.add(s)
        }
        val limit = if (best == Int.MAX_VALUE) Int.MAX_VALUE else best + NBEST_MARGIN
        val out = ArrayList<Pair<List<Node>, Int>>()
        val seen = HashSet<String>()
        var pops = 0
        while (pq.isNotEmpty() && out.size < k && pops < MAX_POPS) {
            val s = pq.poll()
            pops++
            if (s.node === lat.bos) {
                val nodes = ArrayList<Node>()
                var t = s.next
                while (t != null) { nodes.add(t.node); t = t.next }
                if (seen.add(nodes.joinToString("") { surfaceOf(it) })) out.add(nodes to s.f)
                continue
            }
            val g = s.g + s.node.cost
            for (p in lat.ends[s.node.start]) {
                if (p.total == Int.MAX_VALUE) continue
                val ng = g + dict.connection(p.rid, s.node.lid)
                if (p.total + ng > limit) continue
                pq.add(State(p, ng, s))
            }
        }
        return out
    }

    private fun lmScore(nodes: List<Node>, reading: String): Int =
        lmScore(nodes.size, { hashOf(nodes[it], reading) }, { surfaceOf(nodes[it]) })

    /** [lmScore] of a sentence given as its words (readingLength, surface). */
    private fun lmScoreOf(segs: List<Pair<Int, String>>, reading: String): Int {
        val offs = IntArray(segs.size); var o = 0
        for (i in segs.indices) { offs[i] = o; o += segs[i].first }
        return lmScore(segs.size, { LanguageModel.hash(segs[it].second + '\u0001' + reading.substring(offs[it], offs[it] + segs[it].first)) }, { segs[it].second })
    }

    private inline fun lmScore(size: Int, hash: (Int) -> Long, surface: (Int) -> String): Int {
        val m = lm ?: return 0
        var c = 0
        var prev2 = 0L
        var first = true
        var prev = LanguageModel.BOS
        var prevSurface: String? = null
        for (i in 0 until size) {
            val h = hash(i)
            c += if (first) m.cost(prev, h) else m.cost(prev2, prev, h)
            first = false
            prev2 = prev; prev = h
        }
        c += if (first) m.cost(prev, LanguageModel.EOS) else m.cost(prev2, prev, LanguageModel.EOS)
        var bonus = 0
        for (i in 0 until size) {
            val s = surface(i)
            if (prevSurface != null) bonus += minOf(history.pair(prevSurface, s), 5) * PAIR_BONUS
            prevSurface = s
        }
        return (c * lmWeight).toInt() - bonus
    }

    private val cache = object : LinkedHashMap<String, List<Sentence>>(32, 0.75f, true) {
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
    var zenzGenPenalty = 0

    /** Weight of the n-gram score (per 1000) against zenz's log-likelihood (nats). */
    var zenzWeight = 0.3f
    private val zenzCache = object : LinkedHashMap<String, List<Sentence>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Sentence>>?) = size > 24
    }

    private fun checkVersion() {
        val v = history.version.toLong() * 1_000_003L + userDict.version
        if (v != cacheVersion) { cache.clear(); zenzCache.clear(); synchronized(phraseCache) { phraseCache.clear() }; cacheVersion = v }
    }

    /** zenz results depend on the text before the composition, so it is part of the key. */
    private fun zkey(reading: String, context: String) = context.takeLast(40) + "\u0000" + reading

    /** Whole-reading conversions, best first (zenz order when it has run for this reading in this context). */
    @Synchronized fun sentences(reading: String, context: String = ""): List<Sentence> {
        if (reading.isEmpty()) return emptyList()
        checkVersion()
        zenzCache[zkey(reading, context)]?.let { return it }
        return ngramSentences(reading)
    }

    /** Has zenz already ranked this reading in this context? */
    @Synchronized fun zenzRanked(reading: String, context: String): Boolean { checkVersion(); return zenzCache.containsKey(zkey(reading, context)) }

    /**
     * Re-ranks the sentence candidates of [reading] with zenz (slow: call off the typing thread).
     * Returns true if the best sentence changed.
     */
    fun zenzRerank(reading: String, context: String): Boolean {
        val z = zenz ?: return false
        val base = synchronized(this) { checkVersion(); ngramSentences(reading) }
        if (base.size < 2) return false
        val version = cacheVersion
        // optionally zenz's own greedy output joins the candidates (it can be outside the N-best);
        // it has no n-gram score, so it gets the worst one plus a penalty
        // only if it really spells the reading (generation can drop or add characters); the alignment
        // also gives it word segments, so ◀▶ and learning work on it like on any other candidate.
        // A generation that merely repeats the reading (in kana) is dropped: the KANA candidates already
        // offer it, and as a sentence it evicts the real conversions from the top of the list.
        val gen = if (zenzGenerate && reading.length >= 2) z.generate(reading, context)
            ?.takeIf { g -> g != reading && g != Kana.toKatakana(reading) && base.none { it.surface == g } }
            ?.let { g -> align(reading, g) } else null
        val genSentence = gen?.let { Sentence(it, base.last().score + zenzGenPenalty) }
        val scored = base + listOfNotNull(genSentence)
        // re-conversions of the best sentence and of zenz's own: the same call scores them (they share most of
        // their text with the sentence they come from, so they add little work)
        val room = minOf(reconvertZenz, ZENZ_MAX_CANDIDATES - scored.size)
        val extra = if (room <= 0) emptyList() else synchronized(this) {
            reconversions(reading, listOfNotNull(base.first(), genSentence)).filter { v -> scored.none { it.surface == v.surface } }.take(room)
        }
        val all = scored + extra
        val nll = z.score(reading, context, all.map { it.surface }) ?: return false
        val total = FloatArray(all.size) { all[it].score * zenzWeight / 1000f + nll[it] }
        val ranked = all.indices.sortedBy { total[it] }.map { Sentence(all[it].segments, all[it].score, total[it]) }
        synchronized(this) {
            if (version != cacheVersion) return false
            zenzCache[zkey(reading, context)] = ranked
        }
        return ranked.first().surface != base.first().surface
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
        for (i in 0 until n) {
            val js = (0..m).filter { seen[i][it] }
            if (js.isEmpty()) continue
            // every way a piece of the reading starting here can be written (computed once per position)
            val ways = ArrayList<Pair<Int, String>>()
            ways.add(1 to reading[i].toString())
            for (len in 1..minOf(n - i, 32)) {
                val r = reading.substring(i, i + len)
                ways.add(len to r); ways.add(len to Kana.toKatakana(r))
                dict.range(reading, i, len)?.let { range -> for (e in range) ways.add(len to dict.surface(e)) }
                userDict.lookup(r).forEach { ways.add(len to it.surface) }
                english[r]?.forEach { ways.add(len to it) }
                symbols[r]?.forEach { ways.add(len to it) }
                JaNumbers.small[r]?.let { ways.add(len to it); ways.add(len to it.map { c -> if (c in '0'..'9') c + 0xFEE0 else c }.joinToString("")) }
                JaNumbers.words[r]?.let { ways.add(len to it) }
                // single kanji by their readings: a new word zenz knows but the dictionary lacks (院進, 鬼滅)
                // is still checked character by character
                if (len <= 4) kanjiOf(r).forEach { ways.add(len to it) }
            }
            for (j in js) for ((len, w) in ways) {
                if (w.isEmpty() || !surface.startsWith(w, j)) continue
                val i2 = i + len; val j2 = j + w.length
                if (!seen[i2][j2]) { seen[i2][j2] = true; prevI[i2][j2] = i; prevJ[i2][j2] = j }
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

    private fun ngramSentences(reading: String): List<Sentence> {
        val key = reading
        cache[key]?.let { return it }
        val lat = build(reading)
        val result = if (lm == null) {
            listOf(Sentence(toSegments(viterbi(lat)), 0))
        } else {
            // a wider A* search, narrowed by the trigram LM to what zenz gets to score
            nBest(lat, nbestSearch)
                .map { (nodes, cost) -> Sentence(toSegments(nodes), cost + lmScore(nodes, reading)) }
                .sortedBy { it.score }
                .take(nbestKeep)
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

    private fun reconversions(reading: String, sens: List<Sentence>): List<Sentence> {
        val m = lm ?: return emptyList()
        val res = ArrayList<Sentence>()
        for (sen in sens) {
            val segs = sen.segments
            if (segs.size < 2) continue
            val offs = IntArray(segs.size + 1)
            for (i in segs.indices) offs[i + 1] = offs[i] + segs[i].first
            if (offs[segs.size] != reading.length) continue
            val base = lmScoreOf(segs, reading)
            for (k in segs.indices) for (span in 1..2) {
                if (k + span > segs.size) break
                val start = offs[k]; val end = offs[k + span]
                if (end - start < 2) continue
                val r = reading.substring(start, end)
                val cur = segs.subList(k, k + span).joinToString("") { it.second }
                for (w in words(r, reconvertPerWord + 1)) {
                    if (w == cur) continue
                    if (!(m.knows(w + '\u0001' + r) || history.count(r, w) > 0 || userDict.lookup(r).any { it.surface == w })) continue
                    val v = segs.subList(0, k) + (r.length to w) + segs.subList(k + span, segs.size)
                    res.add(Sentence(v, sen.score + lmScoreOf(v, reading) - base - boost(r, w)))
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

    // ---- ま ⇄ ゛ slips: on the 12-key pad ま sits right above the ゛゜小 key ----

    /** Positions in the reading where the ゛ key was pressed and did nothing (a ま that hit ゛), from the IME. */
    @Volatile var missedMaAt: Set<Int> = emptySet()
    /** How much more natural (lattice + LM cost) the repaired reading must be before it is offered. */
    // synthetic slips from the author's log (11/23-28): 79.8% repaired into the top two, and a repair shown
    // in the top three for 0.2% of correctly typed readings; one / ksr unchanged
    var slipPenalty = 2000

    /**
     * Readings one ま ⇄ ゛ slip away from [reading]: X + ま where ゛ was meant (ありかまとう → ありがとう),
     * a ゛ / ゜ / 小 where ま was meant (いぎす → いきます), and a ま dropped where ゛ did nothing.
     */
    fun slipReadings(reading: String, missed: Set<Int> = missedMaAt): List<String> {
        val out = LinkedHashSet<String>()
        for (i in 0 until reading.length - 1) if (reading[i + 1] == 'ま') {
            for (f in Kana.lastKanaForms(reading.substring(i, i + 1)).drop(1)) out.add(reading.substring(0, i) + f + reading.substring(i + 2))
        }
        for (i in reading.indices) {
            val b = Kana.baseForm(reading[i]) ?: continue
            out.add(reading.substring(0, i) + b + "ま" + reading.substring(i + 1))
        }
        for (p in missed) if (p in 0..reading.length) out.add(reading.substring(0, p) + "ま" + reading.substring(p))
        out.remove(reading)
        return out.take(8)
    }

    private val slipCache = object : LinkedHashMap<String, Sentence?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Sentence?>?) = size > 32
    }

    /** The repaired reading's best conversion when it reads far more naturally than what was typed, else null. */
    fun slipFix(reading: String): Sentence? {
        if (reading.length < 3) return null
        val missed = missedMaAt
        val key = reading + "\u0000" + missed.joinToString(",")
        synchronized(this) { checkVersion(); if (slipCache.containsKey(key)) return slipCache[key] }
        val alts = slipReadings(reading, missed)
        val res = if (lm == null) null else synchronized(this) {
            val orig = ngramSentences(reading).first()
            (alts.mapNotNull { a -> ngramSentences(a).firstOrNull() } + listOfNotNull(if (forgotMarkFixes) forgotMarkFix(reading) else null))
                .filter { it.surface != orig.surface && it.score + slipPenalty < orig.score }
                .minByOrNull { it.score }
        }
        synchronized(this) { slipCache[key] = res }
        return res
    }

    /** Repairs ゛ / ゜ / 小 the user forgot anywhere in the reading (ひきたせたら → 引き出せたら, いかりて → 怒りで). */
    var forgotMarkFixes = true
    /** What each word with a mark put back costs on top of its dictionary cost. */
    var forgotPenalty = 0

    /**
     * The best conversion that puts back one forgotten ゛ / ゜ / 小, or null. One only: with two the lattice finds
     * far-fetched readings (はくし → ばくし and か → が together: 研究科博士 → 研究が爆死).
     */
    private fun forgotMarkFix(reading: String): Sentence? {
        val lat = build(reading, forgotMarks = true)
        return nBest(lat, nbestSearch)
            .filter { (nodes, _) -> nodes.count { it.fixedReading != null } == 1 }
            .map { (nodes, cost) -> Sentence(toSegments(nodes), cost + lmScore(nodes, reading)) }
            .minByOrNull { it.score }
    }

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
     * Within each group of candidates covering the same reading length, things the user picked
     * before come first (any kind: words, English, symbols, katakana) and things they passed over
     * move a few places down; the groups themselves keep their order.
     */
    private fun reorder(list: List<Candidate>, reading: String): List<Candidate> {
        if (history.isEmpty()) return list
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        list.forEachIndexed { i, c -> groups.getOrPut(c.consumed) { ArrayList() }.add(i) }
        val out = arrayOfNulls<Candidate>(list.size)
        for ((len, slots) in groups) {
            val r = reading.substring(0, len)
            if (!history.has(r)) { slots.forEach { out[it] = list[it] }; continue }
            // picked before: to the front (most picked first); passed over: a few places down per penalty.
            // The sorted members go back into the slots the group held, so groups of different lengths
            // stay interleaved the way candidates() laid them out.
            val sorted = slots.withIndex().sortedBy {
                val sc = boost(r, list[it.value].surface)
                if (sc > 0) -1_000_000.0 - sc else it.index + (if (sc < 0) 3.5 * (-sc) / 600.0 else 0.0)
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
        val kata = Kana.toKatakana(reading)
        // the reading itself (plain kana) is one press of Enter away, so the first slot goes to a real
        // conversion; the kana sentence follows it (log: one-action commits 97.1 -> 97.4 dev, 97.7 -> 98.7 test)
        val top = ranked.first()
        val lead = if (top.surface == reading) ranked.firstOrNull { it.surface != reading && it.surface != kata } ?: top else top
        val path = lead.segments
        val multi = path.size >= 2
        // the bare kana reading has its own candidate further down; as a word it only wastes a bar slot
        val full = words(reading, limit).filter { it != reading }
        // The first candidate is what gets tapped without looking. When the reading itself is the best
        // sentence and only the leading conversion disagrees, the kana keeps the first slot: the same
        // sentence with its one-kana words left in kana (と→十 / で→出) if there are any, else the plain
        // reading for one- and two-kana readings; the conversion follows after any typing predictions.
        val particleVariant = kanaParticles(reading, lead)
        val kanaFirst = when {
            lead === top -> null
            particleVariant != null -> particleVariant
            reading.length <= 2 -> top
            else -> null
        }
        val spelled = LetterSpell.spell(reading)?.joinToString("")
        val preds = predictions(reading, context)
        val topIsKana = top.surface == reading || top.surface == kata
        val tails = if (tailPredictions && tailPos != 0) tailCompletions(reading, context) else emptyList()

        // an alternative that only re-spells one-kana pieces of a sentence already shown (a particle / auxiliary
        // turned into a single kanji or katakana) is n-gram noise: it is skipped so the slots go to real variants
        fun trivialVariant(a: List<Pair<Int, String>>, b: List<Pair<Int, String>>): Boolean {
            if (a.size != b.size) return false
            var diff = false
            for (i in a.indices) {
                if (a[i].first != b[i].first) return false
                if (a[i].second != b[i].second) { if (a[i].first != 1) return false; diff = true }
            }
            return diff
        }
        // dictionary words the language model never saw are rarely what is being typed
        fun plausible(p: Candidate) = lm == null || lm.knows(p.surface + '\u0001' + p.fullReading) ||
            history.count(p.fullReading!!, p.surface) > 0 || userDict.lookup(p.fullReading).any { w -> w.surface == p.surface }
        fun sentence(s: Sentence) = Candidate(s.surface, n, Candidate.Kind.SENTENCE, s.segments)
        val deferredAlts = ArrayList<Candidate>()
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
            S.FIRST_SENTENCE to sequence { yield(sentence(kanaFirst ?: lead)) },
            // a ま ⇄ ゛ slip, repaired (only when it reads far better)
            S.REPAIR to sequence { if (slipFixes) slipFix(reading)?.let { yield(Candidate(it.surface, n, Candidate.Kind.WORD)) } },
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
            // split into several words although the reading as a whole is no word, and a word starts with all of it:
            // most likely a long word still being typed (けいたいでん on the way to 携帯電話). When the reading is a
            // word too, only completions the language model finds more common than any of its first three words
            S.LONG_WORD_PRED to sequence {
                if (full.isEmpty()) yieldAll(preds.filter(::plausible))
                else if (lm != null) {
                    val exact = full.take(3).minOf { lm.unigram(it + '\u0001' + reading) ?: Int.MAX_VALUE }
                    yieldAll(preds.filter { p -> (lm.unigram(p.surface + '\u0001' + p.fullReading) ?: Int.MAX_VALUE) < exact })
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
                    if (k >= 4) break
                    if (r === lead) continue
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
                    val known = lm.unigram(t.word + '\u0001' + t.wordReading)
                    val exact = words(tail, 3)
                    if (exact.isEmpty()) known != null || history.count(t.wordReading, t.word) > 0
                    else known != null && known < exact.minOf { lm.unigram(it + '\u0001' + tail) ?: Int.MAX_VALUE } &&
                        exact.any { lm.knows(it + '\u0001' + tail) }
                } ?: return@sequence
                yieldAll(tailCandidates(listOf(t), n))
            },
            S.OWN_PRED to preds.asSequence().filter { history.count(it.fullReading!!, it.surface) > 0 || userDict.lookup(it.fullReading).any { w -> w.surface == it.surface } },
            S.DICT_PRED to preds.asSequence(),
            // the best sentences with one word converted differently, for when only that word is wrong
            S.RECONVERT to sequence {
                val from = listOf(lead) + ranked.filter { it !== lead && it.surface != reading && it.surface != kata }.take(reconvertFrom - 1)
                yieldAll(reconversions(reading, from).take(reconvertTake).map(::sentence))
            },
            // one-kana words of the lead left in kana, so particles turned kanji stay reachable
            S.PARTICLE_KANA to sequence { if (particleVariant != null && particleVariant.surface != reading) yield(sentence(particleVariant)) },
            S.EXACT_WORD to full.asSequence().map { Candidate(it, n, Candidate.Kind.WORD) },
            S.ENGLISH to english[reading].orEmpty().asSequence().map { Candidate(it, n, Candidate.Kind.ENGLISH) },
            S.SYMBOL to symbols[reading].orEmpty().asSequence().map { Candidate(it, n, Candidate.Kind.SYMBOL) },
            S.SINGLE_KANJI to sequence { kanjiOf(reading).forEach { yield(Candidate(it, n, Candidate.Kind.WORD)) } },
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
            S.DEFERRED_ALT to sequence { yieldAll(deferredAlts) },
        )

        // ---- 2. the slot plan
        val plan = buildList {
            add(Slot(S.FIRST_SENTENCE))
            add(Slot(S.REPAIR))
            // two or more letters: right after the best guess; a single letter name (あい → i) only after the words
            if (spelled != null && spelled.length >= 2) add(Slot(S.LETTERS))
            add(Slot(S.HISTORY_PICK))
            // a word still being typed: its two best completions next; otherwise exact conversions come first
            if (topIsKana) add(Slot(S.TYPING_PRED, 2))
            if (lead !== top) add(Slot(S.SECOND_SENTENCE))
            if (path.size >= firstWordMinWords) {
                add(Slot(S.RUNNER_UP))
                add(Slot(S.FIRST_WORD, 1 + altFirstWords))
            }
            if (predictionsFirst && multi) add(Slot(S.LONG_WORD_PRED, if (full.isEmpty()) Int.MAX_VALUE else 1))
            if (multi) {
                add(Slot(S.WHOLE_WORD))
                // one other way to split the reading (in reach for a partial commit), then the completed last word
                add(Slot(S.ALT_SENTENCE, 1))
                add(Slot(S.TAIL_FIRST, ifTaken = S.ALT_SENTENCE))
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
            add(Slot(S.SINGLE_KANJI))
            if (spelled != null && spelled.length == 1) add(Slot(S.LETTERS))
            add(Slot(S.DICT_PRED))
            if (tailPos == 1) add(Slot(S.TAIL_PRED))
            add(Slot(S.KANA))
            if (tailPos == 2) add(Slot(S.TAIL_PRED))
            add(Slot(S.PREFIX))
            add(Slot(S.DEFERRED_ALT))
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
        return reorder(out.values.toList(), reading)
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
    fun predictions(reading: String, context: String = "", limit: Int = 4): List<Candidate> {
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
        if (tailPredictions && tailPos == 0 && out.size < limit) tailPredictions(reading, context).forEach { (r, s) -> add(r, s) }
        return out.values.toList()
    }

    /** Complete the word still being typed at the end of a longer reading (きょうはさぶえ → 今日はサブエージェント). */
    var tailPredictions = (System.getenv("EVAL_TAIL") ?: "1") == "1"
    var tailMin = System.getenv("EVAL_TAIL_MIN")?.toInt() ?: 2
    var tailMax = System.getenv("EVAL_TAIL_MAX")?.toInt() ?: 6
    var tailTake = System.getenv("EVAL_TAIL_TAKE")?.toInt() ?: 2
    var tailOwnOnly = System.getenv("EVAL_TAIL_OWN") == "1"
    /** 0: with the other predictions; 1: after the exact words; 2: after the kana. */
    var tailPos = System.getenv("EVAL_TAIL_POS")?.toInt() ?: 1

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
        val head = LanguageModel.hash(word + '\u0001' + reading.takeLast(len))
        if (m.cost(head, LanguageModel.hash("。\u0001。")) > 1000) return null
        val q = m.cost(head, LanguageModel.hash("？\u0001？")); val e = m.cost(head, LanguageModel.hash("！\u0001！"))
        return if (q <= e) '？' else '！'
    }

    /** Two likely continuations of the last word of [best]; each is converted as a whole so inflection stays right. */
    private fun phrases(reading: String, best: Sentence): List<Pair<String, String>> {
        val m = lm ?: return emptyList()
        val (len, word) = best.segments.last()
        if (word == reading.takeLast(len) && word.all { it in 'ぁ'..'ゖ' }) return emptyList() // ends in plain kana: nothing to grow
        if (!m.knows(word + '\u0001' + reading.takeLast(len))) return emptyList() // half-typed word (兼キュ): wait
        val key = reading + "\u0000" + best.surface
        synchronized(phraseCache) { phraseCache[key]?.let { return it } }
        val head = LanguageModel.hash(word + '\u0001' + reading.takeLast(len))
        val res = phraseTails.asSequence()
            .map { t -> t to m.cost(head, LanguageModel.hash(t + '\u0001' + t)) }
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

    private fun dictPredictions(reading: String): List<Triple<String, String, Int>> {
        val one = reading.length == 1
        if (one) synchronized(firstCharPredictions) { firstCharPredictions[reading]?.let { return it } }
        val kanaOk = { r: String, s: String -> !s.all { it in 'ぁ'..'ゖ' } || r.length - reading.length >= (if (reading.length >= 3) 1 else 2) }
        val all = dict.completions(reading, maxExtra = if (one) 4 else 6, limit = if (lm == null) 24 else Int.MAX_VALUE,
            pos = { predictIds == null || it in predictIds }, scan = if (one) Int.MAX_VALUE else 4000)
        val res = if (lm != null) {
            // ranked by how often the language model's corpus uses the word (its unigram cost), which already
            // favours short words; a word the model never saw ranks by its dictionary cost plus a margin.
            // Dictionary costs put names and rare compounds first: on the author's log (12/04) ksr 1.8 -> 2.8 dev
            all.map { (r, sf, cost) -> Triple(r, sf, lm.unigram(sf + '\u0001' + r) ?: (cost + 2000)) }
                .filter { (r, s, _) -> kanaOk(r, s) }
                .sortedBy { it.third }
                .take(8)
        } else {
            // short completions first: each extra character costs a bit
            all.filter { it.third < (if (one) 6000 else 7500) }
                .filter { (r, s, _) -> kanaOk(r, s) }
                .sortedBy { (r, _, cost) -> cost + 350 * (r.length - reading.length) }
                .take(8)
        }
        if (one) synchronized(firstCharPredictions) { firstCharPredictions[reading] = res }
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

    companion object {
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
        const val NBEST_MARGIN = 5000
        const val MAX_POPS = 4000
        const val PAIR_BONUS = 800
        /** How much worse an alternative sentence's connection chain may be before it leaves the bar (see [candidates]). */
        const val ALT_STRUCTURE_GAP = 1500
    }
}
