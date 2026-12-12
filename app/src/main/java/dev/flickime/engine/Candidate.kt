package dev.flickime.engine

/** A conversion candidate covering the first [consumed] chars of the reading. */
data class Candidate(
    val surface: String,
    val consumed: Int,
    val kind: Kind,
    /** For SENTENCE candidates: the (readingLength, surface) words it is made of. */
    val segments: List<Pair<Int, String>>? = null,
    /** For PREDICTION candidates: the full reading of the predicted word (what gets learned). */
    val fullReading: String? = null,
) {
    enum class Kind { SENTENCE, WORD, PREDICTION, ENGLISH, SYMBOL, KANA }

    /**
     * Which part of [Converter.candidates] put it in the list (set there; null elsewhere). For evaluation details and
     * debugging, and for [CommitLearning] to tell a slip repair (learned under its meant reading): kept out of
     * equals / copy, so it never changes how candidates compare.
     */
    var source: Source? = null

    /** The buckets [Converter.candidates] fills the list from (see its slot plan). */
    enum class Source {
        FIRST_SENTENCE, REPAIR, LETTERS, HISTORY_PICK, TYPING_PRED, SECOND_SENTENCE, RUNNER_UP, FIRST_WORD,
        LONG_WORD_PRED, WHOLE_WORD, ALT_SENTENCE, TAIL_FIRST, OWN_PRED, DICT_PRED, RECONVERT, PARTICLE_KANA,
        EXACT_WORD, ENGLISH, SYMBOL, SINGLE_KANJI, TAIL_PRED, KANA, PREFIX, DEFERRED_ALT, LEAD_PREFIX, UNSURE_PREFIX,
        /** A prediction picked again and again for what is typed (Converter.repeatedPrediction). */
        REPEAT_PRED,
        /** Not from [Converter.candidates]: shown right after a commit, before anything is typed ([Converter.nextWords]). */
        NEXT_WORD,
    }
}
