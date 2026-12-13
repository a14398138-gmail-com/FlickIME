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
        // the whole sentence: conversions as before (weight 2); as a prediction a word seen inside a sentence (1)
        assertEquals(2, conv.history.count("きょうをいいいく", "今日をいい行く"))
        assertEquals(1, conv.history.predCount("きょうをいいいく", "今日をいい行く"))
        assertEquals(1, conv.history.wholeCount("きょうをいいいく", "今日をいい行く"))
        // the words inside it are predictions of weight 1 (the sentence-word slots)
        assertEquals(1, conv.history.predCount("きょう", "今日"))

        CommitLearning.learnPairs(conv, words, undo)
        assertEquals(1, conv.history.pair("今日", "行く"))
        assertEquals(0, conv.history.pair("今日", "をいい"))
        assertEquals(0, conv.history.pair("をいい", "行く"))

        conv.history.revert(undo)
        assertEquals(0, conv.history.count("きょう", "今日"))
        assertEquals(0, conv.history.count("いく", "行く"))
        assertEquals(0, conv.history.count("きょうをいいいく", "今日をいい行く"))
        assertEquals(0, conv.history.wholeCount("きょうをいいいく", "今日をいい行く"))
        assertEquals(0, conv.history.predCount("きょうをいいいく", "今日をいい行く"))
        assertEquals(0, conv.history.predCount("きょう", "今日"))
        assertEquals(0, conv.history.pair("今日", "行く"))
        assertTrue(conv.history.completions("きょ", 10, minWeight = 1).isEmpty())

        // Long sentences (> 10 reading chars) teach individual words but not the whole sentence.
        val longSegs = listOf(3 to "私", 1 to "は", 4 to "学生", 2 to "です", 1 to "か")
        val longCand = Candidate("私は学生ですか", 11, Candidate.Kind.SENTENCE, segments = longSegs)
        CommitLearning.learn(conv, longCand, "わたしはがくせいですか", 0)
        assertEquals(1, conv.history.count("わたし", "私"))
        assertEquals(1, conv.history.count("がくせい", "学生"))
        assertEquals(0, conv.history.count("わたしはがくせいですか", "私は学生ですか"))
    }

    @Test fun sentenceEndingInParticleTeachesConversionsButIsNeverPredicted() {
        val conv = freshConv()
        val segs = listOf(3 to "私", 1 to "は")
        val cand = Candidate("私は", 4, Candidate.Kind.SENTENCE, segments = segs)
        val words = CommitLearning.learn(conv, cand, "わたしは", 0)
        // conversions keep it (the next わたしは picks it as a whole), predictions never see it
        assertEquals(2, conv.history.count("わたしは", "私は"))
        assertEquals(0, conv.history.predCount("わたしは", "私は"))
        assertEquals(1, conv.history.count("わたし", "私"))
        CommitLearning.learnPairs(conv, words)
        assertEquals(1, conv.history.pair("私", "は"))
        repeat(3) { CommitLearning.learn(conv, cand, "わたしは", 0) }
        assertEquals(8, conv.history.count("わたしは", "私は"))
        assertEquals(0, conv.history.predCount("わたしは", "私は"))
        assertTrue(conv.history.completions("わた", 10, minWeight = 1).none { it.second == "私は" })
        assertTrue(conv.history.picks("わたしは", 3).contains("私は"))
        // nor as the prediction picked again and again (REPEAT_PRED reads the same annex)
        assertTrue(conv.candidates("わた").none { it.kind == Candidate.Kind.PREDICTION && it.surface == "私は" })
        // picked as one word (the learned 私は, HISTORY_PICK) or a sentence's segment: still no prediction
        CommitLearning.learn(conv, Candidate("私は", 4, Candidate.Kind.WORD), "わたしは", 1)
        assertEquals(10, conv.history.count("わたしは", "私は"))
        assertEquals(0, conv.history.predCount("わたしは", "私は"))
        CommitLearning.learn(conv, Candidate("今日猫が", 6, Candidate.Kind.SENTENCE, segments = listOf(3 to "今日", 3 to "猫が")), "きょうねこが", 0)
        assertEquals(1, conv.history.count("ねこが", "猫が"))
        assertEquals(0, conv.history.predCount("ねこが", "猫が"))
        assertEquals(1, conv.history.predCount("きょう", "今日"))
        val pp = freshConv().also { it.config = it.config.copy(predParticlePhrases = true) }
        CommitLearning.learn(pp, Candidate("私は", 4, Candidate.Kind.WORD), "わたしは", 1)
        assertEquals(2, pp.history.predCount("わたしは", "私は"))

        // a sentence mark or a two-kana particle at the end too
        val mark = Candidate("行く。", 3, Candidate.Kind.SENTENCE, segments = listOf(2 to "行く", 1 to "。"))
        repeat(2) { CommitLearning.learn(conv, mark, "いく。", 0) }
        assertEquals(0, conv.history.predCount("いく。", "行く。"))
        val kedo = Candidate("行くけど", 4, Candidate.Kind.SENTENCE, segments = listOf(2 to "行く", 2 to "けど"))
        repeat(2) { CommitLearning.learn(conv, kedo, "いくけど", 0) }
        assertEquals(0, conv.history.predCount("いくけど", "行くけど"))
        assertEquals(4, conv.history.count("いくけど", "行くけど"))
        // zenz's alignment joining 猫が into one piece
        assertTrue(CommitLearning.endsInFunctionWord(conv, listOf(3 to "今日", 3 to "猫が"), "きょうねこが"))
        assertTrue(!CommitLearning.endsInFunctionWord(conv, listOf(3 to "今日", 2 to "行く"), "きょういく"))

        // the old ways, for measuring: no conversion weight for particle endings; particle endings predicted from 2
        val off = freshConv().also { it.config = it.config.copy(sentenceWholeParticleEnd = false) }
        CommitLearning.learn(off, cand, "わたしは", 0)
        assertEquals(0, off.history.count("わたしは", "私は"))
        val on = freshConv().also { it.config = it.config.copy(predWholeParticleEnd = true) }
        repeat(2) { CommitLearning.learn(on, cand, "わたしは", 0) }
        assertEquals(2, on.history.predCount("わたしは", "私は"))
    }

    @Test fun setPhraseBecomesAPredictionOnItsSecondCommit() {
        val conv = freshConv()
        val segs = listOf(4 to "お疲れ", 3 to "さま")
        val cand = Candidate("お疲れさま", 7, Candidate.Kind.SENTENCE, segments = segs)
        CommitLearning.learn(conv, cand, "おつかれさま", 0)
        assertEquals(2, conv.history.count("おつかれさま", "お疲れさま"))
        // after one commit: offered only where words seen inside sentences are (from the third kana, two at most)
        assertEquals(1, conv.history.predCount("おつかれさま", "お疲れさま"))
        assertTrue(conv.history.completions("おつか", 10).none { it.second == "お疲れさま" })
        assertTrue(conv.history.completions("おつか", 10, minWeight = 1).any { it.second == "お疲れさま" })
        assertTrue(conv.candidates("おつか").any { it.kind == Candidate.Kind.PREDICTION && it.surface == "お疲れさま" })
        assertTrue(conv.history.completions("おつ", 10, minWeight = 1).any { it.second == "お疲れさま" })
        assertTrue(conv.history.completions("おつ", 10).none { it.second == "お疲れさま" })
        // after two: a prediction like a pick (from two kana)
        CommitLearning.learn(conv, cand, "おつかれさま", 0)
        assertEquals(2, conv.history.predCount("おつかれさま", "お疲れさま"))
        assertTrue(conv.history.completions("おつ", 10).any { it.second == "お疲れさま" })
        assertEquals(4, conv.history.count("おつかれさま", "お疲れさま"))

        // predWholeMin 1 with weight 2 = before 1.55: a prediction at once
        val old = freshConv().also { it.config = it.config.copy(predWholeMin = 1, predWholeWeight = 2) }
        CommitLearning.learn(old, cand, "おつかれさま", 0)
        assertEquals(2, old.history.predCount("おつかれさま", "お疲れさま"))

        // gate 2, weight 2: nothing after one commit, then what two commits gave before 1.55
        val g2 = freshConv().also { it.config = it.config.copy(predWholeMin = 2, predWholeWeight = 2) }
        CommitLearning.learn(g2, cand, "おつかれさま", 0)
        assertEquals(0, g2.history.predCount("おつかれさま", "お疲れさま"))
        assertTrue(g2.history.completions("おつか", 10, minWeight = 1).none { it.second == "お疲れさま" })
        CommitLearning.learn(g2, cand, "おつかれさま", 0)
        assertEquals(4, g2.history.predCount("おつかれさま", "お疲れさま"))
        CommitLearning.learn(g2, cand, "おつかれさま", 0)
        assertEquals(6, g2.history.predCount("おつかれさま", "お疲れさま"))
    }

    @Test fun predictionTapLeavesTheConversionPassPenaltyAlone() {
        val conv = freshConv()
        val h = conv.history
        h.penalize("きかい", "機会")
        val pred = Candidate("機会", 2, Candidate.Kind.PREDICTION, fullReading = "きかい")
        CommitLearning.learn(conv, pred, "きか", 0)
        assertEquals(2, h.count("きかい", "機会"))
        assertEquals(2, h.predCount("きかい", "機会"))
        // 2 * 450 - 1 * 600: the pass stays
        assertEquals(300, h.score("きかい", "機会"))
        // a deliberate conversion pick takes it back
        CommitLearning.learn(conv, Candidate("機会", 3, Candidate.Kind.WORD), "きかい", 1)
        assertEquals(1800, h.score("きかい", "機会"))
        // before 1.55 the tap took it back too
        val old = freshConv().also { it.config = it.config.copy(predTapCancelsPass = true) }
        old.history.penalize("きかい", "機会")
        CommitLearning.learn(old, pred, "きか", 0)
        assertEquals(900, old.history.score("きかい", "機会"))
    }

    @Test fun predictionTapOnParticlePhraseLeavesTheAnnexAlone() {
        val conv = freshConv()
        val h = conv.history
        val pred = Candidate("私は", 4, Candidate.Kind.PREDICTION, fullReading = "わたしは")
        CommitLearning.learn(conv, pred, "わた", 0)
        // the conversion keeps the tap as before (a prediction tap is a deliberate pick)
        assertEquals(2, h.count("わたしは", "私は"))
        // but it is no completion to offer: the particle-ending phrase stays out of the annex
        assertEquals(0, h.predCount("わたしは", "私は"))
        assertTrue(h.completions("わた", 10, minWeight = 1).none { it.second == "私は" })
        // the knob every other path honours: predParticlePhrases keeps it
        val pp = freshConv().also { it.config = it.config.copy(predParticlePhrases = true) }
        CommitLearning.learn(pp, pred, "わた", 0)
        assertEquals(2, pp.history.predCount("わたしは", "私は"))
    }

    @Test fun cleanupTakesParticlePhrasesOutOfPredictionsOnceWithBackup() {
        val conv = freshConv()
        val h = conv.history
        h.learn("わたしは", "私は")             // weight 2, particle end, no headword: out of the predictions
        h.learn("きょうも", "今日も", weight = 1) // out
        h.learn("ぼくが", "僕が", weight = 4)     // picked often: stays
        h.learn("こんにちは", "今日は")           // a dictionary headword: stays
        h.learn("これは", "これは")               // plain kana: stays
        h.learn("おつかれさま", "お疲れさま")     // no particle end: stays
        val dir = java.nio.file.Files.createTempDirectory("hc").toFile()
        try {
            val file = File(dir, "history.bin").apply { writeText("original") }
            val bak = File(dir, "history.bin.bak")
            var saved: String? = null
            var done = false
            val n = HistoryCleanup.runOnce(conv, file, bak, done, save = { saved = it }, markDone = { done = true })
            assertEquals(2, n)
            assertTrue(done)
            assertEquals("original", bak.readText())
            assertTrue(saved != null)
            assertEquals(0, h.predCount("わたしは", "私は"))
            assertEquals(0, h.predCount("きょうも", "今日も"))
            // conversions keep what they learned
            assertEquals(2, h.count("わたしは", "私は"))
            assertEquals(1, h.count("きょうも", "今日も"))
            assertEquals(4, h.predCount("ぼくが", "僕が"))
            assertEquals(2, h.predCount("こんにちは", "今日は"))
            assertEquals(2, h.predCount("これは", "これは"))
            assertEquals(2, h.predCount("おつかれさま", "お疲れさま"))
            assertTrue(h.completions("わた", 10, minWeight = 1).none { it.second == "私は" })
            // the saved text has the trimmed annex
            val back = UserHistory().apply { load(saved!!) }
            assertEquals(0, back.predCount("わたしは", "私は"))
            assertEquals(2, back.count("わたしは", "私は"))
            assertTrue(!back.annexMigrated)

            // done: never again, and an existing backup is never replaced
            h.learn("わたしは", "私は")
            file.writeText("changed")
            assertEquals(-1, HistoryCleanup.runOnce(conv, file, bak, done, save = { saved = it }, markDone = {}))
            assertEquals(2, h.predCount("わたしは", "私は"))
            assertEquals(1, HistoryCleanup.runOnce(conv, file, bak, false, save = {}, markDone = {}))
            assertEquals("original", bak.readText())

            // a history that did not load (file there, nothing in memory) is not marked done
            val empty = freshConv()
            var marked = false
            assertEquals(-1, HistoryCleanup.runOnce(empty, file, File(dir, "b2"), false, save = {}, markDone = { marked = true }))
            assertTrue(!marked)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun historyFromBeforeTheAnnexPredictsAsBeforeUntilCleaned() {
        val conv = freshConv()
        // a 1.54 file: no annex
        conv.history.load("#v2\np\tわたしは\t私は\t2\np\tおつかれさま\tお疲れさま\t2\nn\tきかい\t機会\t1\n")
        val h = conv.history
        assertTrue(h.annexMigrated)
        assertEquals(2, h.predCount("わたしは", "私は"))
        assertEquals(2, h.predCount("おつかれさま", "お疲れさま"))
        val dir = java.nio.file.Files.createTempDirectory("hc").toFile()
        try {
            val file = File(dir, "history.bin").apply { writeText("old") }
            var saved: String? = null
            assertEquals(1, HistoryCleanup.runOnce(conv, file, File(dir, "history.bin.bak"), false, save = { saved = it }, markDone = {}))
            assertTrue(!h.annexMigrated)
            val back = UserHistory().apply { load(saved!!) }
            assertTrue(!back.annexMigrated)
            assertEquals(0, back.predCount("わたしは", "私は"))
            assertEquals(2, back.predCount("おつかれさま", "お疲れさま"))
            assertEquals(2, back.count("わたしは", "私は"))
            assertEquals(-600, back.score("きかい", "機会")) // the pass penalty is kept
            // nothing to trim: the rebuilt annex is still written once
            val c2 = freshConv().also { it.history.load("#v2\np\tおつかれさま\tお疲れさま\t2\n") }
            var saved2: String? = null
            assertEquals(0, HistoryCleanup.runOnce(c2, file, File(dir, "b3"), false, save = { saved2 = it }, markDone = {}))
            assertTrue(saved2!!.contains("#annex"))
        } finally {
            dir.deleteRecursively()
        }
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
