package dev.flickime.engine

import dev.flickime.CursorSlider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/** Regressions for the review findings fixed after 1.52 (each started as a repro of the bug in the review's ReviewReproTest). */
class ReviewFixTest {
    private val assets = File("src/main/assets")
    private fun map(name: String) = RandomAccessFile(File(assets, name), "r").use {
        it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
    }
    private val lm by lazy { LanguageModel(map("lm.bin")) }

    private fun freshConv() = Converter(
        Dictionary(map("dict.bin"), map("conn.bin")),
        Kana.parseTable(File(assets, "en.tsv").readText()),
        Kana.parseTable(File(assets, "symbols.tsv").readText()),
        lm = lm,
        predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet(),
    ).also { it.singleKanji = singleKanjiTable(File(assets, "single_kanji.tsv").readText()) }

    // e1 (kept as it was): ⏎ on short plain kana (rank -1) is learned like a pick. Learning it at weight 1 instead,
    // as the review suggested, lost a plain-kana first place on 4 of the 5 log splits (12/04 test, 12/08 dev / test,
    // 12/09 test, zenz on) and moved no conversion: with live conversion, kana committed as such is what lifts it.
    @Test fun e1_kanaCommittedWithEnterIsLearnedAsAPick() {
        val conv = freshConv()
        CommitLearning.learn(conv, Candidate("きょう", 3, Candidate.Kind.KANA), "きょう", rank = -1)
        assertEquals(2, conv.history.count("きょう", "きょう"))
    }

    // d4: a slip repair picked for いぎす was learned under いぎす, never under いきます
    @Test fun d4_slipRepairLearnedUnderMeantReading() {
        val conv = freshConv()
        val h = conv.history
        val cands = conv.candidates("いぎす")
        val rep = cands.firstOrNull { it.source == Candidate.Source.REPAIR && it.kind == Candidate.Kind.WORD }
        assertNotNull("no slip repair offered for いぎす: ${cands.take(8).map { it.surface }}", rep)
        rep!!
        val rank = cands.indexOf(rep)
        assertEquals("いきます", CommitLearning.learnedReading(conv, rep, "いぎす"))
        val words = CommitLearning.learn(conv, rep, "いぎす", rank = rank, candidates = cands)
        assertEquals(listOf(CommitLearning.Word("いきます", rep.surface)), words)
        assertTrue(h.score("いぎす", rep.surface) <= 0)
        assertEquals(2, h.count("いきます", rep.surface))
        assertTrue(h.score("いきます", rep.surface) > 0)

        // the same surface reached without a repair (typed right) is learned as before
        val conv2 = freshConv()
        val plain = Candidate(rep.surface, 4, Candidate.Kind.WORD)
        CommitLearning.learn(conv2, plain, "いきます", rank = 0)
        assertEquals(2, conv2.history.count("いきます", rep.surface))
        assertEquals(null, CommitLearning.repairedReading(conv2, plain, "いきます"))
    }

    // e2: unknown words found hash collisions in the trigram table (805 of 2,000,000 cheaper than the unknown bigram)
    @Test fun e2_noTrigramHitsForUnknownWords() {
        val rnd = java.util.Random(1)
        var wrong = 0
        val n = 2_000_000
        for (i in 0 until n) {
            val hu = rnd.nextLong(); val hv = rnd.nextLong(); val hw = rnd.nextLong()
            if (lm.costTrigram(hu, hv, hw, -1, -1) < lm.costBigram(hv, -1, hw, -1)) wrong++
        }
        assertEquals(0, wrong)
        // a known word before an unknown one: never cheaper than its bigram back-off either
        val hv = LanguageModel.hash("は", "は")
        val pi = lm.unigramIndex(hv)
        assertTrue(pi >= 0)
        for (i in 0 until 200_000) {
            val hu = rnd.nextLong(); val hw = rnd.nextLong()
            assertTrue(lm.costTrigram(hu, hv, hw, pi, -1) >= lm.costBigram(hv, pi, hw, -1))
        }
        // known trigrams still score as trigrams; the non-indexed cost agrees
        val hu = LanguageModel.hash("私", "わたし")
        val hw = LanguageModel.hash("学生", "がくせい")
        assertEquals(lm.cost(hu, hv, hw), lm.costTrigram(hu, hv, hw, pi, lm.unigramIndex(hw)))
    }

    // s12: a tab in a surface was saved as is and came back cut (foo<TAB>bar -> foo, POS id broken)
    @Test fun s12_tabOrNewlineInSurfaceRefused() {
        val d = UserDictionary()
        assertFalse(d.add("よみ", "foo\tbar"))
        assertFalse(d.add("よみ", "foo\nbar"))
        assertFalse(d.add("よみ", "foo\rbar"))
        assertFalse(d.add("よ\tみ", "foo"))
        assertTrue(d.add("よみ", "foo bar", UserDictionary.PLACE))
        val d2 = UserDictionary()
        d2.load(d.serialize())
        assertEquals(listOf(UserDictionary.Word("よみ", "foo bar", UserDictionary.PLACE)), d2.lookup("よみ"))
    }

