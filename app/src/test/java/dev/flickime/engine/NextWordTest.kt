package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/** Next-word (zero query) predictions right after a commit: [UserHistory.learnNext] and [Converter.nextWords]. */
class NextWordTest {
    private val assets = File("src/main/assets")
    private fun map(name: String) = RandomAccessFile(File(assets, name), "r").use {
        it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
    }

    private fun freshConv() = Converter(
        Dictionary(map("dict.bin"), map("conn.bin")),
        Kana.parseTable(File(assets, "en.tsv").readText()),
        Kana.parseTable(File(assets, "symbols.tsv").readText()),
        lm = LanguageModel(map("lm.bin")),
        predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet(),
    ).also { it.config = it.config.copy(nextWordPredictions = true); it.config = it.config.copy(nextWordMinCount = 1); it.config = it.config.copy(nextWordFilter = 1) }

    @Test fun nextsAreOrderedByCountThenRecency() {
        val h = UserHistory()
        h.learnNext("今日", "てんき", "天気")
        h.learnNext("今日", "あめ", "雨")
        h.learnNext("今日", "ゆき", "雪")
        h.learnNext("今日", "ゆき", "雪")
        assertEquals(listOf("雪", "雨", "天気"), h.nexts("今日").map { it.second })
        assertEquals(2, h.next("今日", "ゆき", "雪"))
        assertEquals(emptyList<Triple<String, String, Int>>(), h.nexts("明日"))
    }

    @Test fun nextsSurviveSaveAndLoadAndAreForgotten() {
        val h = UserHistory()
        h.learn("てんき", "天気")
        h.learnNext("今日", "てんき", "天気")
        h.learnNext("今日", "あめ", "雨")
        h.learnNext("今日", "あめ", "雨")
        h.learnNext("天気", "よほう", "予報")
        val text = h.serialize()
        // five fields: versions before 1.37 (four fields per line) skip them
        assertTrue(text.lines().filter { it.startsWith("q\t") }.all { it.split('\t').size == 5 })

        val back = UserHistory().also { it.load(text) }
        assertEquals(h.nexts("今日"), back.nexts("今日"))
        assertEquals(1, back.next("天気", "よほう", "予報"))
        assertEquals(2, back.count("てんき", "天気"))

        // forgetting 天気 drops it as a next word and as the word others follow
        back.forget("てんき", "天気")
        assertEquals(listOf("雨"), back.nexts("今日").map { it.second })
        assertTrue(!back.hasNexts("天気"))
    }

    @Test fun nextWordsFollowTheLongestLearnedWordAtTheEndOfTheContext() {
        val conv = freshConv()
        val h = conv.history
        h.learnNext("よろしく", "おねがいします", "お願いします")
        h.learnNext("く", "るま", "るま") // a shorter word the context also ends with
        val next = conv.nextWords("こちらこそよろしく")
        assertEquals(listOf("お願いします"), next.map { it.surface })
        val c = next.single()
        assertEquals(Candidate.Kind.PREDICTION, c.kind)
        assertEquals(0, c.consumed)
        assertEquals("おねがいします", c.fullReading)
        assertEquals(Candidate.Source.NEXT_WORD, c.source)

        assertTrue(conv.nextWords("").isEmpty())
        assertTrue(conv.nextWords("関係ない文").isEmpty())
        conv.config = conv.config.copy(nextWordPredictions = false)
        assertTrue(conv.nextWords("こちらこそよろしく").isEmpty())
    }

    @Test fun nextWordsLeaveOutFunctionWordsBlockedWordsAndOneKeyWords() {
        val conv = freshConv()
        val h = conv.history
        h.learnNext("行き", "ます", "ます")      // auxiliary: the author keeps particle / auxiliary endings off
        h.learnNext("行き", "から", "から")      // particle
        h.learnNext("行き", "た", "た")          // one key press: the tap saves nothing
        h.learnNext("行き", "たい", "たい")      // auxiliary
        h.learnNext("行き", "てんき", "天気")    // a content word (a common noun)
        h.learnNext("行き", "ばしょ", "場所")
        h.block("ばしょ", "場所")
        assertEquals(listOf("天気"), conv.nextWords("駅へ行き").map { it.surface })

        conv.config = conv.config.copy(nextWordFilter = 0)
        assertTrue(conv.nextWords("駅へ行き").map { it.surface }.containsAll(listOf("ます", "から", "たい", "天気")))
    }

