package dev.flickime.engine

/**
 * Commit learning rules shared by the IME and log-replaying evaluators:
 * accepted sentence segmentation (skipping invalid kana spans; the whole sentence for conversions, and for
 * predictions lightly and never when it ends in a particle), predictions under full reading,
 * short plain kana, penalties on passed-over top candidates, and adjacent word pairs.
 */
object CommitLearning {
    /** A committed word: what was typed for it and what it became. */
    data class Word(val reading: String, val surface: String)

    /**
     * Applies what committing [c] (picked at [rank] of [candidates]; -1 = plain kana with ⏎) for
     * [consumedReading] teaches to [conv], recording undo steps in [undo] when supplied.
     * Returns the words committed for adjacent pair learning.
     */
    fun learn(
        conv: Converter,
        c: Candidate,
        consumedReading: String,
        rank: Int,
        candidates: List<Candidate> = emptyList(),
        undo: UserHistory.Undo? = null,
    ): List<Word> {
        val h = conv.history
        val segs = c.segments
        // a slip repair (いぎす → いきます) is learned under the reading it was meant as, not under the typo
        val meant = repairedReading(conv, c, consumedReading)
        // a phrase ending in a particle that no dictionary lists (私は, 猫が) is no completion to offer, however it was
        // committed: once conversions learned 私は whole, the next わたしは converts to it as one word, or a sentence's
        // segments join a word and its particle (zenz's alignment). Conversions still learn it.
        val keepPP = conv.config.predParticlePhrases
        fun predWeight(r: String, s: String, w: Int) = if (!keepPP && HistoryCleanup.particlePhrase(conv, r, s)) 0 else w
        when {
            // (1) a whole sentence: learn every word in it, lightly
            c.kind == Candidate.Kind.SENTENCE && segs != null && segs.size >= 2 -> {
                var off = 0
                for ((len, surf) in segs) {
                    if (off + len > consumedReading.length) break
                    val r = consumedReading.substring(off, off + len)
                    if (conv.worthLearning(r, surf)) h.learn(r, surf, weight = 1, undo = undo, predWeight = predWeight(r, surf, 1))
                    off += len
                }
                // the whole sentence (UserHistory.learnWhole): for conversions as before 1.55, one-offs and particle
                // endings too (it is picked as a whole the next time it is typed: leaving those out lost 8 first places
                // over the logs, HANDOFF 1.55); as a prediction lightly (a one-off is a word seen inside a sentence,
                // twice a pick: ConverterConfig.predWholeWeight), and never when it ends in a particle / auxiliary /
                // mark (私は, 今日も: 1.54 offered those after one commit)
                val cfg = conv.config
                if (consumedReading.length <= 10) {
                    val particleEnd = endsInFunctionWord(conv, segs, consumedReading)
                    val weight = if (particleEnd && !cfg.sentenceWholeParticleEnd) 0 else cfg.sentenceWholeWeight
                    val gate = if (particleEnd && !cfg.predWholeParticleEnd) 0 else cfg.predWholeMin
                    if (weight > 0 || gate > 0) h.learnWhole(consumedReading, c.surface, weight, gate, undo, cfg.predWholeWeight)
                }
            }
            // a prediction is learned under the word's own reading (ありが → ありがとう learns ありがとう), at a pick's
            // weight in both stores (a particle phrase gains no prediction evidence, as everywhere); it was no choice
            // among conversions, so a pass penalty the word has there stays (predTapCancelsPass)
            c.kind == Candidate.Kind.PREDICTION && c.fullReading != null ->
                h.learn(
                    c.fullReading, c.surface, undo = undo, cancelPass = conv.config.predTapCancelsPass,
                    predWeight = predWeight(c.fullReading, c.surface, 2),
                )
            // plain kana committed with ⏎: only short ones mean "I want hiragana here"; a long one is usually
            // forced (the cursor moved away), so it teaches nothing and does not join the word pairs either
            rank < 0 && consumedReading.length > 6 -> return emptyList()
            meant != null -> h.learn(meant, c.surface, undo = undo, predWeight = predWeight(meant, c.surface, 2))
            else -> h.learn(consumedReading, c.surface, undo = undo, predWeight = predWeight(consumedReading, c.surface, 2))
        }
        // (3) a deliberate pick below the top: the top one gets a small penalty
        if (rank >= 1 && c.kind != Candidate.Kind.PREDICTION) {
            val top = candidates.firstOrNull { it.consumed == c.consumed }
            if (top != null && top.surface != c.surface) h.penalize(consumedReading, top.surface, undo)
        }
        if (segs != null && c.kind == Candidate.Kind.SENTENCE) return sentenceWords(segs, consumedReading, conv)
        val learned = if (c.kind == Candidate.Kind.PREDICTION && c.fullReading != null) c.fullReading else meant ?: consumedReading
        return listOf(Word(learned, c.surface))
    }