    // s11: readings that can never be typed (kanji, full-width letters) were accepted
    @Test fun s11_untypeableReadingsRejected() {
        assertEquals(0, UserDictionary.parse("東京\t東京駅\t名詞").size)
        assertEquals(0, UserDictionary.parse("ＡＢＣ\tABC\t名詞").size)
        assertEquals(0, UserDictionary.parse("とう きょう\t東京\t名詞").size)
        assertEquals(0, UserDictionary.parse("あ".repeat(UserDictionary.MAX_READING + 1) + "\t長い").size)
        // still accepted: hiragana, katakana (turned into hiragana), ー, ASCII letters / digits
        val ok = UserDictionary.parse("とうきょう\t東京\t地名\nフリック\tFlick\tja-JP\nまーち\tMARCH\nabc123\tABC\n")
        assertEquals(listOf("とうきょう", "ふりっく", "まーち", "abc123"), ok.map { it.reading })
        assertTrue(UserDictionary.isTypeableReading("ゔぁー"))
        assertFalse(UserDictionary.isTypeableReading("東京"))
        assertFalse(UserDictionary.isTypeableReading(""))
        // what was saved before loads as it did (load does not apply the typeable check)
        val d = UserDictionary()
        d.load("とうきょう\t東京\t${UserDictionary.PLACE}\nふりっく\tFlick\t${UserDictionary.NOUN}")
        assertEquals(2, d.size)
        assertEquals(UserDictionary.PLACE, d.lookup("とうきょう").single().posId)
    }

    // g8: a word typed capitalised at a sentence start kept that capital everywhere
    @Test fun g8_sentenceStartCapitalNotKept() {
        val g = GlideDecoder(File(assets, "en_words.txt").readLines().filter { it.isNotBlank() })
        g.addUserWord("Yeetz", sentenceStart = true)
        assertTrue("yeetz" in g.complete("yee"))
        assertFalse("Yeetz" in g.complete("yee"))
        // inner capitals are the word's own, also at a sentence start
        g.addUserWord("FlickIME", sentenceStart = true)
        assertTrue("FlickIME" in g.complete("flicki"))
        // typed mid-sentence: the capital is kept
        g.addUserWord("Zorbly")
        assertTrue("Zorbly" in g.complete("zorb"))
        // a user word first seen at a sentence start takes real capitals typed later mid-sentence
        g.addUserWord("Quixotl", sentenceStart = true)
        assertTrue("quixotl" in g.complete("quix"))
        assertTrue(g.respell("Quixotl"))
        assertTrue("Quixotl" in g.complete("quix"))
        assertFalse(g.respell("QUIXOTL"))
        // list words keep the list's spelling
        assertFalse(g.respell("Apple"))
        assertTrue("apple" in g.complete("appl"))

        assertEquals("gonna", GlideDecoder.userForm("Gonna", sentenceStart = true))
        assertEquals("Gonna", GlideDecoder.userForm("Gonna", sentenceStart = false))
        assertEquals("iPhone", GlideDecoder.userForm("iPhone", sentenceStart = true))
        assertTrue(GlideDecoder.startsSentence(""))
        assertTrue(GlideDecoder.startsSentence("Done. "))
        assertTrue(GlideDecoder.startsSentence("Really?\n\""))
        assertFalse(GlideDecoder.startsSentence("I use "))
        assertFalse(GlideDecoder.startsSentence("e.g, "))
    }

    // d5: /quotes followed a shared link's query (…/123?s=46/quotes opens the post), a photo and the home page
    @Test fun d5_quotesOnlyAfterAPost() {
        assertEquals("/quotes", Converter.urlNextWord("見て https://x.com/someone/status/123?s=46&t=abc"))
        assertEquals("?s=46&t=abc".length, Converter.urlQueryLength("見て https://x.com/someone/status/123?s=46&t=abc"))
        assertEquals(null, Converter.urlNextWord("https://x.com/someone/status/123/photo/1"))
        assertEquals(null, Converter.urlNextWord("https://x.com/home"))
    }

    // d7: /quotes came back after it was removed from the bar (block)
    @Test fun d7_removedQuotesStaysAway() {
        val conv = freshConv()
        conv.history.block("/quotes", "/quotes")
        assertTrue(conv.nextWords("https://x.com/someone/status/123").none { it.surface == "/quotes" })
    }

    // f2: KeyboardView anchored the space slider at the last move before the 12dp threshold, so a slow drag jumped
    // two places at once; it is anchored at the press now (KeyboardView.downTimeMs), which moves one place at most
    @Test fun f2_slowSpaceDragStartsOnePlaceAtATime() {
        val s = CursorSlider(baseStepDp = 13f)
        val dt = 8L
        val speed = 40f // dp/s, a slow precise drag
        val down = 0L
        var t = 0L; var x = 0f; var started = false; var first = 0
        while (x < 26f) {
            t += dt; x += speed * dt / 1000f
            if (!started && x >= 12f) { started = true; s.reset(0f, down); first = s.update(x, t) } else if (started) s.update(x, t)
        }
        assertTrue("first update moved $first places", first <= 1)
    }
}
