package dev.flickime

/**
 * Where deleting and moving stop in committed text: punctuation, brackets and line breaks (azooKey's smoothDelete /
 * smartMoveCursor). Pure logic on the text around the cursor, so it can be tested without an editor.
 */
object DeleteStops {
    /** The characters a run of ⌫ pauses in front of, and a "to the stop" delete / jump goes up to. */
    const val STOPS = "、。，．,.！？!?…‥「」『』（）()【】\n"

    fun isStop(c: Char) = STOPS.indexOf(c) >= 0

    /**
     * ⌫ is about to delete the last character of [before] (the text before the cursor): should a run of ⌫ pause
     * after it? It does when the next character to go is a stop and this one is not, so a held ⌫ takes a clause or a
     * sentence at a time (the stops right after each other are deleted in one go).
     */
    fun pausesAfter(before: CharSequence): Boolean {
        val n = before.length
        if (n < 2) return false
        val last = before[n - 1]
        val del = if (n >= 2 && Character.isLowSurrogate(last) && Character.isHighSurrogate(before[n - 2])) 2 else 1
        if (n - del < 1) return false
        return !isStop(last) && isStop(before[n - del - 1])
    }

    /**
     * How many characters before the cursor a "delete to the stop" takes: the stops right before the cursor (a
     * sentence's 。), then everything back to the previous stop, which stays. [before] is the text before the cursor;
     * with no stop in it, all of it.
     */
    fun backToStop(before: CharSequence): Int {
        var i = before.length
        while (i > 0 && isStop(before[i - 1])) i--
        while (i > 0 && !isStop(before[i - 1])) i--
        return before.length - i
    }

    /** How many characters after the cursor a jump forward passes: to the next stop, and past the stops there. */
    fun forwardToStop(after: CharSequence): Int {
        var i = 0
        while (i < after.length && !isStop(after[i])) i++
        while (i < after.length && isStop(after[i]) && after[i] != '\n') i++
        // a line break is crossed alone: the cursor lands at the start of the next line
        if (i < after.length && after[i] == '\n' && (i == 0 || after[i - 1] != '\n')) i++
        return i
    }
}
