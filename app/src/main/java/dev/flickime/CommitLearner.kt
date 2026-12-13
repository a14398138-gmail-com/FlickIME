package dev.flickime

import android.content.Context
import android.view.inputmethod.InputConnection
import dev.flickime.engine.Candidate
import dev.flickime.engine.CommitLearning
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
        /** The editor's text before the composition being typed (before its first commit). */
        val compositionContext: String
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
    private val compWords = ArrayList<CommitLearning.Word>()
    /** The last word of the previous composition (what the next one may follow), and of the one right before this one. */
    private var lastWord: CommitLearning.Word? = null
    private var before: CommitLearning.Word? = null

    /** The composition was dropped (or the field closed): its words are not learned as pairs. */
    fun clearPairs() { compWords.clear(); lastWord = null; before = null; Engine.converter?.leftWord = null }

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
                .apply { if (c.logId > 0) put("ref_id", c.logId).put("ref_comp", c.logComp) }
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
                .apply {
                    if (old.logId > 0) put("ref_id", old.logId).put("ref_comp", old.logComp)
                    if (by.logId > 0) put("by_id", by.logId).put("by_comp", by.logComp)
                }
                .put("committed", old.text)
                .put("reading", old.reading)
                .put("retyped", by.text)
                .put("retyped_reading", by.reading)
                .put("unlearned", true)
                .put("app", host.appPackage))
        }
    })

    /**
     * (5) Called on ⌫ with nothing being composed, before the key is sent. Returns whether it took part of a commit
     * the corrections follow: the run then ends in "correction" lines, so it is no "text_delete" (TextDeleteRun).
     */
    fun trackCorrection(chars: Int = 1): Boolean {
        val n = corrections.tailLength
        var before = if (n > 0) host.inputConnection?.getTextBeforeCursor(n, 0)?.toString().orEmpty() else ""
        var left = chars
        var hit = false
        while (left > 0) {
            if (corrections.backspace(before)) hit = true
            val w = if (before.length >= 2 && Character.isSurrogatePair(before[before.length - 2], before.last())) 2 else 1
            before = before.dropLast(w)
            left -= w
        }
        return hit
    }

    /**
     * Learns what committing [c] (picked at [rank] of [candidates]; -1 = the kana with ⏎) for [consumedReading]
     * teaches, and returns the record the corrections can take it back with. Call [track] after logging the commit.
     */
    fun learn(c: Candidate, consumedReading: String, rank: Int, candidates: List<Candidate>, ts: Long): CorrectionTracker.Commit {
        // learned under the predicted word's own reading (or a slip repair's meant one), so that is what a retyped
        // reading is compared with; looked up before learning changes the history
        val learnedReading = Engine.converter?.let { CommitLearning.learnedReading(it, c, consumedReading) }
            ?: if (c.kind == Candidate.Kind.PREDICTION && c.fullReading != null) c.fullReading else consumedReading
        val undo = learnFrom(c, consumedReading, rank, candidates)
        return CorrectionTracker.Commit(learnedReading, c.surface, undo, ts)
    }

    /** Follows [entry] for corrections (it is in front of the cursor now). */
    fun track(entry: CorrectionTracker.Commit) = corrections.committed(entry) { textAroundCursor() }

    /** The composition is done: the word built from its parts and the word pairs ([entry]: its last commit). */
    fun compositionDone(entry: CorrectionTracker.Commit?) {
        val added = finishCompound()
        if (entry != null) { entry.dictWord = added; learnPairs(entry.undo) } else clearPairs()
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
        // the first commit of a composition: does it follow the previous composition with nothing in between?
        if (compWords.isEmpty()) {
            val ctx = host.compositionContext
            before = lastWord?.takeIf { ctx.isNotEmpty() && ctx.endsWith(it.surface) }
        }
        compWords.addAll(CommitLearning.learn(conv, c, consumedReading, rank, candidates, undo))
        // what the rest of this composition, or the next one, follows (the converter's n-gram left context)
        conv.leftWord = compWords.lastOrNull() ?: lastWord
        historyDirty = true
        return undo
    }

    private fun learnPairs(undo: UserHistory.Undo) {
        val conv = Engine.converter ?: return
        CommitLearning.learnPairs(conv, compWords, undo, before)
        lastWord = compWords.lastOrNull()
        conv.leftWord = lastWord
        before = null
        compWords.clear()
    }

    /** Saves the history if it changed (off the main thread). */
    fun saveHistory() {
        if (!historyDirty) return
        historyDirty = false
        val h = Engine.converter?.history ?: return
        val ctx = host.context
        // serialized on io as well, in order with the other writes there: a snapshot taken here before the one-off
        // clean-up ran (HistoryCleanup, queued on io) could otherwise be written after it and bring back what it took out
        host.io.execute { HistoryStore.save(ctx, h.serialize()) }
    }
}
