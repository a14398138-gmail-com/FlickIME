package dev.flickime

import android.content.Context
import android.view.inputmethod.InputConnection
import dev.flickime.engine.Candidate
import dev.flickime.engine.CorrectionTracker
import dev.flickime.engine.UserHistory
import org.json.JSONObject
import java.util.concurrent.Executor

/**
 * What commits teach the converter, and taking it back when the user corrects them: (1)(3) learning from each
 * commit, word pairs at the end of a composition, a word built from several partial commits (added to the
 * user dictionary), (5) the [CorrectionTracker] that undoes it, and saving the history.
 */
class CommitLearner(private val host: Host) {
    /** What the learner needs from the keyboard service. */
    interface Host {
        val context: Context
        /** File I/O thread. */
        val io: Executor
        val inputConnection: InputConnection?
        /** A password field or one that asked for no learning: nothing is learned or logged. */
        val isPrivate: Boolean
        /** The package of the app being typed into (logged with each line). */
        val appPackage: String
        /** Appends a line to the commit log (when logging is on). */
        fun log(ev: JSONObject)
    }

    /** The history changed since it was last saved. */
    var historyDirty = false

    // A word assembled from several partial commits of one reading (e.g. 思想史 + 学).
    // If the result was not among the candidates, it is added to the user dictionary.
    private var compReading: String? = null
    private val compSurface = StringBuilder()
    private var compSegments = 0
    private var compOffered: Set<String> = emptySet()
    private var compAllWords = true

    fun resetCompound() {
        compReading = null; compSurface.setLength(0); compSegments = 0; compOffered = emptySet(); compAllWords = true
    }

    /** [c] was committed from the reading [full]; [candidates] are what the bar offered for it. */
    fun trackCompound(full: String, c: Candidate, candidates: List<Candidate>) {
        if (compReading == null) {
            compReading = full
            compOffered = candidates.filter { it.consumed == full.length }.map { it.surface }.toSet()
        }
        compSurface.append(c.surface)
        compSegments++
        // plain kana or whole-sentence picks are not "words the user built"
        if (c.kind == Candidate.Kind.KANA || c.kind == Candidate.Kind.SENTENCE) compAllWords = false
    }

    private fun finishCompound(): Pair<String, String>? {
        val r = compReading; val s = compSurface.toString(); val n = compSegments; val words = compAllWords
        resetCompound()
        if (r == null || n < 2 || !words || host.isPrivate || s in compOffered) return null
        if (r.length > 12 || s.length > 16 || s == r) return null
        val conv = Engine.converter ?: return null
        if (conv.userDict.add(r, s)) {
            saveUserDict()
            return r to s
        }
        return null
    }

    private fun saveUserDict() {
        val text = Engine.converter?.userDict?.serialize() ?: return
        val ctx = host.context
        host.io.execute { UserDictStore.save(ctx, text) }
    }

    /** Words committed so far in the current composition; adjacent pairs are learned at its end. */
    private val compWords = ArrayList<String>()

    /** The composition was dropped: its words are not learned as pairs. */
    fun clearPairs() = compWords.clear()

    /** (5) Which commits the user deletes or types again: what they taught is taken back. */
    val corrections = CorrectionTracker(object : CorrectionTracker.Sink {
        override fun revert(c: CorrectionTracker.Commit) {
            val conv = Engine.converter ?: return
            conv.history.revert(c.undo)
            c.dictWord?.let { (r, s) -> if (conv.userDict.remove(r, s)) saveUserDict() }
            historyDirty = true
        }

        override fun deleted(c: CorrectionTracker.Commit, deletedBefore: Int, commitsInRun: Int) {
            if (host.isPrivate || !Prefs.loggingEnabled(host.context)) return
            host.log(JSONObject()
                .put("type", "correction")
                .put("ts", System.currentTimeMillis())
                .put("ref", c.ts)
                .put("committed", c.text)
                .put("deleted", c.text.takeLast(c.deleted))
                .put("deleted_before", deletedBefore)
                .put("unlearned", c.reverted)
                .put("run", commitsInRun)
                .put("app", host.appPackage))
        }

        override fun retyped(old: CorrectionTracker.Commit, by: CorrectionTracker.Commit) {
            if (host.isPrivate || !Prefs.loggingEnabled(host.context)) return
            host.log(JSONObject()
                .put("type", "retype")
                .put("ts", System.currentTimeMillis())
                .put("ref", old.ts)
                .put("committed", old.text)
                .put("reading", old.reading)
                .put("retyped", by.text)
                .put("retyped_reading", by.reading)
                .put("unlearned", true)
                .put("app", host.appPackage))
        }
    })

