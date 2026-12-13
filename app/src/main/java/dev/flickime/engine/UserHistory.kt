package dev.flickime.engine

/**
 * What the user taught the converter, kept by where it is used (1.55, docs/HANDOFF.md "1.55"):
 *
 * The conversion memory (what ranks conversions; changed only by what changes conversions):
 *  - a weight for (reading, surface) pairs they chose: an explicit pick counts 2, a word inside a sentence they
 *    accepted counts 1, a whole sentence of several words 2 ([pos]);
 *  - a penalty for the top candidate they passed over to pick something else ([neg]);
 *  - word pairs from what they committed (used when re-ranking whole sentences) ([pairs]).
 *
 * The prediction annex (what is offered as a completion or a next word; never read by conversions):
 *  - the evidence that admits (reading, surface) as a prediction and ranks it there ([pred]): picks and
 *    prediction taps count 2, a word inside a sentence 1, a whole sentence nothing until it was committed
 *    [learnWhole]'s gate times (a one-off sentence, 私は / 今日も, is no completion to offer);
 *  - how often each whole sentence was committed ([wholes]), the predictions removed ([blocked]) and what came
 *    after each word ([nexts]).
 * A conversion's pass penalty never touches the annex, and a prediction tap never clears a pass penalty: the
 * negative evidence of one path is not the other's. Removing a prediction clears the annex only ([forgetPrediction]);
 * deleting a learned candidate clears both ([forget]).
 *
 * Every change can be recorded in an [Undo] so an immediate correction can take it back.
 */
class UserHistory {
    // ---- conversion memory
    private val pos = HashMap<String, Int>()
    private val neg = HashMap<String, Int>()
    private val pairs = HashMap<String, Int>()
    private val readings = HashSet<String>()
    /** reading -> surfaces with a positive weight, sorted by reading for prefix lookups */
    private val byReading = java.util.TreeMap<String, MutableSet<String>>()
    /** Two-level lookup caches so score() / pair() avoid allocating "$r\t$s" keys on hot paths. */
    private val scoreByReading = HashMap<String, HashMap<String, Int>>()
    private val pairByFirst = HashMap<String, HashMap<String, Int>>()

    // ---- prediction annex
    /** "r\ts" -> prediction evidence ([completions] admits and ranks by it). */
    private val pred = HashMap<String, Int>()
    /** reading -> surfaces with prediction evidence, sorted by reading for prefix lookups */
    private val predByReading = java.util.TreeMap<String, MutableSet<String>>()
    /** "r\ts" -> how many times it was committed as a whole sentence of several words ([learnWhole]). */
    private val wholes = HashMap<String, Int>()
    /** predictions the user removed (long-press): never suggested again, still convertible by typing them out */
    private val blocked = HashSet<String>()
    /**
     * What came right after a word, with the next word's reading: "w1\treading\tsurface" -> count. Learned
     * inside a composition and across two compositions typed one after the other; only for the predictions
     * shown right after a commit ([Converter.nextWords]), never for ranking conversions (that is [pairs]).
     */
    private val nexts = HashMap<String, Int>()
    /** w1 -> ("reading\tsurface" -> count), least recently learned first. */
    private val nextByFirst = HashMap<String, LinkedHashMap<String, Int>>()

    /** Bumped when the conversion memory changes (the converter's caches are keyed on it). */
    @Volatile var version = 0
        private set
    /** Bumped when the prediction annex changes (nothing is cached on it; conversions do not depend on it). */
    @Volatile var predVersion = 0
        private set
    /**
     * The last [load] read a history written before 1.55, without the annex: the annex was rebuilt from the
     * conversion weights (every learned word a prediction as before), which [HistoryCleanup] then trims once.
     */
    @Volatile var annexMigrated = false
        private set

    /** The rebuilt annex was written out ([HistoryCleanup.runOnce]): the next load reads it from the file. */
    fun annexSaved() { annexMigrated = false }

    class Undo {
        internal class Step(val m: HashMap<String, Int>, val k: String, val before: Int, val after: Int)
        internal val steps = ArrayList<Step>()
        val isEmpty get() = steps.isEmpty()
    }

    private fun key(r: String, s: String) = "$r\t$s"
    private fun ok(vararg s: String) = s.all { it.isNotEmpty() && '\t' !in it && '\n' !in it }
    private fun isAnnex(m: HashMap<String, Int>) = m === pred || m === wholes || m === nexts

