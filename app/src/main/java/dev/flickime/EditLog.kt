package dev.flickime

/**
 * What the log records about text that goes away without a commit or a correction (from 1.57). Pure Kotlin: the
 * service turns these records into JSON lines (its logEvent writes nothing in a private field or with logging off).
 *
 * - "compose_drop" ([ComposeDrop]): the composition ended with part of its reading still there (the cursor left it,
 *   the app took it, the input restarted...); the editor keeps what it showed as plain text.
 * - "text_delete" ([TextDeleteRun]): a run of ⌫ / ⌫ flicked up in committed text that the corrections do not follow
 *   (what a dropped composition left, a selection, typed letters, a commit a correction already covered).
 */
object ComposeDrop {
    /** [shown]: what the composition showed in the editor (null when it showed nothing); [len]: the reading's length. */
    class Line(val reason: String, val reading: String, val shown: String?, val len: Int)

    /** The line for a composition dropped for [reason] with [reading] left; none when nothing was left. */
    fun line(reason: String, reading: CharSequence, shown: String): Line? =
        if (reading.isEmpty()) null else Line(reason, reading.toString(), shown.ifEmpty { null }, reading.length)
}

/**
 * One run of deletions in committed text (⌫ with nothing composed or at the composition's start, ⌫ flicked up), ended
 * the way a compose_delete run is: by the next other key, input, commit or a dropped composition ([end]), and also when
 * the cursor turns up where the run's own deletions did not put it ([follows]: the user tapped elsewhere), so one line
 * is one stretch of text. It becomes one "text_delete" line unless one of its deletions took a character of a commit the
 * corrections follow: that run is in the log as "correction" lines already. "元に戻す" puts the text back and forgets
 * the run ([discard]).
 */
class TextDeleteRun {
    enum class Via { BS, STOP, SEL }

    /** [deleted]: the text in the order it stood; [count]: its code points; [via]: "sel" / "stop" / "bs". */
    class Line(val ts: Long, val deleted: String, val count: Int, val via: String)

    private val text = StringBuilder()
    private var ts = 0L
    /** Where the cursor (a selection: its end) was before the first deletion, -1 = unknown. */
    private var from = -1
    private var on = false
    private var sel = false
    private var stop = false
    private var bs = false
    private var correction = false

    /** Something was deleted since the run began. */
    val active: Boolean get() = on

    /**
     * [deleted] went from right before the cursor (in front of what the run deleted so far), or was the selection
     * ([Via.SEL]). [correction]: it took part of a commit the corrections follow. [now]: when. [cursor]: the editor's
     * cursor before it (for a selection, the selection's end; -1 = unknown), read only for the run's first deletion.
     */
    fun deleted(deleted: String, via: Via, correction: Boolean, now: Long, cursor: Int = -1) {
        if (deleted.isEmpty()) return
        if (!on) { on = true; ts = now; from = cursor }
        text.insert(0, deleted)
        when (via) {
            Via.SEL -> sel = true
            Via.STOP -> stop = true
            Via.BS -> bs = true
        }
        if (correction) this.correction = true
    }

    /**
     * The run is over: its line (via "sel" when it deleted a selection, "stop" when it was only ⌫ flicked up, else
     * "bs"), or null when it deleted nothing or a correction covers it.
     */
    fun end(): Line? {
        if (!on) return null
        val line = if (correction) null else {
            val s = text.toString()
            Line(ts, s, s.codePointCount(0, s.length), when {
                sel -> "sel"
                stop && !bs -> "stop"
                else -> "bs"
            })
        }
        discard()
        return line
    }

    /**
     * The editor reports the selection at [start]..[end]: can the run's own deletions have put it there? Any point
     * between where the run began and where all its deletions end can be (the editor's reports come late, after the next
     * ⌫ was sent already); a selection or a cursor outside that stretch cannot. True when the run or the cursor is
     * unknown.
     */
    fun follows(start: Int, end: Int): Boolean =
        !on || from < 0 || start < 0 || start == end && start in from - text.length..from

    /** "元に戻す" put the text back: the run took nothing away. */
    fun discard() {
        text.setLength(0)
        ts = 0L
        from = -1
        on = false; sel = false; stop = false; bs = false; correction = false
    }
}

/**
 * Moves of the cursor or of the composition's boundary, counted by how they were made (from 1.58): "key" (◀▶),
 * "slide" (the space bar slid), "jump" (◀▶ flicked up), "vert" (up / down in the strip), "tap" (a tap inside the
 * composition). The service keeps two: the boundary moves of the composition since its last commit (the commit line's
 * split_moves) and a run of cursor moves with nothing composed (one "cursor_move" line, ended like a text_delete run).
 */
class MoveCounts {
    private val n = LinkedHashMap<String, Int>()
    private var ts = 0L

    val isEmpty: Boolean get() = n.isEmpty()

    fun add(kind: String, now: Long) {
        if (n.isEmpty()) ts = now
        n[kind] = (n[kind] ?: 0) + 1
    }

    /** The counts so far (kinds in the order first made) and when the first came, or null; starts over. */
    fun take(): Pair<Long, Map<String, Int>>? {
        if (n.isEmpty()) return null
        val r = ts to LinkedHashMap(n)
        clear()
        return r
    }

    fun clear() { n.clear(); ts = 0L }
}
