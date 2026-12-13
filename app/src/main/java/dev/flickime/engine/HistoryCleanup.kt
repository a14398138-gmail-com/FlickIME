package dev.flickime.engine

import java.io.File

/**
 * A one-off clean-up of what 1.54 and before learned from whole sentences: a sentence of two words or more was
 * learned as a whole at weight 2 (a deliberate pick's weight), so a one-off ending in a particle (私は, 今日も) became a
 * prediction at once. Since 1.55 such a sentence teaches conversions only ([UserHistory.learnWhole]); this takes the
 * ones already learned out of the prediction annex the same way, and leaves what they teach conversions alone
 * (taking them out of conversions too cost first places in the logs, HANDOFF 1.55).
 */
object HistoryCleanup {
    /** Entries learned this much or less may go; anything committed more often stays. */
    const val MAX_WEIGHT = 2

    /**
     * Is ([reading], [surface]) a phrase ending in a one-kana particle that no dictionary lists as a word (私は, not
     * こんにちは → 今日は)? Plain kana (the user wanted hiragana there) and kana-only surfaces are left alone.
     */
    fun particlePhrase(conv: Converter, reading: String, surface: String): Boolean {
        if (reading.length < 2 || surface.length < 2 || surface == reading) return false
        val last = surface.last()
        if (last !in CommitLearning.PARTICLE_CHARS || reading.last() != last) return false
        if (surface.all { it in 'ぁ'..'ゖ' }) return false
        return !conv.isDictionaryWord(reading, surface)
    }

    /** Takes the particle-ending phrases with [MAX_WEIGHT] or less out of the predictions; returns how many went. */
    fun clean(conv: Converter): Int {
        var n = 0
        for ((r, s, w) in conv.history.predEntries()) {
            if (w in 1..MAX_WEIGHT && particlePhrase(conv, r, s) && conv.history.forgetPrediction(r, s)) n++
        }
        return n
    }

    /**
     * Runs [clean] once: [done] tells whether it already ran. Copies [file] (the saved history, as it is on disk) to
     * [backup] first unless a backup is already there, writes the cleaned history with [save] (also when nothing went
     * but the annex was just rebuilt from a file written before 1.55, so it is kept) and calls [markDone].
     * Returns how many entries went, or -1 when it did not run (already done, or the history did not load: a file
     * on disk with nothing in memory, which the next start tries again).
     */
    fun runOnce(conv: Converter, file: File, backup: File, done: Boolean, save: (String) -> Unit, markDone: () -> Unit): Int {
        if (done) return -1
        if (file.exists() && file.length() > 0 && conv.history.isEmpty()) return -1
        if (file.exists() && !backup.exists()) runCatching { file.copyTo(backup) }.onFailure { return -1 }
        val n = clean(conv)
        if (n > 0 || conv.history.annexMigrated) { save(conv.history.serialize()); conv.history.annexSaved() }
        markDone()
        return n
    }
}
