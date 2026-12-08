package dev.flickime.engine

/**
 * What the user taught the converter:
 *  - a weight for (reading, surface) pairs they chose: an explicit pick counts 2,
 *    a word inside a sentence they accepted counts 1;
 *  - a penalty for the top candidate they passed over to pick something else;
 *  - word pairs from what they committed (used when re-ranking whole sentences).
 * Every change can be recorded in an [Undo] so an immediate correction can take it back.
 */
class UserHistory {
    private val pos = HashMap<String, Int>()
    private val neg = HashMap<String, Int>()
    private val pairs = HashMap<String, Int>()
    private val readings = HashSet<String>()
    /** predictions the user removed (long-press): never suggested again, still convertible by typing them out */
    private val blocked = HashSet<String>()
    /** reading -> surfaces with a positive weight, sorted by reading for prefix lookups */
    private val byReading = java.util.TreeMap<String, MutableSet<String>>()
    /** Two-level lookup caches so score() / pair() avoid allocating "$r\t$s" keys on hot paths. */
    private val scoreByReading = HashMap<String, HashMap<String, Int>>()
    private val pairByFirst = HashMap<String, HashMap<String, Int>>()
    /**
     * What came right after a word, with the next word's reading: "w1\treading\tsurface" -> count. Learned
     * inside a composition and across two compositions typed one after the other; only for the predictions
     * shown right after a commit ([Converter.nextWords]), never for ranking conversions (that is [pairs]).
     */
    private val nexts = HashMap<String, Int>()
    /** w1 -> ("reading\tsurface" -> count), least recently learned first. */
    private val nextByFirst = HashMap<String, LinkedHashMap<String, Int>>()

    @Volatile var version = 0
        private set

    class Undo {
        internal class Step(val m: HashMap<String, Int>, val k: String, val before: Int, val after: Int)
        internal val steps = ArrayList<Step>()
        val isEmpty get() = steps.isEmpty()
    }

    private fun key(r: String, s: String) = "$r\t$s"
    private fun ok(vararg s: String) = s.all { it.isNotEmpty() && '\t' !in it && '\n' !in it }

    private fun set(m: HashMap<String, Int>, k: String, v: Int, undo: Undo?) {
        undo?.steps?.add(Undo.Step(m, k, m[k] ?: 0, maxOf(v, 0)))
        if (v <= 0) m.remove(k) else m[k] = v
        version++
    }

    private fun syncScore(reading: String, surface: String) {
        val k = key(reading, surface)
        val p = pos[k]
        val n = neg[k]
        if (p == null && n == null) {
            scoreByReading[reading]?.let {
                it.remove(surface)
                if (it.isEmpty()) scoreByReading.remove(reading)
            }
        } else {
            val sc = minOf(p ?: 0, 12) * 450 - minOf(n ?: 0, 4) * 600
            scoreByReading.getOrPut(reading) { HashMap() }[surface] = sc
        }
    }

    private fun syncPair(w1: String, w2: String) {
        val v = pairs["$w1\t$w2"]
        if (v == null || v <= 0) {
            pairByFirst[w1]?.let {
                it.remove(w2)
                if (it.isEmpty()) pairByFirst.remove(w1)
            }
        } else {
            pairByFirst.getOrPut(w1) { HashMap() }[w2] = v
        }
    }

    /** [rest] = "reading\tsurface"; a (re)learned entry moves to the end (most recent). */
    private fun syncNext(w1: String, rest: String) {
        val v = nexts["$w1\t$rest"]
        val inner = nextByFirst[w1]
        if (v == null || v <= 0) {
            inner?.let {
                it.remove(rest)
                if (it.isEmpty()) nextByFirst.remove(w1)
            }
        } else {
            val m = inner ?: LinkedHashMap<String, Int>().also { nextByFirst[w1] = it }
            m.remove(rest)
            m[rest] = v
        }
    }

    @Synchronized fun has(reading: String) = reading in readings
    @Synchronized fun isEmpty() = pos.isEmpty() && neg.isEmpty()
    @Synchronized fun hasPairs() = pairs.isNotEmpty()
    @Synchronized fun count(reading: String, surface: String) = pos[key(reading, surface)] ?: 0

    /** Thread-safe snapshot of learned scores for [reading], or null when nothing is learned for it. */
    @Synchronized fun scoresFor(reading: String): Map<String, Int>? =
        scoreByReading[reading]?.let { if (it.isEmpty()) null else HashMap(it) }

    /** Cost bonus in Mozc cost units: positive = preferred, negative = passed over. */
    @Synchronized fun score(reading: String, surface: String): Int = scoreByReading[reading]?.get(surface) ?: 0

    @Synchronized fun pair(w1: String, w2: String): Int = pairByFirst[w1]?.get(w2) ?: 0

    @Synchronized fun hasNexts(w1: String) = w1 in nextByFirst

