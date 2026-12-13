package dev.flickime

import dev.flickime.engine.CorrectionTracker
import dev.flickime.engine.LogIds
import dev.flickime.engine.UserHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditLogTest {
    /**
     * The editor, the corrections and the log, driven the way FlickIMEService drives them: a key ends both runs of ⌫
     * (corrections.endRun + flushTextDelete), a commit takes the composition's id and ends it once the reading is used
     * up, a dropped composition logs what was left in that composition and leaves what it showed as plain text.
     */
    private class Session {
        val text = StringBuilder()
        val lines = ArrayList<String>()
        var now = 1_000_000L
        val ids = LogIds(0) { }
        val h = UserHistory()
        val run = TextDeleteRun()
        val t = CorrectionTracker(object : CorrectionTracker.Sink {
            override fun revert(c: CorrectionTracker.Commit) { h.revert(c.undo) }
            override fun deleted(c: CorrectionTracker.Commit, deletedBefore: Int, commitsInRun: Int) {
                lines.add("correction ${c.text} -${c.text.takeLast(c.deleted)}")
            }
            override fun retyped(old: CorrectionTracker.Commit, by: CorrectionTracker.Commit) {}
        })
        val reading = StringBuilder()
        var shown = ""

        /** Another key (or kana typed into the composition): both runs of ⌫ are over. */
        fun key() { t.endRun(); flush() }

        fun compose(r: String, s: String = r) { key(); reading.append(r); shown = s }

        /** Commits [surface] for the first [n] kana of the reading; the rest stays composed, shown as kana. */
        fun commit(surface: String, n: Int = reading.length) {
            t.endRun(); flush()
            now += 2000
            ids.next()
            lines.add("commit $surface comp=${ids.composition}")
            text.append(surface)
            val undo = UserHistory.Undo()
            h.learn(reading.substring(0, n), surface, undo = undo)
            t.committed(CorrectionTracker.Commit(reading.substring(0, n), surface, undo, now)) { text.toString() }
            reading.delete(0, n)
            shown = reading.toString()
            if (reading.isEmpty()) ids.endComposition()
        }

        fun drop(reason: String) {
            flush()
            ComposeDrop.line(reason, reading, shown)?.let { lines.add("compose_drop ${it.reason} ${it.reading} comp=${ids.composition}") }
            text.append(shown)
            reading.setLength(0); shown = ""
            ids.endComposition()
        }

        /** ⌫ with nothing composed. */
        fun backspace(times: Int = 1) = repeat(times) {
            val gone = text.takeLast(1).toString()
            val hit = t.backspace(text.takeLast(t.tailLength).toString())
            run.deleted(gone, TextDeleteRun.Via.BS, hit, now++, text.length)
            text.setLength(text.length - 1)
        }

        fun flush() { run.end()?.let { lines.add("text_delete ${it.deleted} ${it.count} ${it.via}") } }
    }

    @Test fun aDropWithTheReadingLeftIsLoggedInThePartialCommitsComposition() {
        val s = Session()
        s.compose("きょうはあめ", "今日は雨")
        s.commit("今日は", 4)   // ◀ partial commit: あめ stays
        s.drop("selection_moved")
        assertEquals(2, s.lines.size)
        val comp = s.lines[0].substringAfter("comp=")
        assertEquals("commit 今日は comp=$comp", s.lines[0])
        assertEquals("compose_drop selection_moved あめ comp=$comp", s.lines[1])
        // the next composition is another one
        s.compose("くもり")
        s.commit("曇り")
        assertNotEquals(comp, s.lines.last().substringAfter("comp="))
    }

    @Test fun nothingLeftNothingLogged() {
        assertNull(ComposeDrop.line("taken", "", "今日"))
        val s = Session()
        s.compose("あめ", "雨")
        s.commit("雨")
        s.drop("cursor_left")
        assertEquals(listOf("commit 雨 comp=${s.lines[0].substringAfter("comp=")}"), s.lines)
    }

    @Test fun theDropLineKeepsWhatWasShown() {
        val l = ComposeDrop.line("taken", StringBuilder("あめ"), "雨")!!
        assertEquals("taken", l.reason)
        assertEquals("あめ", l.reading)
        assertEquals("雨", l.shown)
        assertEquals(2, l.len)
        assertNull(ComposeDrop.line("restart", "あめ", "")!!.shown)
    }

    @Test fun backspaceAfterADropIsATextDelete() {
        val s = Session()
        s.compose("きょうはあめ", "今日は雨")
        s.commit("今日は", 4)
        s.drop("taken")
        s.lines.clear()
        s.backspace(2)   // あめ, left by the dropped composition: no commit the corrections follow
        s.key()
        assertEquals(listOf("text_delete あめ 2 bs"), s.lines)
        assertEquals("今日は", s.text.toString())
    }

    @Test fun deletingTheLastCommitIsOnlyACorrection() {
        val s = Session()
        s.compose("あめ", "雨")
        s.commit("雨")
        s.lines.clear()
        s.backspace()
        s.key()
        assertEquals(listOf("correction 雨 -雨"), s.lines)
    }

    @Test fun aRunThatReachesACommitIsLeftToTheCorrections() {
        val s = Session()
        s.compose("あめ", "雨")
        s.commit("雨")
        s.text.append("!"); s.t.typed("!")   // a letter typed after it: followed, but no commit
        s.lines.clear()
        s.backspace(2)
        s.key()
        assertEquals(listOf("correction 雨 -雨"), s.lines)
    }

    @Test fun viaSaysWhatDeleted() {
        val r = TextDeleteRun()
        r.deleted("c", TextDeleteRun.Via.BS, false, 1)
        r.deleted("ab", TextDeleteRun.Via.SEL, false, 2)
        assertEquals("sel", r.end()!!.via)
        r.deleted("、まで", TextDeleteRun.Via.STOP, false, 3)
        assertEquals("stop", r.end()!!.via)
        r.deleted("た", TextDeleteRun.Via.STOP, false, 4)
        r.deleted("し", TextDeleteRun.Via.BS, false, 5)
        assertEquals("bs", r.end()!!.via)
    }

    @Test fun oneLinePerRunInTextOrderFromItsStart() {
        val r = TextDeleteRun()
        assertNull(r.end())
        r.deleted("c", TextDeleteRun.Via.BS, false, 10)
        r.deleted("😀", TextDeleteRun.Via.BS, false, 20)
        r.deleted("", TextDeleteRun.Via.BS, false, 30)   // nothing before the cursor
        val l = r.end()!!
        assertEquals("😀c", l.deleted)
        assertEquals(2, l.count)   // code points
        assertEquals(10L, l.ts)
        assertFalse(r.active)
        assertNull(r.end())
    }

    @Test fun undoForgetsTheRun() {
        val r = TextDeleteRun()
        r.deleted("abcd", TextDeleteRun.Via.STOP, false, 1)
        r.discard()
        assertFalse(r.active)
        assertNull(r.end())
        // a correction in a run keeps the whole run out of the text_delete lines, and ends with it
        r.deleted("x", TextDeleteRun.Via.BS, true, 2)
        r.deleted("y", TextDeleteRun.Via.BS, false, 3)
        assertNull(r.end())
        r.deleted("z", TextDeleteRun.Via.BS, false, 4)
        assertEquals("z", r.end()!!.deleted)
    }

    @Test fun aMoveIsOneOperationHoweverFarItGoes() {
        val m = MoveRun()
        assertNull(m.take())
        // きょうはあめ (6): ◀ twice, from the whole reading
        m.moved(6, 50)
        m.moved(5, 60)
        var t = m.take()!!
        assertEquals(6, t.from)
        assertEquals(2, t.ops)
        assertEquals(50L, t.ts)
        assertFalse(m.active)
        // one slide that moves 5 places, then a tap: two operations
        m.slide(true)
        for (p in 10 downTo 6) m.moved(p, 70L + p)
        m.slide(false)
        m.moved(5, 90)
        t = m.take()!!
        assertEquals(10, t.from)
        assertEquals(2, t.ops)
        // a slide that moved nothing is no operation, and starts no run
        m.slide(true)
        m.slide(false)
        assertNull(m.take())
        // taken while a slide is still going: what it moved counts once, and the rest of it once more
        m.slide(true)
        m.moved(3, 100)
        assertEquals(1, m.take()!!.ops)
        m.moved(2, 110)
        m.slide(false)
        assertEquals(1, m.take()!!.ops)
        m.moved(1, 120)
        m.clear()
        assertNull(m.take())
    }

    @Test fun theRunFollowsItsOwnCursorOnly() {
        val r = TextDeleteRun()
        assertTrue(r.follows(3, 3))   // no run
        r.deleted("c", TextDeleteRun.Via.BS, false, 1, cursor = 10)
        r.deleted("b", TextDeleteRun.Via.BS, false, 2, cursor = 10)   // the editor's report came late
        r.deleted("a", TextDeleteRun.Via.BS, false, 3, cursor = 9)
        for (p in 7..10) assertTrue("$p", r.follows(p, p))
        assertFalse(r.follows(6, 6))   // tapped before it
        assertFalse(r.follows(12, 12))   // tapped after it
        assertFalse(r.follows(7, 9))   // selected text
        assertTrue(r.follows(-1, -1))   // the editor does not say
        r.end()
        // a selection deleted: from its end down to its start
        r.deleted("abc", TextDeleteRun.Via.SEL, false, 4, cursor = 20)
        assertTrue(r.follows(17, 17))
        assertFalse(r.follows(16, 16))
        r.end()
        // where the run began is unknown
        r.deleted("abc", TextDeleteRun.Via.BS, false, 5, cursor = -1)
        assertTrue(r.follows(0, 0))
    }
}
