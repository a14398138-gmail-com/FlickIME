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
}