    /** How often (reading, surface) came right after [w1]. */
    @Synchronized fun next(w1: String, reading: String, surface: String): Int = nextByFirst[w1]?.get("$reading\t$surface") ?: 0

    /** What came right after [w1]: (reading, surface, count), most often first, then most recent first. */
    @Synchronized fun nexts(w1: String): List<Triple<String, String, Int>> {
        val m = nextByFirst[w1] ?: return emptyList()
        val out = ArrayList<Triple<String, String, Int>>(m.size)
        for ((rest, v) in m) {
            val tab = rest.indexOf('\t')
            out.add(Triple(rest.substring(0, tab), rest.substring(tab + 1), v))
        }
        out.reverse()
        out.sortByDescending { it.third } // stable: the more recent stays first among equal counts
        return out
    }

    @Synchronized fun isBlocked(reading: String, surface: String) = blocked.isNotEmpty() && key(reading, surface) in blocked

    /** Long-press → remove a prediction (Gboard-style): it is not predicted again. */
    @Synchronized fun block(reading: String, surface: String) {
        if (!ok(reading, surface)) return
        blocked.add(key(reading, surface)); version++
    }

    /**
     * Surfaces the user deliberately picked for exactly [reading] (weight >= 2), most picked first.
     * Unlike [completions] these spell the reading itself, and they may not be in any dictionary
     * (a Gboard-style shorthand, a mixed-script word): without this they could never come back.
     */
    @Synchronized fun picks(reading: String, limit: Int): List<String> {
        if (reading !in readings) return emptyList()
        val sf = byReading[reading] ?: return emptyList()
        return sf.asSequence()
            .map { it to (pos[key(reading, it)] ?: 0) }
            .filter { it.second >= 2 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()
    }

    @Synchronized fun learn(reading: String, surface: String, weight: Int = 2, undo: Undo? = null) {
        if (!ok(reading, surface)) return
        val k = key(reading, surface)
        readings.add(reading)
        byReading.getOrPut(reading) { LinkedHashSet() }.add(surface)
        set(pos, k, (pos[k] ?: 0) + weight, undo)
        // choosing it on purpose cancels an earlier "passed over"
        if (weight >= 2 && neg.containsKey(k)) set(neg, k, 0, undo)
        syncScore(reading, surface)
    }

    @Synchronized fun penalize(reading: String, surface: String, undo: Undo? = null) {
        if (!ok(reading, surface)) return
        val k = key(reading, surface)
        readings.add(reading)
        set(neg, k, (neg[k] ?: 0) + 1, undo)
        syncScore(reading, surface)
    }

    @Synchronized fun learnPair(w1: String, w2: String, undo: Undo? = null) {
        if (!ok(w1, w2)) return
        val k = "$w1\t$w2"
        set(pairs, k, (pairs[k] ?: 0) + 1, undo)
        syncPair(w1, w2)
    }

    /** (reading, surface) came right after the word [w1]. */
    @Synchronized fun learnNext(w1: String, reading: String, surface: String, undo: Undo? = null) {
        if (!ok(w1, reading, surface)) return
        val k = "$w1\t$reading\t$surface"
        set(nexts, k, (nexts[k] ?: 0) + 1, undo)
        syncNext(w1, "$reading\t$surface")
    }

    /**
     * Takes back what [undo] recorded. Applied as differences, not by restoring old values, so what later
     * commits taught stays when an earlier commit is taken back afterwards (a word typed again later).
     */
    @Synchronized fun revert(undo: Undo) {
        for (s in undo.steps.asReversed()) {
            val v = (s.m[s.k] ?: 0) - (s.after - s.before)
            if (v <= 0) s.m.remove(s.k) else s.m[s.k] = v
            val tab = s.k.indexOf('\t')
            if (tab > 0) {
                val a = s.k.substring(0, tab)
                val b = s.k.substring(tab + 1)
                when {
                    s.m === pairs -> syncPair(a, b)
                    s.m === nexts -> syncNext(a, b)
                    else -> syncScore(a, b)
                }
            }
        }
        undo.steps.clear()
        version++
    }

    @Synchronized fun clear() {
        pos.clear(); neg.clear(); pairs.clear(); readings.clear(); byReading.clear(); blocked.clear()
        scoreByReading.clear(); pairByFirst.clear(); nexts.clear(); nextByFirst.clear()
        version++
    }

    /** Drops everything learned for this word (long-press → delete on a candidate). */
    @Synchronized fun forget(reading: String, surface: String): Boolean {
        val k = key(reading, surface)
        val had = pos.remove(k) != null
        byReading[reading]?.let { it.remove(surface); if (it.isEmpty()) byReading.remove(reading) }
        syncScore(reading, surface)
        pairs.keys.removeAll { it.startsWith("$surface\t") || it.endsWith("\t$surface") }
        pairByFirst.remove(surface)
        val pit = pairByFirst.values.iterator()
        while (pit.hasNext()) {
            val inner = pit.next()
            inner.remove(surface)
            if (inner.isEmpty()) pit.remove()
        }
        val rest = "$reading\t$surface"
        nexts.keys.removeAll { it.startsWith("$surface\t") || it.endsWith("\t$rest") }
        nextByFirst.remove(surface)
        val nit = nextByFirst.values.iterator()
        while (nit.hasNext()) {
            val inner = nit.next()
            inner.remove(rest)
            if (inner.isEmpty()) nit.remove()
        }
        version++
        return had
    }

    /**
     * Things the user committed whose reading starts with [prefix] (and is longer):
     * (reading, surface, score), most used first. Only deliberate picks count (weight >= [minWeight], 2 by default);
     * [minWeight] 1 also takes the words seen inside accepted sentences.
     */
    @Synchronized fun completions(prefix: String, limit: Int, minWeight: Int = 2): List<Triple<String, String, Int>> {
        if (prefix.isEmpty()) return emptyList()
        val out = ArrayList<Triple<String, String, Int>>()
        for ((r, surfaces) in byReading.subMap(prefix, true, prefix + '\uffff', false)) {
            if (r.length <= prefix.length) continue
            for (sf in surfaces) {
                // a bare kana commit (ぎんがが) is not a word worth suggesting
                if (sf == r) continue
                // from a single character, only things picked more than once
                if ((pos[key(r, sf)] ?: 0) < (if (prefix.length == 1) 4 else minWeight)) continue
                val sc = score(r, sf)
                if (sc > 0) out.add(Triple(r, sf, sc))
            }
        }
        return out.sortedByDescending { it.third }.take(limit)
    }

    @Synchronized fun serialize(): String = buildString {
        append("#v2\n")
        // keep the file bounded: drop single sentence-word sightings first
        val keepPos = if (pos.size > 60000) pos.filterValues { it > 1 } else pos
        keepPos.forEach { (k, v) -> append("p\t").append(k).append('\t').append(v).append('\n') }
        neg.forEach { (k, v) -> append("n\t").append(k).append('\t').append(v).append('\n') }
        val keepPairs = if (pairs.size > 60000) pairs.filterValues { it > 1 } else pairs
        keepPairs.forEach { (k, v) -> append("b\t").append(k).append('\t').append(v).append('\n') }
        blocked.forEach { k -> append("x\t").append(k).append("\t1\n") }
        // 5 fields, so versions before 1.37 skip these lines; written least recent first so loading keeps the order
        val minNext = if (nexts.size > 60000) 2 else 1
        for ((w1, m) in nextByFirst) for ((rest, v) in m) {
            if (v >= minNext) append("q\t").append(w1).append('\t').append(rest).append('\t').append(v).append('\n')
        }
    }

    @Synchronized fun load(text: String) {
        clear()
        val lines = text.lineSequence().toList()
        if (lines.firstOrNull() == "#v2") {
            for (line in lines.drop(1)) {
                val p = line.split('\t')
                if (p.size == 5 && p[0] == "q") {
                    val v = p[4].toIntOrNull() ?: continue
                    if (v <= 0 || !ok(p[1], p[2], p[3])) continue
                    val rest = "${p[2]}\t${p[3]}"
                    nexts["${p[1]}\t$rest"] = v
                    nextByFirst.getOrPut(p[1]) { LinkedHashMap() }.let { it.remove(rest); it[rest] = v }
                    continue
                }
                if (p.size != 4) continue
                val v = p[3].toIntOrNull() ?: continue
                when (p[0]) {
                    "p" -> { pos[key(p[1], p[2])] = v; readings.add(p[1]); byReading.getOrPut(p[1]) { LinkedHashSet() }.add(p[2]) }
                    "n" -> { neg[key(p[1], p[2])] = v; readings.add(p[1]) }
                    "b" -> pairs["${p[1]}\t${p[2]}"] = v
                    "x" -> blocked.add(key(p[1], p[2]))
                }
            }
        } else {
            // v1: "reading surface count", one count per pick (= weight 2 now)
            for (line in lines) {
                val p = line.split('\t')
                if (p.size == 3) p[2].toIntOrNull()?.let {
                    pos[key(p[0], p[1])] = it * 2; readings.add(p[0]); byReading.getOrPut(p[0]) { LinkedHashSet() }.add(p[1])
                }
            }
        }
        fun rebuildKeyed(k: String, isPair: Boolean) {
            val tab = k.indexOf('\t')
            if (tab <= 0) return
            val a = k.substring(0, tab)
            val b = k.substring(tab + 1)
            if (isPair) syncPair(a, b) else syncScore(a, b)
        }
        for (k in pos.keys) rebuildKeyed(k, false)
        for (k in neg.keys) rebuildKeyed(k, false)
        for (k in pairs.keys) rebuildKeyed(k, true)
        version++
    }
}