    private fun set(m: HashMap<String, Int>, k: String, v: Int, undo: Undo?) {
        undo?.steps?.add(Undo.Step(m, k, m[k] ?: 0, maxOf(v, 0)))
        if (v <= 0) m.remove(k) else m[k] = v
        if (isAnnex(m)) predVersion++ else version++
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

    private fun syncPred(reading: String, surface: String) {
        if (pred.containsKey(key(reading, surface))) predByReading.getOrPut(reading) { LinkedHashSet() }.add(surface)
        else predByReading[reading]?.let { it.remove(surface); if (it.isEmpty()) predByReading.remove(reading) }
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
    /** The conversion weight of (reading, surface). */
    @Synchronized fun count(reading: String, surface: String) = pos[key(reading, surface)] ?: 0
    /** The prediction evidence of (reading, surface) ([completions]). */
    @Synchronized fun predCount(reading: String, surface: String) = pred[key(reading, surface)] ?: 0
    /** How many times (reading, surface) was committed as a whole sentence since 1.55. */
    @Synchronized fun wholeCount(reading: String, surface: String) = wholes[key(reading, surface)] ?: 0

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

    /** Every (reading, surface, evidence) of the prediction annex, in no particular order (a snapshot). */
    @Synchronized fun predEntries(): List<Triple<String, String, Int>> = pred.map { (k, v) ->
        val tab = k.indexOf('\t')
        Triple(k.substring(0, tab), k.substring(tab + 1), v)
    }

    @Synchronized fun isBlocked(reading: String, surface: String) = blocked.isNotEmpty() && key(reading, surface) in blocked

    /** Long-press → remove a prediction (Gboard-style): it is not predicted again. */
    @Synchronized fun block(reading: String, surface: String) {
        if (!ok(reading, surface)) return
        blocked.add(key(reading, surface)); predVersion++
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

    /**
     * Learns (reading, surface) at [weight] for conversions and [predWeight] for predictions. A deliberate choice
     * ([cancelPass], by default from weight 2) takes back an earlier "passed over" of it in conversions; a
     * prediction tap does not (the negative evidence stays with the path that gave it).
     */
    @Synchronized fun learn(
        reading: String, surface: String, weight: Int = 2, undo: Undo? = null,
        predWeight: Int = weight, cancelPass: Boolean = weight >= 2,
    ) {
        if (!ok(reading, surface)) return
        val k = key(reading, surface)
        if (weight > 0) {
            readings.add(reading)
            byReading.getOrPut(reading) { LinkedHashSet() }.add(surface)
            set(pos, k, (pos[k] ?: 0) + weight, undo)
            if (cancelPass && neg.containsKey(k)) set(neg, k, 0, undo)
            syncScore(reading, surface)
        }
        if (predWeight > 0) {
            set(pred, k, (pred[k] ?: 0) + predWeight, undo)
            syncPred(reading, surface)
        }
    }

    /**
     * A sentence of several words committed as a whole: [weight] for conversions (as [learn]); for predictions it
     * counts [predStep] per commit from its [predGate]-th commit on (0 = never), the earlier commits included, so a
     * phrase typed again and again predicts while a one-off sentence does not (or, at weight 1, only in the slots for
     * words seen inside sentences: [completions] with minWeight 1 from the third kana).
     */
    @Synchronized fun learnWhole(reading: String, surface: String, weight: Int, predGate: Int, undo: Undo? = null, predStep: Int = 2) {
        if (!ok(reading, surface)) return
        learn(reading, surface, weight, undo, predWeight = 0)
        if (predGate <= 0 || predStep <= 0) return
        val k = key(reading, surface)
        val n = (wholes[k] ?: 0) + 1
        set(wholes, k, n, undo)
        val add = when {
            n == predGate -> predStep * n
            n > predGate -> predStep
            else -> 0
        }
        if (add > 0) {
            set(pred, k, (pred[k] ?: 0) + add, undo)
            syncPred(reading, surface)
        }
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
        var conv = false
        var annex = false
        for (s in undo.steps.asReversed()) {
            val v = (s.m[s.k] ?: 0) - (s.after - s.before)
            if (v <= 0) s.m.remove(s.k) else s.m[s.k] = v
            if (isAnnex(s.m)) annex = true else conv = true
            val tab = s.k.indexOf('\t')
            if (tab > 0) {
                val a = s.k.substring(0, tab)
                val b = s.k.substring(tab + 1)
                when {
                    s.m === pairs -> syncPair(a, b)
                    s.m === nexts -> syncNext(a, b)
                    s.m === pred -> syncPred(a, b)
                    s.m === wholes -> Unit
                    else -> syncScore(a, b)
                }
            }
        }
        undo.steps.clear()
        if (conv) version++
        if (annex) predVersion++
    }

    @Synchronized fun clear() {
        pos.clear(); neg.clear(); pairs.clear(); readings.clear(); byReading.clear(); blocked.clear()
        scoreByReading.clear(); pairByFirst.clear(); nexts.clear(); nextByFirst.clear()
        pred.clear(); predByReading.clear(); wholes.clear()
        annexMigrated = false
        version++; predVersion++
    }

    /**
     * Drops everything learned for this word (long-press → delete on a candidate): its conversion weight and pass
     * penalty (a word learned again later starts clean), its prediction evidence, and the pairs and next words it
     * is part of.
     */
    @Synchronized fun forget(reading: String, surface: String): Boolean {
        val k = key(reading, surface)
        val had = pos.remove(k) != null
        neg.remove(k)
        byReading[reading]?.let { it.remove(surface); if (it.isEmpty()) byReading.remove(reading) }
        syncScore(reading, surface)
        val hadPred = forgetPredictionLocked(reading, surface)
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
        version++; predVersion++
        return had || hadPred
    }

    /**
     * Drops this word from the prediction annex only (it stops being offered as a completion or a next word until
     * the user picks it again); what it taught conversions stays. Returns whether it had prediction evidence.
     */
    @Synchronized fun forgetPrediction(reading: String, surface: String): Boolean =
        forgetPredictionLocked(reading, surface).also { predVersion++ }

    /** Called under this object's lock only ([forgetPrediction], [forget]). */
    private fun forgetPredictionLocked(reading: String, surface: String): Boolean {
        val k = key(reading, surface)
        val had = pred.remove(k) != null
        wholes.remove(k)
        syncPred(reading, surface)
        // the next-word predictions it is part of (きかい after 今日) go too: syncNext reads nexts, so drop the entries
        // first and let it see nothing (it then takes the rest out of nextByFirst, and the empty w1 with it)
        val rest = "$reading\t$surface"
        val firsts = nextByFirst.filterValues { it.containsKey(rest) }.keys.toList()
        nexts.keys.removeAll { it.endsWith("\t$rest") }
        for (w1 in firsts) syncNext(w1, rest)
        return had
    }

    /**
     * Things the user committed whose reading starts with [prefix] (and is longer), as predictions:
     * (reading, surface, score), most used first. Admitted by their prediction evidence (>= [minWeight], 2 by
     * default: deliberate picks; from a single character 4, more than one pick); [minWeight] 1 also takes the
     * words seen inside accepted sentences. Passed over in conversions does not count here unless [withPass]
     * (before 1.55 it did: a pass penalty could drop a word from the completions).
     */
    @Synchronized fun completions(prefix: String, limit: Int, minWeight: Int = 2, withPass: Boolean = false): List<Triple<String, String, Int>> {
        if (prefix.isEmpty()) return emptyList()
        val out = ArrayList<Triple<String, String, Int>>()
        for ((r, surfaces) in predByReading.subMap(prefix, true, prefix + '￿', false)) {
            if (r.length <= prefix.length) continue
            for (sf in surfaces) {
                // a bare kana commit (ぎんがが) is not a word worth suggesting
                if (sf == r) continue
                val k = key(r, sf)
                val w = pred[k] ?: 0
                // from a single character, only things picked more than once
                if (w < (if (prefix.length == 1) 4 else minWeight)) continue
                val sc = minOf(w, 12) * 450 - (if (withPass) minOf(neg[k] ?: 0, 4) * 600 else 0)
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
        // the prediction annex (1.55): versions before skip "#" lines and unknown kinds, and rebuild it when it is gone
        append("#annex\n")
        val keepPred = if (pred.size > 60000) pred.filterValues { it > 1 } else pred
        keepPred.forEach { (k, v) -> append("d\t").append(k).append('\t').append(v).append('\n') }
        val keepWholes = if (wholes.size > 60000) wholes.filterValues { it > 1 } else wholes
        keepWholes.forEach { (k, v) -> append("w\t").append(k).append('\t').append(v).append('\n') }
    }

    @Synchronized fun load(text: String) {
        clear()
        val lines = text.lineSequence().toList()
        var annex = false
        if (lines.firstOrNull() == "#v2") {
            for (line in lines.drop(1)) {
                if (line == "#annex") { annex = true; continue }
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
                    "d" -> if (v > 0) { pred[key(p[1], p[2])] = v; predByReading.getOrPut(p[1]) { LinkedHashSet() }.add(p[2]) }
                    "w" -> if (v > 0) wholes[key(p[1], p[2])] = v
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
        // written before 1.55 (or by an older version since): every learned word predicts as it did then
        if (!annex && pos.isNotEmpty()) {
            for ((k, v) in pos) {
                pred[k] = v
                val tab = k.indexOf('\t')
                predByReading.getOrPut(k.substring(0, tab)) { LinkedHashSet() }.add(k.substring(tab + 1))
            }
            annexMigrated = true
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
        version++; predVersion++
    }
}