    /**
     * The reading [c] is learned under: a prediction's full reading, a slip repair's meant reading, else what was
     * typed. Call it before [learn] (learning changes the history, which drops the converter's repair caches).
     */
    fun learnedReading(conv: Converter, c: Candidate, consumedReading: String): String =
        if (c.kind == Candidate.Kind.PREDICTION && c.fullReading != null) c.fullReading
        else repairedReading(conv, c, consumedReading) ?: consumedReading

    /**
     * The reading a slip repair was meant as (いぎす → いきます), or null when [c] is not one. A repair candidate
     * carries only its surface, so the reading is found again among the converter's repairs of what was typed
     * (cached there since the candidates were listed). Repairs are whole-reading WORD candidates from the repair
     * slot, or from the first slot when zenz put the repair first; [Candidate.source] tells them apart.
     */
    fun repairedReading(conv: Converter, c: Candidate, consumedReading: String): String? {
        val src = c.source
        if (src != Candidate.Source.REPAIR && src != Candidate.Source.FIRST_SENTENCE) return null
        if (c.kind != Candidate.Kind.WORD || c.segments != null || c.consumed != consumedReading.length) return null
        val cfg = conv.config
        // zenz's choice comes from this list; the n-gram repair from slipRepair (narrow or wide)
        conv.slipRepairs(consumedReading, cfg.zenzSlipGate, conv.missedMaAt, cfg.zenzSlipCandidates)
            .firstOrNull { it.sentence.surface == c.surface }?.let { return it.reading }
        for (wide in booleanArrayOf(false, true)) {
            conv.slipRepair(consumedReading, wide = wide)?.takeIf { it.sentence.surface == c.surface }?.let { return it.reading }
        }
        return null
    }

    /** Particles / auxiliaries a sentence may end in that make it no set phrase (私は, 行くけど, 今日も). */
    val FUNCTION_TAILS: Set<String> = setOf(
        "は", "が", "を", "に", "で", "と", "も", "へ", "や", "の", "か", "ね", "よ", "わ", "さ", "だ", "な",
        "から", "まで", "けど", "って", "のに", "ので", "より", "など", "とか", "だけ", "しか", "ぞ", "ぜ", "よね", "かな",
        "には", "では", "とは", "にも", "でも", "けれど", "けれども",
    )

    /** One-kana particles a learned phrase may end in ([HistoryCleanup]). */
    const val PARTICLE_CHARS = "はがをにでともへやの"

    private fun isMark(s: String) = s.isNotEmpty() && s.all { it in "。、！？!?，．,.…〜～ー・」』）)" }

    /**
     * Does the sentence [segs] of [reading] end in a particle, an auxiliary like だ / な or a sentence mark? The last
     * word left in kana as one of [FUNCTION_TAILS], or a last word that is no dictionary word and ends in a one-kana
     * particle (zenz's alignment can join 私は into one piece).
     */
    fun endsInFunctionWord(conv: Converter, segs: List<Pair<Int, String>>, reading: String): Boolean {
        val total = segs.sumOf { it.first }
        if (segs.isEmpty() || total != reading.length) return false
        val (len, surf) = segs.last()
        val r = reading.substring(reading.length - len)
        if (isMark(surf)) return true
        if (surf == r && surf in FUNCTION_TAILS) return true
        return surf.length >= 2 && surf != r && surf.last() in PARTICLE_CHARS && r.last() == surf.last() &&
            !conv.isDictionaryWord(r, surf)
    }

    /** The words of an accepted sentence that are worth learning (also as word pairs). */
    fun sentenceWords(segs: List<Pair<Int, String>>, reading: String, conv: Converter): List<Word> {
        val out = ArrayList<Word>(segs.size)
        var off = 0
        for ((len, surf) in segs) {
            if (off + len > reading.length) break
            val r = reading.substring(off, off + len)
            if (conv.worthLearning(r, surf)) out.add(Word(r, surf))
            off += len
        }
        return out
    }

    /**
     * Learns adjacent word pairs from a completed composition, and what came after each word for the
     * predictions shown right after a commit; [before] = the last word of the composition typed right
     * before this one (nothing in between), if any.
     */
    fun learnPairs(conv: Converter, words: List<Word>, undo: UserHistory.Undo? = null, before: Word? = null) {
        val h = conv.history
        for (i in 1 until words.size) h.learnPair(words[i - 1].surface, words[i].surface, undo)
        if (!conv.config.nextWordLearning) return
        if (before != null && words.isNotEmpty()) h.learnNext(before.surface, words[0].reading, words[0].surface, undo)
        if (conv.config.nextWordWithin) for (i in 1 until words.size) h.learnNext(words[i - 1].surface, words[i].reading, words[i].surface, undo)
    }
}
