package dev.flickime.engine

/**
 * Commit learning rules shared by the IME and log-replaying evaluators:
 * accepted sentence segmentation (skipping invalid kana spans), predictions under full reading,
 * short plain kana, penalties on passed-over top candidates, and adjacent word pairs.
 */
object CommitLearning {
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
    ): List<String> {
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
        return if (segs != null && c.kind == Candidate.Kind.SENTENCE) sentenceWords(segs, consumedReading, conv) else listOf(c.surface)
    }

    /** The words of an accepted sentence that are worth learning (also as word pairs). */
    fun sentenceWords(segs: List<Pair<Int, String>>, reading: String, conv: Converter): List<String> {
        val out = ArrayList<String>(segs.size)
        var off = 0
        for ((len, surf) in segs) {
            if (off + len > reading.length) break
            if (conv.worthLearning(reading.substring(off, off + len), surf)) out.add(surf)
            off += len
        }
        return out
    }

    /** Learns adjacent word pairs from a completed composition. */
    fun learnPairs(conv: Converter, words: List<String>, undo: UserHistory.Undo? = null) {
        for (i in 1 until words.size) conv.history.learnPair(words[i - 1], words[i], undo)
    }
}
