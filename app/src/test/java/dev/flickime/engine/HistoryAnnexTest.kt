package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * The conversion memory and the prediction annex of [UserHistory] (1.55): what one path learns as negative evidence
 * never reaches the other, the prediction knobs never change a conversion, and removing a prediction leaves what the
 * word taught conversions alone.
 */
class HistoryAnnexTest {
    private val assets = File("src/main/assets")
    private fun map(name: String) = RandomAccessFile(File(assets, name), "r").use {
        it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
    }

    private fun freshConv(cfg: ConverterConfig = ConverterConfig()) = Converter(
        Dictionary(map("dict.bin"), map("conn.bin")),
        Kana.parseTable(File(assets, "en.tsv").readText()),
        Kana.parseTable(File(assets, "symbols.tsv").readText()),
        lm = LanguageModel(map("lm.bin")),
        predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet(),
        config = cfg,
    )

    @Test fun passPenaltyDoesNotDropACompletion() {
        val h = UserHistory()
        h.learn("ぎっとはぶ", "GitHub")
        repeat(4) { h.penalize("ぎっとはぶ", "GitHub") }
        assertTrue(h.score("ぎっとはぶ", "GitHub") < 0)
        assertEquals(listOf("GitHub"), h.completions("ぎっ", 4).map { it.second })
        // before 1.55 (the pass counted): gone
        assertTrue(h.completions("ぎっ", 4, withPass = true).isEmpty())
    }

    @Test fun forgetClearsBothAndForgetPredictionOnlyTheAnnex() {
        val h = UserHistory()
        h.learn("きかい", "機会")
        h.penalize("きかい", "機会")
        assertTrue(h.forgetPrediction("きかい", "機会"))
        assertEquals(0, h.predCount("きかい", "機会"))
        assertEquals(2, h.count("きかい", "機会"))
        assertEquals(300, h.score("きかい", "機会"))
        assertTrue(h.completions("きか", 4).isEmpty())
        // picked again: a prediction again
        h.learn("きかい", "機会")
        assertEquals(2, h.predCount("きかい", "機会"))

        assertTrue(h.forget("きかい", "機会"))
        assertEquals(0, h.count("きかい", "機会"))
        assertEquals(0, h.predCount("きかい", "機会"))
        // the pass penalty went with it: learned again later, the word starts clean
        assertEquals(0, h.score("きかい", "機会"))
        h.learn("きかい", "機会", weight = 1)
        assertEquals(450, h.score("きかい", "機会"))
    }

    /** B2: forgetting a prediction takes the next-word predictions it is part of with it, and nothing else. */
    @Test fun forgetPredictionDropsTheNextWordsItIsPartOf() {
        val h = UserHistory()
        h.learn("きかい", "機会")
        h.learnNext("今日", "きかい", "機会")
        h.learnNext("これ", "きかい", "機会")
        h.learnNext("今日", "あめ", "雨")
        assertEquals(1, h.next("今日", "きかい", "機会"))
        assertEquals(1, h.next("これ", "きかい", "機会"))

        assertTrue(h.forgetPrediction("きかい", "機会"))
        assertEquals(0, h.next("今日", "きかい", "機会"))
        assertEquals(0, h.next("これ", "きかい", "機会"))
        assertTrue(!h.hasNexts("これ"))
        // what 今日 taught besides this word stays, and it is still a next-word source
        assertEquals(1, h.next("今日", "あめ", "雨"))
        assertTrue(h.hasNexts("今日"))
        // the entries went too, not just the lookup: nothing is saved for them
        assertTrue(h.serialize().lineSequence().none { it.startsWith("q\t今日\tきかい\t機会\t") })
        h.learnNext("今日", "きかい", "機会")
        assertEquals(1, h.next("今日", "きかい", "機会"))
        // conversions keep what they learned
        assertEquals(2, h.count("きかい", "機会"))
    }

