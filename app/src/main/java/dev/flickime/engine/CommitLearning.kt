package dev.flickime.engine

/**
 * Commit learning rules shared by the IME and log-replaying evaluators:
 * accepted sentence segmentation (skipping invalid kana spans), predictions under full reading,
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
        when {
            // (1) a whole sentence: learn every word in it, lightly
            c.kind == Candidate.Kind.SENTENCE && segs != null && segs.size >= 2 -> {
                var off = 0
                for ((len, surf) in segs) {
                    if (off + len > consumedReading.length) break
                    val r = consumedReading.substring(off, off + len)
                    if (conv.worthLearning(r, surf)) h.learn(r, surf, weight = 1, undo = undo)
                    off += len
                }
                if (consumedReading.length <= 10) h.learn(consumedReading, c.surface, undo = undo)
            }
            // a prediction is learned under the word's own reading (ありが → ありがとう learns ありがとう)
            c.kind == Candidate.Kind.PREDICTION && c.fullReading != null -> h.learn(c.fullReading, c.surface, undo = undo)
            // plain kana committed with ⏎: only short ones mean "I want hiragana here"; a long one is usually
            // forced (the cursor moved away), so it teaches nothing and does not join the word pairs either
            rank < 0 && consumedReading.length > 6 -> return emptyList()
            else -> h.learn(consumedReading, c.surface, undo = undo)
        }
        // (3) a deliberate pick below the top: the top one gets a small penalty
        if (rank >= 1 && c.kind != Candidate.Kind.PREDICTION) {
            val top = candidates.firstOrNull { it.consumed == c.consumed }
            if (top != null && top.surface != c.surface) h.penalize(consumedReading, top.surface, undo)
        }
        if (segs != null && c.kind == Candidate.Kind.SENTENCE) return sentenceWords(segs, consumedReading, conv)
        val learned = if (c.kind == Candidate.Kind.PREDICTION && c.fullReading != null) c.fullReading else consumedReading
        return listOf(Word(learned, c.surface))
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
