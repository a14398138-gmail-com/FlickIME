package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionTrackerTest {
    /** The editor's text and a clock, driven the way the service drives the tracker. */
    private class Editor {
        val h = UserHistory()
        val text = StringBuilder()
        val reverted = ArrayList<String>()
        val deleted = ArrayList<Triple<String, Int, Int>>()   // (commit, deleted, deleted before)
        val retyped = ArrayList<Pair<String, String>>()
        var now = 1_000_000L
        val t = CorrectionTracker(object : CorrectionTracker.Sink {
            override fun revert(c: CorrectionTracker.Commit) { h.revert(c.undo); reverted.add(c.text) }
            override fun deleted(c: CorrectionTracker.Commit, deletedBefore: Int, commitsInRun: Int) { deleted.add(Triple(c.text, c.deleted, deletedBefore)) }
            override fun retyped(old: CorrectionTracker.Commit, by: CorrectionTracker.Commit) { retyped.add(old.text to by.text) }
        })

        fun commit(reading: String, surface: String, learn: Boolean = true): CorrectionTracker.Commit {
            now += 2000
            text.append(surface)
            val undo = UserHistory.Undo()
            if (learn) h.learn(reading, surface, undo = undo)
            return CorrectionTracker.Commit(reading, surface, undo, now).also { c -> t.committed(c) { text.toString() } }
        }
        fun type(s: String) { text.append(s); t.typed(s) }
        fun backspace(times: Int = 1) = repeat(times) {
            t.backspace(text.takeLast(t.tailLength).toString())
            val n = if (text.length >= 2 && Character.isLowSurrogate(text.last())) 2 else 1
            text.setLength(maxOf(0, text.length - n))
        }
        /** Text removed without ⌫ (selected and deleted, the app cleared it). */
        fun clear() { text.setLength(0) }
        fun learned(reading: String, surface: String) = h.count(reading, surface)
    }

    @Test fun lastCommitDeletedIsTakenBack() {
        val e = Editor()
        e.commit("じょうりゅう", "上流")
        e.backspace(1)          // half of it
        e.t.endRun()
        assertEquals(0, e.learned("じょうりゅう", "上流"))
        assertEquals(listOf(Triple("上流", 1, 0)), e.deleted)
    }

    @Test fun anUndoneRunTakesNothingBack() {
        // 上流対策 ⌫⌫⌫⌫, then 元に戻す: both commits stay learned, and a later ⌫ counts from zero again
        val e = Editor()
        e.commit("じょうりゅう", "上流")
        val c = e.commit("たいさく", "対策")
        val learnedBefore = e.learned("じょうりゅう", "上流") to e.learned("たいさく", "対策")
        e.backspace(4)
        e.t.abandonRun()
        e.type("上流対策")
        e.t.endRun()
        assertTrue(learnedBefore.first > 0)
        assertEquals(learnedBefore, e.learned("じょうりゅう", "上流") to e.learned("たいさく", "対策"))
        assertTrue(e.reverted.isEmpty())
        assertEquals(0, c.deleted)
    }

    @Test fun deletingBackIntoEarlierCommits() {
        // 上流対策 ⌫⌫⌫⌫ → 蒸留: both commits are taken back (before, only 対策 was)
        val e = Editor()
        e.commit("じょうりゅう", "上流")
        e.commit("たいさく", "対策")
        e.backspace(4)
        e.t.endRun()
        assertEquals(0, e.learned("じょうりゅう", "上流"))
        assertEquals(0, e.learned("たいさく", "対策"))
        assertEquals(listOf(Triple("対策", 2, 2), Triple("上流", 2, 0)), e.deleted)
    }

    @Test fun deletingThroughSpacesAndLetters() {
        // a space / letters typed after the commit (or after switching to the English keyboard)
        val e = Editor()
        e.commit("ぽこ", "poko")
        e.type(" ")
        e.type("X")
        e.backspace(6)
        e.t.endRun()
        assertEquals(0, e.learned("ぽこ", "poko"))
    }

    @Test fun composingAndDroppingItKeepsTracking() {
        // typing kana and deleting it again never reaches the editor's committed text
        val e = Editor()
        e.commit("かち", "価値")
        e.t.endRun()            // onText (a kana typed, then deleted inside the composition)
        e.backspace(2)
        e.t.endRun()
        assertEquals(0, e.learned("かち", "価値"))
    }

    @Test fun deletingLessThanHalfKeepsIt() {
        val e = Editor()
        e.commit("とうきょうと", "東京都")
        e.backspace(1)
        e.t.endRun()
        assertEquals(2, e.learned("とうきょうと", "東京都"))
        // what is left is plain text now: deleting it later is editing, not a correction
        e.backspace(2)
        e.t.endRun()
        assertEquals(2, e.learned("とうきょうと", "東京都"))
    }

    @Test fun longDeletionIsThrowingTextAway() {
        val e = Editor()
        val words = listOf("きょう" to "今日", "は" to "は", "いい" to "いい", "てんき" to "天気", "です" to "です")
        for ((r, s) in words) e.commit(r, s)
        e.backspace(e.text.length)
        e.t.endRun()
        for ((r, s) in words) assertEquals(2, e.learned(r, s))
        // …but typing one of the readings again with another conversion still corrects it
        e.commit("てんき", "転機")
        assertEquals(0, e.learned("てんき", "天気"))
        assertEquals(listOf("天気" to "転機"), e.retyped)
    }

    @Test fun cursorMovedElsewhereStopsTracking() {
        val e = Editor()
        e.commit("かいぎ", "会議")
        e.text.append("ほかの文")   // the cursor is somewhere else now
        e.backspace(3)
        e.t.endRun()
        assertEquals(2, e.learned("かいぎ", "会議"))
    }

    @Test fun surrogatePairIsOneDeletion() {
        val e = Editor()
        e.commit("にこ", "😊")
        e.backspace(1)
        e.t.endRun()
        assertEquals(0, e.learned("にこ", "😊"))
    }

    @Test fun sameReadingTypedAgain() {
        // はい回 was removed without ⌫ being seen, then はいかい → 徘徊
        val e = Editor()
        e.commit("はいかい", "はい回")
        e.clear()
        e.commit("はいかい", "徘徊")
        assertEquals(0, e.learned("はいかい", "はい回"))
        assertEquals(2, e.learned("はいかい", "徘徊"))
        assertEquals(listOf("はい回" to "徘徊"), e.retyped)
    }

    @Test fun longerReadingReplacedByItsStart() {
        val e = Editor()
        e.commit("いやなんだけど", "嫌なんだけど")
        e.clear()
        e.commit("いや", "いや")
        assertEquals(0, e.learned("いやなんだけど", "嫌なんだけど"))

        val f = Editor()
        f.commit("じょうりゅうたいさくとかいって", "上流対策とか言って")
        f.clear()
        f.commit("じょうりゅう", "蒸留")
        assertEquals(0, f.learned("じょうりゅうたいさくとかいって", "上流対策とか言って"))
    }

    @Test fun rewriteWithTheSameConversionIsNotACorrection() {
        val e = Editor()
        e.commit("ひくくてもいけるかも", "低くてもいけるかも")
        e.clear()
        e.commit("ひくくても", "低くても")
        assertEquals(2, e.learned("ひくくてもいけるかも", "低くてもいけるかも"))
        assertTrue(e.retyped.isEmpty())
    }

    @Test fun bothWordsStillThereIsNotACorrection() {
        // 橋 と 箸: the same reading twice, both kept
        val e = Editor()
        e.commit("はし", "橋")
        e.type("と")
        e.commit("はし", "箸")
        assertEquals(2, e.learned("はし", "橋"))
    }

    @Test fun retypedOnlySoon() {
        val e = Editor()
        e.commit("はいかい", "はい回")
        e.clear()
        e.now += CorrectionTracker.RECENT_MS
        e.commit("はいかい", "徘徊")
        assertEquals(2, e.learned("はいかい", "はい回"))
    }

    @Test fun forcedKanaDoesNotCorrect() {
        // a long kana commit teaches nothing (cursor moved): it does not take back what came before
        val e = Editor()
        e.commit("はやさ", "速さ")
        e.clear()
        e.commit("はやさがすこしずつ", "はやさがすこしずつ", learn = false)
        assertEquals(2, e.learned("はやさ", "速さ"))
    }

    @Test fun finishForgetsEverything() {
        val e = Editor()
        e.commit("はいかい", "はい回")
        e.t.finish()            // the message was sent
        e.clear()
        e.commit("はいかい", "徘徊")
        assertEquals(2, e.learned("はいかい", "はい回"))
    }

    @Test fun replacesRule() {
        fun c(r: String, s: String) = CorrectionTracker.Commit(r, s, UserHistory.Undo(), 0)
        assertTrue(CorrectionTracker.replaces(c("しょくいんさんに", "食院さんに"), c("しょくいん", "職員")))
        assertTrue(CorrectionTracker.replaces(c("じぇ", "地ぇ"), c("じぇみに", "Gemini")))
        assertTrue(CorrectionTracker.replaces(c("で", "出"), c("で", "で")))
        assertFalse(CorrectionTracker.replaces(c("とうきょう", "東京"), c("とうきょうと", "東京都")))
        assertFalse(CorrectionTracker.replaces(c("こと", "こと"), c("ことは", "ことは")))
        // a one-char reading only counts when it is the same reading
        assertFalse(CorrectionTracker.replaces(c("と", "都"), c("とうきょう", "東京")))
    }

    @Test fun revertKeepsWhatLaterCommitsTaught() {
        // taking back an earlier commit after a later one taught the same word: the later one stays
        val h = UserHistory()
        val first = UserHistory.Undo(); val second = UserHistory.Undo()
        h.learn("かんじ", "漢字", undo = first)
        h.learn("かんじ", "漢字", undo = second)
        h.revert(first)
        assertEquals(2, h.count("かんじ", "漢字"))
        h.revert(second)
        assertEquals(0, h.count("かんじ", "漢字"))
    }
}