    @Test fun annexIsSavedAndOlderVersionsSkipIt() {
        val h = UserHistory()
        h.learn("ぎっとはぶ", "GitHub")
        h.learnWhole("おつかれさま", "お疲れさま", 2, 2)
        h.learnWhole("わたしは", "私は", 2, 0)
        h.learnNext("今日", "あめ", "雨")
        val text = h.serialize()
        val lines = text.lines()
        assertEquals("#v2", lines.first())
        // what 1.54 reads: "#" lines are skipped, and the annex's kinds have four fields it does not know
        val annex = lines.dropWhile { it != "#annex" }.drop(1).filter { it.isNotEmpty() }
        assertTrue(annex.isNotEmpty() && annex.all { it.split('\t').size == 4 && it[0] in "dw" })

        val back = UserHistory().apply { load(text) }
        assertTrue(!back.annexMigrated)
        assertEquals(2, back.predCount("ぎっとはぶ", "GitHub"))
        assertEquals(0, back.predCount("おつかれさま", "お疲れさま"))
        assertEquals(1, back.wholeCount("おつかれさま", "お疲れさま"))
        assertEquals(2, back.count("おつかれさま", "お疲れさま"))
        assertEquals(2, back.count("わたしは", "私は"))
        assertEquals(0, back.wholeCount("わたしは", "私は"))
        // the second commit after the reload makes it a prediction
        back.learnWhole("おつかれさま", "お疲れさま", 2, 2)
        assertEquals(4, back.predCount("おつかれさま", "お疲れさま"))
        assertEquals(1, back.next("今日", "あめ", "雨"))
    }

    @Test fun annexChangesLeaveTheConversionCachesAlone() {
        val h = UserHistory()
        val v0 = h.version
        h.learnNext("今日", "あめ", "雨")
        h.block("あめ", "雨")
        h.learn("あめ", "雨", weight = 0, predWeight = 2)
        h.forgetPrediction("あめ", "雨")
        assertEquals(v0, h.version)
        val p0 = h.predVersion
        h.penalize("あめ", "飴")
        assertEquals(p0, h.predVersion)
        assertTrue(h.version > v0)
        h.learn("あめ", "雨")
        assertTrue(h.predVersion > p0)
    }

    /** I1: what the prediction knobs decide never changes the conversion memory or a conversion. */
    @Test fun predictionKnobsLeaveConversionsAlone() {
        val variants = listOf(
            ConverterConfig(),
            ConverterConfig(predWholeMin = 1, predWholeWeight = 2, predWholeParticleEnd = true, predWithPass = true, predSentenceWords = false),
            ConverterConfig(predWholeMin = 0, predParticlePhrases = true),
            ConverterConfig(predWholeMin = 2, predWholeWeight = 2),
        )
        val commits = listOf(
            Triple("わたしは", "私は", listOf(3 to "私", 1 to "は")),
            Triple("おつかれさま", "お疲れさま", listOf(4 to "お疲れ", 3 to "さま")),
            Triple("きょうも", "今日も", listOf(3 to "今日", 1 to "も")),
        )
        val readings = listOf("わたしは", "わた", "おつかれさま", "おつか", "きょうも", "きょう")
        val outs = variants.map { cfg ->
            val conv = freshConv(cfg)
            repeat(2) {
                for ((r, s, segs) in commits) {
                    val words = CommitLearning.learn(conv, Candidate(s, r.length, Candidate.Kind.SENTENCE, segments = segs), r, 0)
                    CommitLearning.learnPairs(conv, words)
                }
            }
            // the conversion memory and the conversions read from it (the bar also holds predictions, which differ)
            readings.map { r ->
                conv.sentences(r).map { it.surface to it.score } to
                    listOf(conv.history.picks(r, 3), conv.history.scoresFor(r))
            }
        }
        for (o in outs.drop(1)) assertEquals(outs[0], o)
    }

    @Test fun unreorderedPredictionsKeepTheirPlaces() {
        val r = "きかい"
        fun c(s: String) = Candidate(s, 3, Candidate.Kind.WORD)
        val list = listOf(c("機会"), Candidate("機械学習", 3, Candidate.Kind.PREDICTION, fullReading = "きかいがくしゅう"), c("機械"), c("器械"), c("奇怪"))
        fun run(reorderPredictions: Boolean) = freshConv(ConverterConfig(reorderPredictions = reorderPredictions)).also { conv ->
            repeat(2) { conv.history.learn(r, "奇怪") } // picked twice: to the front
        }.reorder(list, r).map { it.surface }
        // as before 1.55: the prediction is pushed down with the others
        assertEquals(listOf("奇怪", "機会", "機械学習", "機械", "器械"), run(true))
        // it keeps its place; the conversions move among the other places
        assertEquals(listOf("奇怪", "機械学習", "機会", "機械", "器械"), run(false))
    }
}