    /** (5) Called on ⌫ with nothing being composed, before the key is sent. */
    fun trackCorrection() {
        val n = corrections.tailLength
        val before = if (n > 0) host.inputConnection?.getTextBeforeCursor(n, 0)?.toString().orEmpty() else ""
        corrections.backspace(before)
    }

    /**
     * Learns what committing [c] (picked at [rank] of [candidates]; -1 = the kana with ⏎) for [consumedReading]
     * teaches, and returns the record the corrections can take it back with. Call [track] after logging the commit.
     */
    fun learn(c: Candidate, consumedReading: String, rank: Int, candidates: List<Candidate>, ts: Long): CorrectionTracker.Commit {
        val undo = learnFrom(c, consumedReading, rank, candidates)
        // learned under the predicted word's own reading, so that is what a retyped reading is compared with
        val learnedReading = if (c.kind == Candidate.Kind.PREDICTION && c.fullReading != null) c.fullReading else consumedReading
        return CorrectionTracker.Commit(learnedReading, c.surface, undo, ts)
    }

    /** Follows [entry] for corrections (it is in front of the cursor now). */
    fun track(entry: CorrectionTracker.Commit) = corrections.committed(entry) { textAroundCursor() }

    /** The composition is done: the word built from its parts and the word pairs ([entry]: its last commit). */
    fun compositionDone(entry: CorrectionTracker.Commit?) {
        val added = finishCompound()
        if (entry != null) { entry.dictWord = added; learnPairs(entry.undo) } else compWords.clear()
    }

    /** The editor's text on both sides of the cursor (to see whether an earlier commit is still there). */
    private fun textAroundCursor(): String {
        val ic = host.inputConnection ?: return ""
        return ic.getTextBeforeCursor(80, 0)?.toString().orEmpty() + "\u0000" + ic.getTextAfterCursor(80, 0)?.toString().orEmpty()
    }

    /** Applies what a commit teaches; returns the undo record. */
    private fun learnFrom(c: Candidate, consumedReading: String, rank: Int, candidates: List<Candidate>): UserHistory.Undo {
        val undo = UserHistory.Undo()
        val conv = Engine.converter ?: return undo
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
            // plain kana committed with ⏎: only short ones mean "I want hiragana here"
            rank < 0 && consumedReading.length > 6 -> Unit
            else -> h.learn(consumedReading, c.surface, undo = undo)
        }
        // (3) a deliberate pick below the top: the top one gets a small penalty
        if (rank >= 1 && c.kind != Candidate.Kind.PREDICTION) {
            val top = candidates.firstOrNull { it.consumed == c.consumed }
            if (top != null && top.surface != c.surface) h.penalize(consumedReading, top.surface, undo)
        }
        compWords.addAll(if (segs != null && c.kind == Candidate.Kind.SENTENCE) sentenceWords(segs, consumedReading, conv) else listOf(c.surface))
        historyDirty = true
        return undo
    }

    /** The words of an accepted sentence that are worth learning (also as word pairs). */
    private fun sentenceWords(segs: List<Pair<Int, String>>, reading: String, conv: dev.flickime.engine.Converter): List<String> {
        val out = ArrayList<String>(segs.size)
        var off = 0
        for ((len, surf) in segs) {
            if (off + len > reading.length) break
            if (conv.worthLearning(reading.substring(off, off + len), surf)) out.add(surf)
            off += len
        }
        return out
    }

    private fun learnPairs(undo: UserHistory.Undo) {
        val h = Engine.converter?.history ?: return
        for (i in 1 until compWords.size) h.learnPair(compWords[i - 1], compWords[i], undo)
        compWords.clear()
    }

    /** Saves the history if it changed (off the main thread). */
    fun saveHistory() {
        if (!historyDirty) return
        historyDirty = false
        val text = Engine.converter?.history?.serialize() ?: return
        val ctx = host.context
        host.io.execute { HistoryStore.save(ctx, text) }
    }
}
