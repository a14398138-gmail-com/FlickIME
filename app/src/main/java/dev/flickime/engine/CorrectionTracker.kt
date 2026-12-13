package dev.flickime.engine

/**
 * Works out which commits the user takes back, so what they taught can be undone.
 *
 * - ⌫: it follows the text the keyboard put in front of the cursor (commits, and spaces / letters typed
 *   between them), so a deletion is matched to the commit it removes even after more was typed behind it
 *   (上流 対策 ⌫⌫⌫⌫ → both). When a run of ⌫ ends, every commit it removed at least half of is taken back,
 *   unless the run removed more than [MAX_PER_RUN] commits: that is throwing text away, not fixing a word.
 * - typed again: a word replaced without the ⌫ being seen here (selected and deleted, a run that was too
 *   long) is caught when the same reading is committed again soon with a different conversion
 *   (はい回 → 徘徊, 嫌なんだけど → いや). A rewrite that converts the shared part the same way is not a
 *   correction (低くてもいけるかも → 低くても).
 *
 * Pure Kotlin: the service passes the editor's text in; the [Sink] undoes and logs.
 */
class CorrectionTracker(private val sink: Sink) {
    interface Sink {
        /** Take back what [c] taught. */
        fun revert(c: Commit)
        /** A run of ⌫ ended that deleted [Commit.deleted] chars of [c] and [deletedBefore] more in front of it. */
        fun deleted(c: Commit, deletedBefore: Int, commitsInRun: Int)
        /** [old] was taken back because [by] has the same reading. */
        fun retyped(old: Commit, by: Commit)
    }

    /** One commit that taught something: [reading] is what it was learned under (a prediction's full reading). */
    class Commit(val reading: String, val text: String, val undo: UserHistory.Undo, val ts: Long) {
        /** A word the commit added to the user dictionary (a compound built from parts). */
        var dictWord: Pair<String, String>? = null
        /** The `id` and `comp` of its commit line in the log (0: not logged). */
        var logId = 0L
        var logComp = 0L
        var reverted = false
            private set
        /** Chars of [text] deleted from its end by ⌫. */
        var deleted = 0
            private set
        /** A run of ⌫ that only took part of it kept it: typing the reading again later is not a correction. */
        private var kept = false

        internal fun markReverted() { reverted = true }
        internal fun addDeleted(n: Int) { deleted += n }
        internal fun markKept() { kept = true }
        internal val isKept get() = kept
    }

    /** Text right in front of the cursor, oldest first; [commit] is null for other typed text. */
    private class Piece(var text: String, val commit: Commit?)

    private val tail = ArrayList<Piece>()
    /** Commits touched by the current run of ⌫, in the order they were reached. */
    private val run = LinkedHashSet<Commit>()
    /** Chars deleted in front of each commit after it was gone completely. */
    private val before = LinkedHashMap<Commit, Int>()
    /** Chars the current run deleted from each commit (taken back again by [abandonRun]). */
    private val runDeleted = LinkedHashMap<Commit, Int>()
    private val recent = ArrayDeque<Commit>()

    /** How many chars of the editor's text before the cursor [backspace] needs. */
    val tailLength: Int get() = tail.sumOf { it.text.length }

    /**
     * [c] was just committed (its text is in front of the cursor now). [around] gives the editor's text around
     * the cursor; it is only asked for when an earlier commit may have been replaced.
     */
    fun committed(c: Commit, around: () -> String) {
        endRun()
        if (!c.undo.isEmpty) checkRetyped(c, around)
        tail.add(Piece(c.text, c))
        recent.addLast(c)
        while (recent.size > MAX_RECENT) recent.removeFirst()
        trim()
    }

    /** Text the keyboard put in front of the cursor that teaches nothing (a space, letters, a commit in a private field). */
    fun typed(text: String) {
        endRun()
        if (text.isEmpty() || tail.isEmpty()) return
        val last = tail.last()
        if (last.commit == null) last.text += text else tail.add(Piece(text, null))
        trim()
    }

