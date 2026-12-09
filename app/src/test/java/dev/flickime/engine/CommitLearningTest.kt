package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

class CommitLearningTest {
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
    )

    @Test fun sentenceLearnsWordsWorthLearningPairsAndReverts() {
        val conv = freshConv()
        val undo = UserHistory.Undo()
        val segs = listOf(3 to "今日", 3 to "をいい", 2 to "行く")
        val cand = Candidate("今日をいい行く", 8, Candidate.Kind.SENTENCE, segments = segs)
        val words = CommitLearning.learn(conv, cand, "きょうをいいいく", 0, undo = undo)

        assertEquals(listOf(CommitLearning.Word("きょう", "今日"), CommitLearning.Word("いく", "行く")), words)
        assertEquals(1, conv.history.count("きょう", "今日"))
        assertEquals(0, conv.history.count("をいい", "をいい"))
        assertEquals(1, conv.history.count("いく", "行く"))
        assertEquals(2, conv.history.count("きょうをいいいく", "今日をいい行く"))

        CommitLearning.learnPairs(conv, words, undo)
        assertEquals(1, conv.history.pair("今日", "行く"))
        assertEquals(0, conv.history.pair("今日", "をいい"))
        assertEquals(0, conv.history.pair("をいい", "行く"))

        conv.history.revert(undo)
        assertEquals(0, conv.history.count("きょう", "今日"))
        assertEquals(0, conv.history.count("いく", "行く"))
        assertEquals(0, conv.history.count("きょうをいいいく", "今日をいい行く"))
        assertEquals(0, conv.history.pair("今日", "行く"))

        // Long sentences (> 10 reading chars) teach individual words but not the whole sentence.
        val longSegs = listOf(3 to "私", 1 to "は", 4 to "学生", 2 to "です", 1 to "か")
        val longCand = Candidate("私は学生ですか", 11, Candidate.Kind.SENTENCE, segments = longSegs)
        CommitLearning.learn(conv, longCand, "わたしはがくせいですか", 0)
        assertEquals(1, conv.history.count("わたし", "私"))
        assertEquals(1, conv.history.count("がくせい", "学生"))
        assertEquals(0, conv.history.count("わたしはがくせいですか", "私は学生ですか"))
    }

    @Test fun predictionLearnsUnderFullReadingWithoutPenalty() {
        val conv = freshConv()
        val cands = listOf(
            Candidate("寄ろ", 2, Candidate.Kind.WORD),
            Candidate("夜", 2, Candidate.Kind.WORD),
            Candidate("よろしくお願いします", 2, Candidate.Kind.PREDICTION, fullReading = "よろしくおねがいします"),
        )
        val pred = cands[2]
        val words = CommitLearning.learn(conv, pred, "よろ", 2, cands)

        assertEquals(listOf(CommitLearning.Word("よろしくおねがいします", "よろしくお願いします")), words)
        assertEquals(2, conv.history.count("よろしくおねがいします", "よろしくお願いします"))
        assertEquals(0, conv.history.count("よろ", "よろしくお願いします"))
        assertTrue(conv.history.score("よろ", "寄ろ") >= 0)
    }

    @Test fun enterKanaSkipsLongAndDoesNotPenalize() {
        val conv = freshConv()
        val undoLong = UserHistory.Undo()
        val candsLong = listOf(
            Candidate("相上おかき", 7, Candidate.Kind.SENTENCE),
            Candidate("あいうえおかき", 7, Candidate.Kind.KANA),
        )
        val wordsLong = CommitLearning.learn(conv, candsLong[1], "あいうえおかき", -1, candsLong, undoLong)
        assertTrue(wordsLong.isEmpty())
        assertTrue(undoLong.isEmpty)
        assertEquals(0, conv.history.count("あいうえおかき", "あいうえおかき"))
        assertTrue(conv.history.score("あいうえおかき", "相上おかき") >= 0)

        val undoShort = UserHistory.Undo()
        val candsShort = listOf(
            Candidate("愛う", 3, Candidate.Kind.SENTENCE),
            Candidate("あいう", 3, Candidate.Kind.KANA),
        )
        val wordsShort = CommitLearning.learn(conv, candsShort[1], "あいう", -1, candsShort, undoShort)
        assertEquals(listOf(CommitLearning.Word("あいう", "あいう")), wordsShort)
        assertEquals(2, conv.history.count("あいう", "あいう"))
        assertTrue(conv.history.score("あいう", "愛う") >= 0)
    }

    @Test fun deliberatePickBelowTopPenalizesSameLengthTop() {
        val conv = freshConv()
        val wordCands = listOf(
            Candidate("席", 2, Candidate.Kind.WORD),
            Candidate("咳", 2, Candidate.Kind.WORD),
        )
        CommitLearning.learn(conv, wordCands[1], "せき", 1, wordCands)
        assertEquals(2, conv.history.count("せき", "咳"))
        assertTrue(conv.history.score("せき", "席") < 0)

        conv.history.clear()
        val fullSent = Candidate("先生", 4, Candidate.Kind.SENTENCE)
        val partWord = Candidate("線", 2, Candidate.Kind.WORD)
        CommitLearning.learn(conv, partWord, "せん", 1, listOf(fullSent, partWord))
        assertEquals(2, conv.history.count("せん", "線"))
        assertTrue(conv.history.score("せん", "線") > 0)
        assertTrue(conv.history.score("せん", "先生") >= 0)
    }

    @Test fun replayLearnerTracksPartialPairsAndResetsOnContextBreak() {
        val conv = freshConv()
        val learner = EvalLog.ReplayLearner(conv)

        learner.learn(EvalLog.Event("1", "warm", false, "きょう", "今日", Candidate.Kind.WORD, ctx = "", rank = 1, typed = "きょうは"))
        learner.learn(EvalLog.Event("2", "warm", false, "は", "は", Candidate.Kind.WORD, ctx = "今日", rank = 0, typed = "は"))
        assertEquals(1, conv.history.pair("今日", "は"))

        learner.learn(EvalLog.Event("3", "warm", false, "あした", "明日", Candidate.Kind.WORD, ctx = "", rank = 1, typed = "あしたは"))
        learner.learn(EvalLog.Event("4", "warm", false, "てんき", "天気", Candidate.Kind.WORD, ctx = "別の文", rank = 0, typed = "てんき"))
        assertEquals(0, conv.history.pair("明日", "天気"))
    }

    @Test fun replayLearnerLearnsNextWordsAcrossCompositionsOnlyWhenAdjacent() {
        val conv = freshConv()
        val learner = EvalLog.ReplayLearner(conv)

        learner.learn(EvalLog.Event("1", "warm", false, "よろしく", "よろしく", Candidate.Kind.WORD, ctx = "", rank = 0, typed = "よろしく"))
        // the next composition starts right after it: よろしく → お願いします is learned (not as a conversion pair)
        learner.learn(EvalLog.Event("2", "warm", false, "おねがいします", "お願いします", Candidate.Kind.WORD, ctx = "よろしく", rank = 0, typed = "おねがいします"))
        assertEquals(1, conv.history.next("よろしく", "おねがいします", "お願いします"))
        assertEquals(0, conv.history.pair("よろしく", "お願いします"))

        // typed somewhere else (the context does not end with the last word): nothing learned
        learner.learn(EvalLog.Event("3", "warm", false, "あした", "明日", Candidate.Kind.WORD, ctx = "別の欄", rank = 0, typed = "あした"))
        assertEquals(0, conv.history.next("お願いします", "あした", "明日"))
    }

    @Test fun learnPairsLearnsNextWordsWithinAndAcrossAndReverts() {
        val conv = freshConv()
        val undo = UserHistory.Undo()
        val words = listOf(CommitLearning.Word("きょう", "今日"), CommitLearning.Word("いく", "行く"))
        CommitLearning.learnPairs(conv, words, undo, before = CommitLearning.Word("あした", "明日"))
        assertEquals(1, conv.history.pair("今日", "行く"))
        assertEquals(1, conv.history.next("今日", "いく", "行く"))
        assertEquals(1, conv.history.next("明日", "きょう", "今日"))
        assertEquals(0, conv.history.pair("明日", "今日"))

        conv.history.revert(undo)
        assertEquals(0, conv.history.next("今日", "いく", "行く"))
        assertEquals(0, conv.history.next("明日", "きょう", "今日"))
        assertTrue(!conv.history.hasNexts("今日") && !conv.history.hasNexts("明日"))

        conv.config = conv.config.copy(nextWordLearning = false)
        CommitLearning.learnPairs(conv, words, before = CommitLearning.Word("あした", "明日"))
        assertEquals(1, conv.history.pair("今日", "行く"))
        assertEquals(0, conv.history.next("今日", "いく", "行く"))
    }
}