    @Test fun nextWordsNeedTheMinimumCountAndStopAtTheLimit() {
        val conv = freshConv()
        val h = conv.history
        for (w in listOf("天気" to "てんき", "予定" to "よてい", "仕事" to "しごと", "学校" to "がっこう")) h.learnNext("明日", w.second, w.first)
        h.learnNext("明日", "よてい", "予定")
        conv.config = conv.config.copy(nextWordLimit = 2)
        assertEquals(listOf("予定", "学校"), conv.nextWords("明日").map { it.surface })
        conv.config = conv.config.copy(nextWordLimit = 6)
        conv.config = conv.config.copy(nextWordMinCount = 2)
        assertEquals(listOf("予定"), conv.nextWords("明日").map { it.surface })
    }

    @Test fun aLinkToAPostOnXIsFollowedByItsQuotesPage() {
        val conv = freshConv()
        fun first(ctx: String) = conv.nextWords(ctx).firstOrNull()
        assertEquals("/quotes", first("https://x.com/user/status/1234567890123456789")?.surface)
        assertEquals("/quotes", first("見て https://twitter.com/user/status/1234567890?s=20")?.surface)
        assertEquals("quotes", first("https://mobile.x.com/user/status/12345/")?.surface)
        assertEquals("/quotes", first("https://www.x.com/user/status/12345")?.surface)
        // already the quotes page, another site, a space after the link, a look-alike host: nothing
        assertEquals(null, Converter.urlNextWord("https://x.com/user/status/12345/quotes"))
        assertEquals(null, Converter.urlNextWord("https://x.com/user/status/12345/quotes/"))
        assertEquals(null, Converter.urlNextWord("https://example.com/foo"))
        assertEquals(null, Converter.urlNextWord("https://x.com/user/status/12345 "))
        assertEquals(null, Converter.urlNextWord("https://x.com/user/status/12345\n"))
        assertEquals(null, Converter.urlNextWord("https://box.com/user/status/12345"))
        // only a post: not a photo of it, the home page or a profile
        assertEquals(null, Converter.urlNextWord("https://x.com/user/status/12345/photo/1"))
        assertEquals(null, Converter.urlNextWord("https://x.com/home"))
        assertEquals(null, Converter.urlNextWord("https://x.com/user"))
        assertEquals("/quotes", Converter.urlNextWord("https://x.com/i/web/status/12345"))
        // a query is deleted before /quotes is written (…/12345?s=20/quotes would open the post)
        assertEquals("/quotes", Converter.urlNextWord("https://x.com/user/status/12345?s=46&t=abc"))
        assertEquals(11, Converter.urlQueryLength("https://x.com/user/status/12345?s=46&t=abc"))
        assertEquals(0, Converter.urlQueryLength("https://x.com/user/status/12345"))
        assertEquals("quotes", Converter.urlNextWord("https://x.com/user/status/12345/?s=20"))
        assertTrue(conv.nextWords("https://x.com/user/status/12345/quotes").none { it.surface.endsWith("quotes") })
        assertTrue(conv.nextWords("https://example.com/foo").isEmpty())

        // removed from the bar once (long press blocks it): not offered again, after a trailing / either
        val removed = freshConv().also { it.history.block("/quotes", "/quotes") }
        assertTrue(removed.nextWords("https://x.com/user/status/12345").none { it.surface.endsWith("quotes") })
        assertTrue(removed.nextWords("https://x.com/user/status/12345/").none { it.surface.endsWith("quotes") })

        val c = conv.nextWords("https://x.com/user/status/12345").first()
        assertEquals(Candidate.Kind.PREDICTION, c.kind)
        assertEquals(0, c.consumed)
        assertEquals("/quotes", c.fullReading)
        assertEquals(Candidate.Source.NEXT_WORD, c.source)
    }

    @Test fun theQuotesPageComesBeforeLearnedNextWordsWithoutRepeatsAndWithinTheLimit() {
        val conv = freshConv()
        val h = conv.history
        // whatever was learned after the end of the link follows the quotes page, once
        h.learnNext("12345", "/quotes", "/quotes")
        h.learnNext("12345", "てんき", "天気")
        h.learnNext("12345", "よてい", "予定")
        assertEquals(listOf("/quotes", "予定", "天気"), conv.nextWords("https://x.com/user/status/12345").map { it.surface })
        conv.config = conv.config.copy(nextWordLimit = 2)
        assertEquals(listOf("/quotes", "予定"), conv.nextWords("https://x.com/user/status/12345").map { it.surface })
        // learned next words are not needed, and the minimum count does not apply to the quotes page
        conv.config = conv.config.copy(nextWordMinCount = 5)
        assertEquals(listOf("/quotes"), conv.nextWords("https://x.com/user/status/12345").map { it.surface })
    }
}