    /**
     * ⌫ with nothing being composed, before the key is sent. [textBefore]: the editor's text before the cursor.
     * Returns whether it took a character of a commit (the run then reports that commit to [Sink.deleted]).
     */
    fun backspace(textBefore: String): Boolean {
        resync(textBefore)
        val p = tail.lastOrNull()
        val n = when {
            p == null -> 1
            p.text.length >= 2 && Character.isLowSurrogate(p.text.last()) && Character.isHighSurrogate(p.text[p.text.length - 2]) -> 2
            else -> 1
        }
        for (e in before.entries) e.setValue(e.value + n)
        if (p == null) return false
        p.text = p.text.dropLast(n)
        p.commit?.let { it.addDeleted(n); run.add(it); runDeleted[it] = (runDeleted[it] ?: 0) + n }
        if (p.text.isEmpty()) {
            tail.removeAt(tail.size - 1)
            p.commit?.let { before[it] = 0 }
        }
        return p.commit != null
    }

    /** Anything but ⌫: a run of ⌫ is over, decide what it took back. */
    fun endRun() {
        if (run.isEmpty()) return
        val wrong = run.filter { !it.reverted && it.deleted * 2 >= it.text.length }
        if (wrong.size <= MAX_PER_RUN) wrong.forEach(::revert)
        for (c in run) {
            if (c.deleted * 2 < c.text.length) c.markKept()
            sink.deleted(c, before[c] ?: 0, wrong.size)
        }
        // what is left of a partly deleted commit stays as plain text
        for (i in tail.indices) {
            val c = tail[i].commit
            if (c != null && c in run) tail[i] = Piece(tail[i].text, null)
        }
        run.clear(); before.clear(); runDeleted.clear()
    }

    /**
     * The run of ⌫ was undone (its text put back): it took nothing back. What it deleted counts no more; the commits
     * it emptied are plain text from here on.
     */
    fun abandonRun() {
        for ((c, n) in runDeleted) c.addDeleted(-n)
        run.clear(); before.clear(); runDeleted.clear()
    }

    /** The field is left (or the text was sent): nothing here can be corrected any more. */
    fun finish() {
        endRun()
        tail.clear(); recent.clear()
    }

    private fun revert(c: Commit) {
        c.markReverted()
        sink.revert(c)
    }

    /** Keeps only the pieces that are still right in front of the cursor. */
    private fun resync(textBefore: String) {
        val s = StringBuilder()
        var ok = 0
        for (i in tail.indices.reversed()) {
            s.insert(0, tail[i].text)
            if (textBefore.endsWith(s)) ok = tail.size - i else break
        }
        repeat(tail.size - ok) { tail.removeAt(0) }
    }

    private fun trim() {
        var len = tailLength
        while (tail.size > 1 && len > MAX_TAIL_CHARS) len -= tail.removeAt(0).text.length
    }

    private fun checkRetyped(c: Commit, around: () -> String) {
        var text: String? = null
        for (old in recent) {
            if (old.reverted || old.isKept || old.undo.isEmpty || c.ts - old.ts > RECENT_MS) continue
            if (!replaces(old, c)) continue
            // still in the text (the tail may be out of date when text went away without ⌫): two words, not a correction
            val t = text ?: around().also { text = it }
            if (old.text in t) continue
            revert(old)
            sink.retyped(old, c)
        }
    }

    companion object {
        /** A run of ⌫ that removes more commits than this is throwing text away (corrections seen so far reach 4). */
        const val MAX_PER_RUN = 4
        const val MAX_TAIL_CHARS = 100
        const val MAX_RECENT = 16
        /** How soon the same reading has to come back to count as a correction. */
        const val RECENT_MS = 60_000L

        /**
         * Does [new] replace [old]? Same reading, or one reading starts with the other (2+ chars), and the shared
         * part is not converted the same way: 上流対策とか言って → 蒸留, はい回 → 徘徊, 嫌なんだけど → いや;
         * not 低くてもいけるかも → 低くても or 東京 → 東京都.
         */
        fun replaces(old: Commit, new: Commit): Boolean {
            if (old.text == new.text) return false
            if (old.reading == new.reading) return true
            val (short, long) = if (old.reading.length < new.reading.length) old to new else new to old
            if (short.reading.length < 2 || !long.reading.startsWith(short.reading)) return false
            return !long.text.startsWith(short.text)
        }
    }
}
