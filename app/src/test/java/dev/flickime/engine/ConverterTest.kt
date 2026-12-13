package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

class ConverterTest {
    private val assets = File("src/main/assets")
    private fun map(name: String) = RandomAccessFile(File(assets, name), "r").use {
        it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
    }
    private val dict by lazy { Dictionary(map("dict.bin"), map("conn.bin")) }
    private val conv by lazy {
        Converter(dict, Kana.parseTable(File(assets, "en.tsv").readText()), Kana.parseTable(File(assets, "symbols.tsv").readText()),
            lm = LanguageModel(RandomAccessFile(File(assets, "lm.bin"), "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }),
            predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet())
            .also { it.singleKanji = singleKanjiTable(File(assets, "single_kanji.tsv").readText()) }
    }

    private fun top(r: String) = conv.candidates(r).first().surface

    /** A converter of its own, for tests that learn. */
    private fun freshConv() = Converter(dict, Kana.parseTable(File(assets, "en.tsv").readText()), Kana.parseTable(File(assets, "symbols.tsv").readText()),
        lm = LanguageModel(map("lm.bin")),
        predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet())
        .also { it.singleKanji = singleKanjiTable(File(assets, "single_kanji.tsv").readText()) }

    /** さん alone or with a particle never puts the number 3 first; it stays in the list, and counters are not touched. */
    @Test fun sanIsNotThreeFirst() {
        for (r in listOf("さん", "さんは", "さんが", "さんに")) {
            val cands = conv.candidates(r)
            assertFalse("$r: ${cands.take(6).map { it.surface }}", cands.first().surface.first().isDigit())
            assertTrue("$r: ${cands.map { it.surface }}", cands.any { it.surface.startsWith("3") })
        }
        val keep = conv.config
        try {
            val with = conv.candidates("さんこ").take(8)
            conv.config = conv.config.copy(sanNotThree = false)
            assertEquals(conv.candidates("さんこ").take(8), with)
        } finally { conv.config = keep }
    }

    /** A prediction picked twice for what is typed, and most of what was picked there, comes early but never first. */
    @Test fun repeatedPredictionComesEarly() {
        val c = freshConv()
        val typed = "とうきょう"
        val full = "とうきょうすかいつりー"
        val word = "東京スカイツリー"
        fun repeated() = c.candidates(typed).indexOfFirst { it.source == Candidate.Source.REPEAT_PRED }
        c.history.learn(full, word)
        assertEquals(-1, repeated())
        c.history.learn(full, word)
        val twice = repeated()
        assertTrue("twice: $twice", twice in 1..3)
        assertEquals(word, c.candidates(typed)[twice].surface)
        assertEquals(full, c.candidates(typed)[twice].fullReading)
        // not when the picks there are mostly something else
        c.history.learn("とうきょうと", "東京都"); c.history.learn("とうきょうと", "東京都")
        c.history.learn("とうきょうと", "東京都"); c.history.learn("とうきょうと", "東京都")
        assertTrue(c.candidates(typed).none { it.source == Candidate.Source.REPEAT_PRED })
        // off
        c.config = c.config.copy(repeatPredPicks = 0)
        assertTrue(c.candidates(typed).none { it.source == Candidate.Source.REPEAT_PRED })
    }

    /** Kana first on long readings needs zenz's scores: without them the list is as before. */
    @Test fun kanaFirstLongNeedsZenz() {
        val keep = conv.config
        try {
            val r = "きょうはとてもいいてんきですね"
            val before = conv.candidates(r).take(6)
            conv.config = conv.config.copy(kanaFirstLong = true)
            assertEquals(before, conv.candidates(r).take(6))
        } finally { conv.config = keep }
    }

    @Test fun sentences() {
        val cases = listOf(
            "わたしはがくせいです", "きょうはいいてんきですね", "しそうしをけんきゅうしています",
            "にほんごにゅうりょく", "あした", "とうきょうにいきます",
        )
        for (c in cases) {
            val t0 = System.nanoTime()
            val cands = conv.candidates(c)
            val ms = (System.nanoTime() - t0) / 1_000_000
            println("$c -> ${cands.take(8).map { "${it.surface}/${it.consumed}" }}  (${ms}ms)")
        }
        assertEquals("私は学生です", top("わたしはがくせいです"))
    }

    @Test fun modernVocabulary() {
        for (r in listOf("くろーど", "ぎっとはぶ", "すらっく", "ゆにくろ")) println("$r -> ${conv.candidates(r).take(6).map { it.surface }}")
        assertTrue("Claude" in conv.candidates("くろーど").take(4).map { it.surface })
        assertTrue("GitHub" in conv.candidates("ぎっとはぶ").take(4).map { it.surface })
    }

    @Test fun segments() {
        val r = "しそうしをけんきゅう"
        val base = conv.firstSegmentLength(r)
        println("base=$base " + conv.segmentCandidates(r, base).take(4) + " / " + conv.segmentCandidates(r, base - 1).take(4))
        assertEquals(4, base)
        assertEquals("思想史", conv.segmentCandidates(r, base)[1].surface)
        val shorter = conv.segmentCandidates(r, 3)
        assertTrue(shorter.drop(1).all { it.consumed == 3 })
        assertTrue("思想" in shorter.map { it.surface })
    }

    @Test fun english() {
        val m = conv.candidates("もーにんぐ").map { it.surface }
        println(m.take(10))
        assertTrue("morning" in m.take(6))
        assertTrue(conv.candidates("ねこ").none { it.kind == Candidate.Kind.ENGLISH && it.consumed == 2 })
        assertTrue(conv.candidates("あした").none { it.kind == Candidate.Kind.ENGLISH && it.consumed == 3 })
    }

    /** The reading as typed, in hiragana and in katakana, is no further down than [ConverterConfig.kanaAt] (+1). */
    @Test fun kanaComesEarly() {
        val at = conv.config.kanaAt
        assertEquals(4, at)
        for (r in listOf("きょうはとてもいいてんきですね", "たなかさんはきのうくるまでいった", "かい", "ぐーぐる")) {
            val cands = conv.candidates(r)
            val hira = cands.indexOfFirst { it.consumed == r.length && it.surface == r }
            val kata = cands.indexOfFirst { it.consumed == r.length && it.surface == Kana.toKatakana(r) }
            assertTrue("$r: ${cands.take(8).map { it.surface }}", hira in 0..at)
            assertTrue("$r: ${cands.take(8).map { it.surface }}", kata in 0..at + 1)
        }
        val keep = conv.config
        try {
            // the first places are left as they were
            conv.config = conv.config.copy(kanaAt = Int.MAX_VALUE)
            val before = conv.candidates("きょうはとてもいいてんきですね").take(at)
            conv.config = keep
            assertEquals(before, conv.candidates("きょうはとてもいいてんきですね").take(at))
        } finally { conv.config = keep }
    }

    /** A dictionary word in capitals that en.tsv spells with small letters: Chrome takes CHROME's place, CHROME follows; NEWS stays. */
    @Test fun capitalDuplicates() {
        fun all(r: String) = conv.candidates(r).filter { it.consumed == r.length }.map { it.surface }
        val chrome = all("くろーむ")
        assertTrue(chrome.toString(), "Chrome" in chrome)
        assertTrue(chrome.indexOf("Chrome") <= 1)
        // the capitals stay reachable, right after it
        assertEquals(chrome.toString(), chrome.indexOf("Chrome") + 1, chrome.indexOf("CHROME"))
        // en.tsv writes it in capitals itself: left alone
        assertTrue("LINE" in all("らいん"))
        val news = all("にゅーす")
        val keep = conv.config
        try {
            conv.config = conv.config.copy(capsToEnglish = false)
            assertTrue("CHROME" in all("くろーむ"))
            // en.tsv has it only in small letters (news): no evidence against the capitals, the list is as without
            assertEquals(all("にゅーす"), news)
        } finally { conv.config = keep }
    }

    /** en.tsv from 12/11: proper nouns keep their capitals, newer service words, and no English on everyday readings. */
    @Test fun englishTable() {
        // a word the dictionary also has (GitHub from NEologd) is listed once, under the dictionary's kind
        fun shown(r: String) = conv.candidates(r).filter { it.consumed == r.length }.map { it.surface }
        fun english(r: String) = conv.candidates(r).filter { it.kind == Candidate.Kind.ENGLISH && it.consumed == r.length }.map { it.surface }
        assertTrue("GitHub" in shown("ぎっとはぶ"))
        assertTrue("Google" in shown("ぐーぐる"))
        assertTrue("google" !in shown("ぐーぐる"))
        assertTrue("Windows" in shown("ういんどうず"))
        assertTrue("column" in english("こらむ"))
        assertTrue("ChatGPT" in shown("ちゃっとじーぴーてぃー"))
        assertTrue(english("わかる").isEmpty())
    }

    @Test fun symbols() {
        val c = conv.candidates("やじるし").map { it.surface }
        println(c.take(16))
        assertTrue("→" in c.take(12))
        assertTrue("☆" in conv.candidates("ほし").map { it.surface })
    }

    @Test fun userDictionary() {
        val text = UserDictionary.decode(("# Gboard Dictionary version:1\n" +
            "ふりっくいめ\tFlickIME\tja-JP\n" +
            "まーち\tMARCH\tja-JP\n" +
            "ぐーぐるにほんごにゅうりょく\tGoogle日本語入力\t固有名詞\t\n").toByteArray())
        val words = UserDictionary.parse(text)
        assertEquals(3, words.size)
        words.forEach { conv.userDict.add(it.reading, it.surface, it.posId) }
        assertEquals("FlickIME", top("ふりっくいめ"))
        println(conv.candidates("まーちのだいがくいん").take(5))
        assertEquals("MARCH", conv.candidates("まーち").first().surface)
        // MS-IME export: UTF-16LE with BOM
        val ms = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "!Microsoft IME\r\nてすとご\tテスト語\t名詞\r\n".toByteArray(Charsets.UTF_16LE)
        assertEquals(listOf("テスト語"), UserDictionary.parse(UserDictionary.decode(ms)).map { it.surface })
        conv.userDict.clear()
    }

    @Test fun learnedNonDictionaryCandidatesComeFirst() {
        // (2) English / symbols / katakana picks are remembered too
        val h = conv.history
        val before = conv.candidates("のっといこーる").first().surface
        h.learn("のっといこーる", "≠")
        assertEquals("≠", conv.candidates("のっといこーる").first().surface)
        h.learn("もーにんぐ", "morning")
        assertEquals("morning", conv.candidates("もーにんぐ").first().surface)
        println("のっといこーる: $before -> ≠")
        h.clear()
    }

    @Test fun passedOverTopDrops() {
        // (3) picking the 2nd candidate penalises the 1st
        val h = conv.history
        val c0 = conv.candidates("せき").map { it.surface }
        h.penalize("せき", c0[0])
        val c1 = conv.candidates("せき").map { it.surface }
        println("せき: ${c0.take(4)} -> ${c1.take(4)}")
        assertTrue(c1[0] != c0[0])
        assertTrue(c0[0] in c1.take(6)) // dropped a little, not buried
        h.clear()
    }

    @Test fun historyRankKeyJumpsOnlyForStrongOrNearFrontPicks() {
        // a buried single pick (one explicit pick = weight 900) only moves up by its weight
        assertEquals(1.0, conv.historyRankKey(3, 900), 0.0)
        // a repeated pick (two explicit picks = 1800) goes to the front
        assertTrue(conv.historyRankKey(9, 1800) < -1_000_000)
        // a pick already in the first three slots keeps jumping to the front
        assertTrue(conv.historyRankKey(2, 450) < -1_000_000)
        // no history: the natural order
        assertEquals(5.0, conv.historyRankKey(5, 0), 0.0)
    }

    @Test fun leadCutAfterAWordComesEarlyForPartialCommits() {
        val keep = conv.config.prefixTake
        try {
            val r = "きょうはいいてんきです"
            val path = conv.bestPath(r)
            assertTrue(path.size >= 3)
            val cut = path.dropLast(1)
            val surface = cut.joinToString("") { it.second }
            val len = cut.sumOf { it.first }
            conv.config = conv.config.copy(prefixTake = 0)
            val without = conv.candidates(r).indexOfFirst { it.surface == surface && it.consumed == len }
            conv.config = conv.config.copy(prefixTake = 1)
            val cands = conv.candidates(r)
            val with = cands.indexOfFirst { it.surface == surface && it.consumed == len }
            // the lead without its last word: early in the list, and earlier than without the slot
            assertTrue(with in 1 until 8)
            assertTrue(without < 0 || without > with)
            assertEquals(Candidate.Kind.SENTENCE, cands[with].kind)
        } finally {
            conv.config = conv.config.copy(prefixTake = keep)
        }
    }

    @Test fun onePickOnAShortReadingStaysBehindTheFirst() {
        val h = conv.history
        val keep = conv.config.historyJumpMinLen
        try {
            h.clear()
            conv.config = conv.config.copy(historyJumpMinLen = 3)
            val c0 = conv.candidates("うえ").map { it.surface }
            h.learn("うえ", "↑") // one explicit pick
            val held = conv.candidates("うえ").map { it.surface }
            assertEquals(c0[0], held[0])
            assertEquals("↑", held[1])
            // a reading of three kana or more: one pick jumps to the front as before
            assertTrue(conv.historyRankKey(1, 900, readingLen = 3) < -1_000_000)
            // without the guard the one pick jumps ahead
            conv.config = conv.config.copy(historyJumpMinLen = 1)
            assertEquals("↑", conv.candidates("うえ")[0].surface)
            // picked twice: to the front
            conv.config = conv.config.copy(historyJumpMinLen = 3)
            h.learn("うえ", "↑")
            assertEquals("↑", conv.candidates("うえ")[0].surface)
        } finally {
            conv.config = conv.config.copy(historyJumpMinLen = keep)
            h.clear()
        }
    }

    @Test fun sentenceWordsAreLearnedAndUndoable() {
        // (1) words inside an accepted sentence get a light boost; (5) undo takes it back
        val h = conv.history
        val r = "とうはん"
        val first = conv.candidates(r).first().surface
        val target = conv.candidates(r).map { it.surface }.first { it != first && it.length == 2 && it != "とうはん" }
        val undo = UserHistory.Undo()
        h.learn(r, target, weight = 1, undo = undo)
        assertEquals(target, conv.candidates(r).first().surface)
        h.revert(undo)
        assertEquals(first, conv.candidates(r).first().surface)
        h.clear()
    }

    @Test fun historyMigratesFromV1() {
        val h = UserHistory()
        h.load("かんじ\t漢字\t3")
        assertEquals(6, h.count("かんじ", "漢字"))
        val again = UserHistory().apply { load(h.serialize()) }
        assertEquals(6, again.count("かんじ", "漢字"))
    }

    @Test fun completesTheWordStillBeingTypedAtTheEnd() {
        // own word learned twice: typed at the end of a longer reading, it is completed after the converted head
        repeat(2) { conv.history.learn("さぶえーじぇんと", "サブエージェント") }
        val c = conv.candidates("きょうはさぶえ")
        println("TAIL " + c.take(12).map { it.surface })
        assertTrue(c.any { it.kind == Candidate.Kind.PREDICTION && it.surface.endsWith("サブエージェント") && it.fullReading == "きょうはさぶえーじぇんと" })
        conv.history.clear()
    }

    @Test fun everyCandidateKnowsItsSource() {
        for (r in listOf("きょうはいいてんきですね", "ありが", "で", "かんじ")) {
            val c = conv.candidates(r)
            assertEquals(Candidate.Source.FIRST_SENTENCE, c.first().source)
            assertTrue(c.all { it.source != null })
            // the source is no part of equality
            assertEquals(c.first(), c.first().copy())
        }
    }

    @Test fun predictions() {
        for (r in listOf("ありが", "よろし", "けんきゅ", "しゅうしろ", "あ")) println("PRED $r -> ${conv.predictions(r).map { "${it.surface}(${it.fullReading})" }}")
        assertTrue(conv.predictions("ありが").any { it.fullReading!!.startsWith("ありがと") })
        // own phrases complete from the first character, ahead of dictionary words
        conv.history.learn("よろしくおねがいします", "よろしくお願いします")
        // picked once: from the second character; picked twice: from the first
        assertTrue(conv.predictions("よ").none { it.surface == "よろしくお願いします" })
        assertEquals("よろしくお願いします", conv.predictions("よろ").first().surface)
        conv.history.learn("よろしくおねがいします", "よろしくお願いします")
        assertEquals("よろしくお願いします", conv.predictions("よ").first().surface)
        assertEquals(Candidate.Kind.PREDICTION, conv.candidates("よろ")[1].kind)
        conv.history.clear()
    }

    /** An imported word costs PRED_USER_COST: it joins the dictionary's words by cost instead of taking the first places. */
    @Test fun importedWordDoesNotJumpTheQueue() {
        // no language model: the dictionary's own order is by entry cost, so the expected places are fixed
        val c = Converter(dict, emptyMap()).also { it.config = it.config.copy(tailPredictions = false) }
        val before = c.predictions("ありが", limit = 32).map { it.surface }
        c.userDict.add("ありがとうございます", "ARIGATO")
        val after = c.predictions("ありが", limit = 32).map { it.surface }
        println("PRED ありが: $before -> $after")
        // still listed, but behind the dictionary's cheaper words
        assertTrue(after.toString(), "ARIGATO" in after)
        assertEquals(before.first(), after.first())
        assertTrue(after.toString(), after.indexOf("ARIGATO") > 0)
    }

    /** A dictionary word seven kana past what is typed is a prediction too (maxExtra 10). */
    @Test fun dictionaryCompletionsReachTenKana() {
        assertTrue("ありがとうございます" in conv.predictions("ありが", limit = 32).map { it.surface })
        // without the language model's ranking, by cost: the longer word still comes after the shorter common ones
        val c = Converter(dict, emptyMap()).also { it.config = it.config.copy(tailPredictions = false) }
        val all = c.predictions("ありが", limit = 32).map { it.surface }
        println("PRED ありが -> $all")
        assertTrue(all.toString(), "ありがとうございます" in all)
        assertTrue(all.toString(), "ありがとう" in all)
        assertTrue(all.toString(), all.indexOf("ありがとうございます") > all.indexOf("ありがとう"))
    }

    @Test fun alignChecksGeneratedText() {
        assertEquals(listOf("私", "は", "学生", "です"), conv.align("わたしはがくせいです", "私は学生です")?.map { it.second }?.let { segs ->
            // the exact split may vary; what matters is that it spells the reading
            if (segs.joinToString("") == "私は学生です") listOf("私", "は", "学生", "です") else segs })
        assertEquals(null, conv.align("わたしはがくせいです", "私は学生でした"))   // does not spell the reading
        assertEquals(null, conv.align("わたしはがくせいです", "私は学生"))         // dropped characters
        assertTrue(conv.align("ぎっとはぶでこうかい", "GitHubで公開") != null)
        // a word only zenz knows still spells the reading kanji by kanji, and stays one word
        assertEquals(listOf(4 to "院進", 2 to "して"), conv.align("いんしんして", "院進して")?.let { segs ->
            if (segs.first() == (4 to "院進")) listOf(4 to "院進", 2 to "して") else segs })
    }

    @Test fun zipImportIsBoundedAndPicksDictionary() {
        fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
            val bo = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bo).use { z -> entries.forEach { (n, b) -> z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(b); z.closeEntry() } }
            return bo.toByteArray()
        }
        val picked = UserDictionary.unzipIfNeeded(zip("readme.txt" to "x".toByteArray(), "dictionary.txt" to "ふりっく\tFlick\tja-JP".toByteArray()))
        assertEquals("ふりっく\tFlick\tja-JP", String(picked))
        val bomb = zip("dictionary.txt" to ByteArray(UserDictionary.MAX_TEXT_BYTES + 1))   // compresses to ~32 KB
        assertTrue(bomb.size < 1_000_000)
        assertTrue(runCatching { UserDictionary.unzipIfNeeded(bomb) }.exceptionOrNull() is dev.flickime.engine.DictionaryTooLargeException)
    }

    @Test fun learning() {
        val before = conv.candidates("かんじ").map { it.surface }
        val target = before.first { it != before[0] && it != "かんじ" }
        repeat(2) { conv.history.learn("かんじ", target) }
        assertEquals(target, top("かんじ"))
        conv.history.clear()
    }

    @Test fun removedPredictionStaysRemoved() {
        conv.history.clear()
        val before = conv.predictions("ありが").map { it.surface to it.fullReading!! }
        val (s, r) = before.first { it.first == "ありがとう" }
        conv.history.block(r, s)
        assertTrue(conv.predictions("ありが").none { it.surface == s })
        // still convertible when typed out, and kept across save / load
        assertTrue(conv.candidates("ありがとう").any { it.surface == s })
        val h = UserHistory().apply { load(conv.history.serialize()) }
        assertTrue(h.isBlocked(r, s))
        conv.history.clear()
    }

    @Test fun spellsEnglishInKana() {
        assertEquals(listOf("e", "l", "i", "5"), LetterSpell.spell("いーえるあいふぁいぶ"))
        val c = conv.candidates("いーえるあいふぁいぶ").map { it.surface }
        assertTrue(c.indexOf("eli5") in 0..2 && "ELI5" in c)
        assertTrue("i" in conv.candidates("あい").map { it.surface })
        assertEquals(null, LetterSpell.spell("ありがとう"))
    }

    @Test fun predictsThroughDakutenStillToCome() {
        assertEquals(listOf("まし", "まじ"), Kana.lastKanaForms("まし"))
        assertEquals(listOf("まじ"), Kana.lastKanaForms("まじ"))
        assertEquals(listOf("いつ", "いっ", "いづ"), Kana.lastKanaForms("いつ"))
        conv.history.clear()
        repeat(3) { conv.history.learn("まじめにやって", "真面目にやって") }
        assertTrue(conv.predictions("まし").any { it.surface == "真面目にやって" })
        assertTrue(conv.predictions("まじ").any { it.surface == "真面目にやって" })
        conv.history.clear()
    }

    @Test fun repairsMaDakutenSlips() {
        conv.history.clear()
        // ゛ meant, ま hit: ありかまとう → ありがとう; ま meant, ゛ hit: いぎす → いきます
        assertTrue(conv.candidates("ありかまとう").take(2).any { it.surface == "ありがとう" })
        assertTrue("いきます" in conv.slipReadings("いぎす", emptySet()))
        // ゛ did nothing after み: すみせん with the hint → すみません
        assertTrue(conv.candidates("すみせん").let { _ -> conv.missedMaAt = setOf(2); conv.candidates("すみせん") }.take(2).any { it.surface.contains("ません") })
        conv.missedMaAt = emptySet()
    }

    @Test fun repairsWaDakutenSlips() {
        conv.history.clear()
        // わ sits right of ゛: ゛ meant, わ hit (ありかわとう → ありがとう); わ meant, ゛ hit (がいい → かわいい);
        // ゛ did nothing after ん (かんいい → かんわいい)
        assertTrue("ありがとう" in conv.slipReadings("ありかわとう", emptySet()))
        assertTrue("かわいい" in conv.slipReadings("がいい", emptySet()))
        assertTrue("かんわいい" in conv.slipReadings("かんいい", setOf(2)))
        // where ゛ did nothing comes first, so many voiced kana never push it out of the list
        val long = "がぎぐげござじずぜぞだぢづでど"
        assertEquals(long.substring(0, 3) + "ま" + long.substring(3), conv.slipReadings(long, setOf(3)).first())
        assertTrue(long.substring(0, 3) + "わ" + long.substring(3) in conv.slipReadings(long, setOf(3)))
        val wa = conv.config.waSlipFixes
        conv.config = conv.config.copy(waSlipFixes = false)
        try {
            assertTrue("かわいい" !in conv.slipReadings("がいい", emptySet()))
            assertTrue("いきます" in conv.slipReadings("いぎす", emptySet()))
        } finally {
            conv.config = conv.config.copy(waSlipFixes = wa)
        }
    }

    @Test fun missedDakutenStaysBeforeWhatIsTypedAfterIt() {
        // すみ + ゛ (did nothing: ま meant after み) + せん → the ま goes between み and せ (すみません)
        assertEquals(setOf(2), Converter.missedAfterEdit(setOf(2), 2, 1))
        assertEquals(setOf(2), Converter.missedAfterEdit(setOf(2), 3, 1))
        // typed before it (the caret moved back): it moves with the text
        assertEquals(setOf(3), Converter.missedAfterEdit(setOf(2), 1, 1))
        assertEquals(setOf(1), Converter.missedAfterEdit(setOf(3), 0, -2))
    }

    @Test fun keySlipNeighbours() {
        // the kana block: あかさ / たなは / まやら / ゛わ、 — the same flick on the key above / below / left / right
        assertEquals("かたはや", KeySlips.neighbours('な'))
        assertEquals("きちひ「", KeySlips.neighbours('に')) // や's left flick is 「 (never put back: see below)
        assertEquals("あさまら", KeySlips.diagonals('な'))
        assertEquals("かくけこ", KeySlips.sameKey('き'))
        assertEquals("", KeySlips.neighbours('が'))
        // ー is the right flick of わ: ん ⇄ ー is another flick of the same key (らんめん → らーめん)
        assertTrue('ー' in KeySlips.sameKey('ん'))
        assertEquals("わをん", KeySlips.sameKey('ー'))
        // 「」 are the left / right flicks of や: 」 on the key left of ら is a slip for れ (だ」が → だれが)
        assertEquals("ねめれー", KeySlips.neighbours('」'))
        assertEquals("やゆ」よ", KeySlips.sameKey('「'))
        assertTrue('」' in KeySlips.neighbours('れ'))
    }

    @Test fun repairsABracketTypedForAKana() {
        conv.history.clear()
        // what zenz chooses from (Converter.zenzSlip: gate 0, the best 3)
        val fixes = conv.slipRepairs("だ」がきたの", conv.config.zenzSlipGate, emptySet(), conv.config.zenzSlipCandidates)
        assertTrue(fixes.any { it.reading == "だれがきたの" && it.sentence.surface.startsWith("誰が") })
        val brackets = conv.config.bracketSlipFixes
        conv.config = conv.config.copy(bracketSlipFixes = false)
        try {
            assertTrue(conv.slipRepairs("だ」がきたの", conv.config.zenzSlipGate, emptySet(), conv.config.zenzSlipCandidates).none { it.reading == "だれがきたの" })
        } finally {
            conv.config = conv.config.copy(bracketSlipFixes = brackets)
        }
        // a bracket is never put back for a kana
        assertTrue(conv.slipRepairs("これがいい", 0, emptySet(), 5).none { '」' in it.reading || '「' in it.reading })
    }

    @Test fun repairsAKanaOnANeighbouringKey() {
        conv.history.clear()
        // し → き (か is left of さ, same flick): かいきゃにいく → 会社に行く; the reading as it was meant
        assertEquals("会社に行く", conv.slipFix("かいきゃにいく")?.surface)
        assertEquals("かいしゃにいく", conv.slipRepair("かいきゃにいく")?.reading)
        // without zenz's verdict the bar only offers the narrow repairs, unless asked to (then second)
        assertTrue(conv.candidates("かいきゃにいく").none { it.source == Candidate.Source.REPAIR })
        val ngramWide = conv.config.ngramWideSlips
        conv.config = conv.config.copy(ngramWideSlips = true)
        try {
            val cands = conv.candidates("かいきゃにいく")
            assertEquals("会社に行く", cands[1].surface)
            assertEquals(Candidate.Source.REPAIR, cands[1].source)
        } finally {
            conv.config = conv.config.copy(ngramWideSlips = ngramWide)
        }
        // correctly typed text gets no repair
        assertTrue(conv.slipFix("でんしゃにのる") == null)
        val keySlips = conv.config.keySlipFixes
        conv.config = conv.config.copy(keySlipFixes = false)
        try {
            assertTrue(conv.slipFix("かいきゃにいく") == null)
        } finally {
            conv.config = conv.config.copy(keySlipFixes = keySlips)
        }
    }

    @Test fun repairsAnotherFlickOfTheSameKey() {
        conv.history.clear()
        // う → お (the same key, flicked down instead of up): きょおはいいてんき → 今日はいい天気
        assertEquals("今日はいい天気", conv.slipFix("きょおはいいてんき")?.surface)
        assertEquals("きょうはいいてんき", conv.slipRepair("きょおはいいてんき")?.reading)
        // only zenz's verdict offers it (a wide repair), and not when switched off
        assertTrue(conv.slipFix("きょおはいいてんき", wide = false) == null)
        val pen = conv.config.flickSlipPenalty
        conv.config = conv.config.copy(flickSlipPenalty = -1)
        try {
            assertTrue(conv.slipFix("きょおはいいてんき")?.surface != "今日はいい天気")
        } finally {
            conv.config = conv.config.copy(flickSlipPenalty = pen)
        }
    }

    @Test fun leftWordIsTheFirstWordsContext() {
        conv.history.clear()
        val r = "はいいてんきです"
        fun scored(ctx: String) = conv.sentences(r, ctx).map { it.surface to it.score }
        val fresh = scored("")
        val mode = conv.config.leftContext
        conv.leftWord = CommitLearning.Word("きょう", "今日")
        conv.config = conv.config.copy(leftContext = 1)
        try {
            // only while the text before the composition ends with the word
            assertEquals(fresh, scored("明日"))
            assertTrue(scored("今日") != fresh)
            conv.config = conv.config.copy(leftContext = 0)
            assertEquals(fresh, scored("今日"))
        } finally {
            conv.leftWord = null
            conv.config = conv.config.copy(leftContext = mode)
        }
    }

    @Test fun slipRepairsListsSeveralDistinctConversions() {
        conv.history.clear()
        // what zenz chooses from: the best repairs, distinct conversions, best n-gram first
        val one = conv.slipRepairs("かいきゃにいく", 0, emptySet(), 1)
        val three = conv.slipRepairs("かいきゃにいく", 0, emptySet(), 3)
        assertEquals(1, one.size)
        assertTrue(three.size in 1..3)
        assertEquals(one[0].sentence.surface, three[0].sentence.surface)
        assertTrue(three.any { it.sentence.surface == "会社に行く" })
        assertEquals(three.size, three.map { it.sentence.surface }.distinct().size)
        assertTrue(three.zipWithNext().all { (a, b) -> a.sentence.score <= b.sentence.score })
        assertTrue(conv.slipRepairs("でんしゃにのる", conv.config.slipPenalty, emptySet(), 3).isEmpty())
    }

    @Test fun kanaPiecesThatAreNoWordAreNotLearned() {
        // a kana stretch over several words (a piece of an aligned sentence) teaches nothing
        assertTrue(!conv.worthLearning("をいい", "をいい"))
        // a real word kept in kana, and any conversion, are learned
        assertTrue(conv.worthLearning("わけ", "わけ"))
        assertTrue(conv.worthLearning("き", "気"))
    }

    @Test fun repairsForgottenMarks() {
        conv.history.clear()
        // one ゛ / ゜ / 小 forgotten anywhere: しやしん → しゃしん, ちよっと → ちょっと, はんごう → ばんごう
        for ((typed, want) in listOf("しやしんをとる" to "写真", "ちよっとまって" to "ちょっと待って", "でんわはんごう" to "電話番号")) {
            val top = conv.candidates(typed).take(2).map { it.surface }
            println("FORGOT $typed -> $top")
            assertTrue("$typed -> $top", top.any { want in it })
        }
        // correctly typed text gets no repair
        assertTrue(conv.slipFix("きょうはいいてんきですね") == null)
    }

    @Test fun reconversionsOfferOneWordSwaps() {
        conv.history.clear()
        val cands = conv.candidates("せんせいのこうえん").map { it.surface }
        assertTrue("先生の講演" in cands && "先生の公演" in cands)
    }

    @Test fun shortPlainKanaStaysFirst() {
        conv.history.clear()
        // one- and two-kana readings where the n-gram model prefers the plain kana keep it first
        assertEquals("で", top("で"))
        assertEquals("と", top("と"))
    }

    @Test fun kanaFirstMarginNeedsZenz() {
        conv.history.clear()
        // the "the conversion is far behind the kana" rule is gated on zenz: without a re-ranker a
        // natural conversion keeps the first slot as before (Enter still commits the plain kana)
        val r = "きょうはいいてんきですね"
        assertTrue(top(r) != r)
    }

    @Test fun dictionaryEntryMatchesExactSurface() {
        val w = dict.entry("わたしはがくせいです", 0, 3, "私")
        assertTrue(w >= 0 && dict.surface(w) == "私")
        val s = dict.entry("わたしはがくせいです", 4, 4, "学生")
        assertTrue(s >= 0 && dict.surface(s) == "学生")
        assertEquals(-1, dict.entry("わたしはがくせいです", 0, 3, "存在しない"))
        assertEquals(-1, dict.entry("zzz", 0, 3, "zzz"))
    }

    @Test fun sameSplitBudgetAndBrokenAlternativesStayDeferred() {
        conv.history.clear()
        val readings = listOf("わたしはがくせいです", "きょうはいいてんきですね")
        var sawDeferredSameSplit = false
        try {
            for (r in readings) {
                val base = conv.candidates(r)
                assertTrue(base.all { it.source != null })
                conv.config = conv.config.copy(singleSegmentCharBudget = Int.MAX_VALUE)
                val unbudgeted = conv.candidates(r)
                conv.config = conv.config.copy(singleSegmentCharBudget = 1)
                val tight = conv.candidates(r)
                // deferred alternatives stay reachable at the end rather than being dropped
                assertTrue(
                    tight.map { it.surface to it.consumed }.toSet()
                        .containsAll(unbudgeted.map { it.surface to it.consumed }.toSet()),
                )
                val leadSplit = unbudgeted.first { it.kind == Candidate.Kind.SENTENCE }.segments?.map { it.first } ?: continue
                val primeSources = setOf(Candidate.Source.RUNNER_UP, Candidate.Source.ALT_SENTENCE)
                val sameSplitPrimeUnbudgeted = unbudgeted.filter {
                    it.source in primeSources && it.segments?.map { s -> s.first } == leadSplit
                }
                val sameSplitPrimeTight = tight.filter {
                    it.source in primeSources && it.segments?.map { s -> s.first } == leadSplit
                }
                if (sameSplitPrimeUnbudgeted.size >= 2) {
                    assertEquals(1, sameSplitPrimeTight.size)
                    assertEquals(sameSplitPrimeUnbudgeted.first().surface, sameSplitPrimeTight.first().surface)
                    val firstAltIdx = tight.indexOfFirst { it.source in primeSources }
                    assertTrue(firstAltIdx >= 0)
                    assertTrue(sameSplitPrimeUnbudgeted.drop(1).all { extra ->
                        val idx = tight.indexOfFirst { it.surface == extra.surface && it.consumed == extra.consumed }
                        idx > firstAltIdx && tight[idx].source !in primeSources
                    })
                    assertTrue(tight.any { it.source == Candidate.Source.DEFERRED_ALT })
                    sawDeferredSameSplit = true
                }
            }
            assertTrue(sawDeferredSameSplit)
        } finally {
            conv.config = conv.config.copy(singleSegmentCharBudget = 10)
        }
    }

    @Test
    fun letterSpellLookupAndAlign() {
        assertEquals("m", LetterSpell.lookup("えむ"))
        assertEquals("6", LetterSpell.lookup("しっくす"))
        assertEquals(null, LetterSpell.lookup("あ"))

        // えむあい is also MI in en.tsv (from 12/11), so either split is right
        for ((s, six) in listOf("MI6" to "6", "ＭＩ６" to "６")) {
            val a = conv.align("えむあいしっくす", s)!!
            assertEquals(8, a.sumOf { it.first })
            assertEquals(s, a.joinToString("") { it.second })
            assertEquals(4 to six, a.last())
        }
        val aNum = conv.align("いちまん", "10000")!!
        assertEquals(4, aNum.sumOf { it.first })
        assertEquals("10000", aNum.joinToString("") { it.second })
        val aMan = conv.align("いちまん", "1万")!!
        assertEquals(4, aMan.sumOf { it.first })
        assertEquals("1万", aMan.joinToString("") { it.second })
        assertEquals(null, conv.align("きょう", "全然違う"))
    }

    @Test
    fun slipFixRepairsUserDictWordAndKeepsFirstSentence() {
        conv.history.clear()
        conv.userDict.clear()
        try {
            // Custom out-of-dictionary word with a voiced kana; typing without ゛ should repair to slot #2
            conv.userDict.add("ざぶとんぷろ", "座布団プロ")
            val fix = conv.slipFix("きょうはさぶとんぷろをつかう")
            assertEquals("今日は座布団プロを使う", fix?.surface)
            val cands = conv.candidates("きょうはさぶとんぷろをつかう")
            assertTrue(cands.size >= 2)
            assertEquals(Candidate.Source.FIRST_SENTENCE, cands[0].source)
            assertEquals("今日は座布団プロを使う", cands[1].surface)
            assertEquals(Candidate.Source.REPAIR, cands[1].source)
        } finally {
            conv.userDict.clear()
            conv.history.clear()
        }
    }

    @Test
    fun pickLiveCandidateSkipsPredictionsAndPartials() {
        val list = listOf(
            Candidate("おはようございます", 4, Candidate.Kind.PREDICTION, fullReading = "おはようございます"),
            Candidate("お早", 2, Candidate.Kind.WORD),
            Candidate("おはよう", 4, Candidate.Kind.SENTENCE),
        )
        assertEquals("おはよう", Converter.pickLiveCandidate(list, 4)?.surface)
        assertEquals(null, Converter.pickLiveCandidate(list.take(2), 4))
        assertEquals(null, Converter.pickLiveCandidate(emptyList(), 4))
    }

    @Test
    fun theJoinedSentenceStandsAfterTheLeftCandidatesInTheSplitBar() {
        // what the log's joined_rank is: where the sentence ⏎ commits stands in the ◀ bar (1.47: after the left half's words)
        val sp = conv.liveSplit("きょうはくるまでいく", 6)
        val at = sp.candidates.indexOf(sp.joined!!)
        assertTrue(at > 0)
        assertTrue(sp.candidates.subList(0, at).all { it.consumed == 6 })
    }

    @Test
    fun liveSplitChangesBoundaryAndMaintainsInvariants() {
        val r = "きょうはくるまでいく"
        val s6 = conv.liveSplit(r, 6) // きょうはくる | までいく
        val s7 = conv.liveSplit(r, 7) // きょうはくるま | でいく
        assertEquals(s6.leftSurface + s6.rightSurface, s6.joined!!.surface)
        assertEquals(r.length, s6.joined!!.consumed)
        assertEquals(Candidate.Kind.SENTENCE, s6.joined!!.kind)
        assertEquals(r.length, s6.joined!!.segments!!.sumOf { it.first })
        assertEquals(s6.joined!!.surface, s6.joined!!.segments!!.joinToString("") { it.second })

        assertEquals(s7.leftSurface + s7.rightSurface, s7.joined!!.surface)
        assertTrue(s6.leftSurface.endsWith("来る") || s6.leftSurface.endsWith("くる"))
        assertTrue(s6.rightSurface.startsWith("まで"))
        assertTrue(s7.leftSurface.endsWith("車"))
        assertTrue(s6.leftSurface != s7.leftSurface || s6.rightSurface != s7.rightSurface)

        for (k in 1 until r.length) {
            val sp = conv.liveSplit(r, k)
            assertTrue(sp.candidates.isNotEmpty())
            val head = sp.joined!!
            assertTrue(head in sp.candidates)
            assertEquals(sp.leftSurface + sp.rightSurface, head.surface)
            assertEquals(r.length, head.consumed)
            assertEquals(Candidate.Kind.SENTENCE, head.kind)
            assertEquals(r.length, head.segments!!.sumOf { it.first })
            assertEquals(head.surface, head.segments!!.joinToString("") { it.second })
            assertTrue(head.kind != Candidate.Kind.PREDICTION)
            assertTrue(sp.candidates.any { it.kind == Candidate.Kind.KANA && it.surface == r && it.consumed == r.length })
        }
    }

    @Test
    fun shouldRunLiveZenzSkipsShortReadingsAndStronglyLearnedPicks() {
        conv.history.clear()
        val saved = conv.config.liveZenzSkipPicks
        try {
            // one character: the service never schedules zenz for it
            assertFalse(conv.shouldRunLiveZenz("あ"))
            // no history: the pass runs exactly when zenz has more than one sentence to reorder
            for (r in listOf("きょうはくるまでいく", "にほんごにゅうりょく", "あした")) {
                assertEquals(conv.sentences(r).size >= 2, conv.shouldRunLiveZenz(r))
            }
            // the exact live top-1 picked three times is a high-confidence n-gram choice: skip zenz
            val r = "きょうはくるまでいく"
            assertTrue(conv.sentences(r).size >= 2)
            val top = Converter.pickLiveCandidate(conv.candidates(r), r.length)!!.surface
            conv.config = conv.config.copy(liveZenzSkipPicks = 3)
            repeat(2) { conv.history.learn(r, top, weight = 1) }
            assertTrue(conv.shouldRunLiveZenz(r))
            conv.history.learn(r, top, weight = 1)
            assertFalse(conv.shouldRunLiveZenz(r))
            // the knob turns the rule off
            conv.config = conv.config.copy(liveZenzSkipPicks = 0)
            assertTrue(conv.shouldRunLiveZenz(r))
        } finally {
            conv.config = conv.config.copy(liveZenzSkipPicks = saved)
            conv.history.clear()
        }
    }

    @Test
    fun surfaceToReadingOffsetMapsBoundariesAndMidSegments() {
        val segs = listOf(3 to "今日", 1 to "は", 3 to "車", 1 to "で", 2 to "行く")
        // Boundaries: "今日|は|車|で|行く" (surfaceLen=7, readingLen=10)
        assertEquals(0, Converter.surfaceToReadingOffset(0, 7, 10, segs))
        assertEquals(3, Converter.surfaceToReadingOffset(2, 7, 10, segs))
        assertEquals(4, Converter.surfaceToReadingOffset(3, 7, 10, segs))
        assertEquals(7, Converter.surfaceToReadingOffset(4, 7, 10, segs))
        assertEquals(8, Converter.surfaceToReadingOffset(5, 7, 10, segs))
        assertEquals(10, Converter.surfaceToReadingOffset(7, 7, 10, segs))

        // Mid-segment proportional interpolation
        assertEquals(2, Converter.surfaceToReadingOffset(1, 7, 10, segs)) // middle of "今日"(3)
        assertEquals(9, Converter.surfaceToReadingOffset(6, 7, 10, segs)) // middle of "行く"(2)
        assertEquals(2, Converter.surfaceToReadingOffset(1, 2, 4, listOf(4 to "学生")))
        assertEquals(1, Converter.surfaceToReadingOffset(1, 3, 4, listOf(4 to "日本語")))
        assertEquals(3, Converter.surfaceToReadingOffset(2, 3, 4, listOf(4 to "日本語")))

        // Trailing raw kana past segments
        assertEquals(3, Converter.surfaceToReadingOffset(2, 3, 4, listOf(3 to "今日")))
        assertEquals(4, Converter.surfaceToReadingOffset(3, 3, 4, listOf(3 to "今日")))

        // Fallback without segments & bounds clamping
        assertEquals(2, Converter.surfaceToReadingOffset(1, 2, 4, null))
        assertEquals(0, Converter.surfaceToReadingOffset(-2, 7, 10, segs))
        assertEquals(10, Converter.surfaceToReadingOffset(20, 7, 10, segs))
        assertEquals(0, Converter.surfaceToReadingOffset(1, 7, 0, segs))
    }

    @Test
    fun pathsPastTheBarStayReachableAtTheEnd() {
        conv.history.clear()
        val r = "きょうはいいてんきですね"
        val c = conv.candidates(r)
        assertEquals(Candidate.Source.FIRST_SENTENCE, c.first().source)
        // prefix completions kept as predictions on their own reading (last-resort entries)
        assertTrue(c.any { it.kind == Candidate.Kind.PREDICTION && it.fullReading != null && it.consumed in 1 until r.length })
        // when the ranking keeps only the best path, the other N-best paths are still listed
        conv.config = conv.config.copy(nbestKeep = 1)
        try {
            val r2 = "あしたはきょうよりさむいですね"
            val c2 = conv.candidates(r2)
            assertTrue(c2.any { it.kind == Candidate.Kind.SENTENCE && it.consumed == r2.length && it.source == Candidate.Source.DEFERRED_ALT })
        } finally {
            conv.config = conv.config.copy(nbestKeep = Converter.NBEST)
        }
    }

    @Test fun unsureSpansMarkOnlyTheWordThatDiffers() {
        val keep = conv.config.unsureGapNgram
        try {
            val shown = conv.sentences("きかいを").first { it.surface != "きかいを" }.surface
            // every other sentence counts as close: only the word they spell differently is marked, not を
            conv.config = conv.config.copy(unsureGapNgram = 1_000_000)
            assertEquals(listOf(0..1), conv.unsureSpans("きかいを", shown))
            // nothing close: no mark
            conv.config = conv.config.copy(unsureGapNgram = 0)
            assertEquals(emptyList<IntRange>(), conv.unsureSpans("きかいを", shown))
            // the kana itself, or text that is not one of the ranked sentences (a repair, a learned pick): no mark
            conv.config = conv.config.copy(unsureGapNgram = 1_000_000)
            assertEquals(emptyList<IntRange>(), conv.unsureSpans("きかいを", "きかいを"))
            assertEquals(emptyList<IntRange>(), conv.unsureSpans("きかいを", "全然違う"))
        } finally {
            conv.config = conv.config.copy(unsureGapNgram = keep)
        }
    }

    @Test
    fun wordBucketsFollowZenzOrderAndKeepTheRestAfter() {
        val words = listOf("記者", "汽車", "帰社", "貴社")
        // zenz has not run: the dictionary order stays
        assertEquals(words, Converter.zenzOrdered(words, null))
        // zenz scored 貴社 best and 記者 later (among sentences it also scored); the others keep their order after
        val order = mapOf("きしゃがきた" to 0, "貴社" to 1, "記者が来た" to 2, "記者" to 3)
        assertEquals(listOf("貴社", "記者", "汽車", "帰社"), Converter.zenzOrdered(words, order))
    }

    @Test
    fun brokenLookingSentencesAreTold() {
        // an unknown katakana word the n-gram cut into kana and kanji
        for (s in listOf("素ーぱー", "もーニング", "ぷロンプト", "Ze2すと")) assertTrue(s, Converter.looksBroken(s))
        // a particle before a katakana word, casual long marks and plain katakana are fine
        for (s in listOf("をクリック", "でメール", "すげー", "コーヒー", "カーネル", "A4の紙", "iPhone15が")) assertFalse(s, Converter.looksBroken(s))
    }

    @Test
    fun partialCommitsAreScoredInTheSplitBarToo() {
        val typed = "きょうはくるまでいく"
        val split = conv.liveSplit(typed, 4)
        // no zenz: the bar ◀ shows is liveSplit's (the joined sentence, then the left half's candidates)
        assertEquals(split.candidates.map { it.surface to it.consumed }, ConvEval.shownSplit(conv, typed, 4, "").map { it.surface to it.consumed })
        val want = split.candidates.indexOfFirst { it.consumed == 4 && it.surface == split.leftSurface } + 1
        assertTrue(want in 1..ConvEval.visibleCount(split.candidates))
        val s = ConvEval.Score("t", "dev")
        ConvEval.score(s, conv, "1", "きょうは", "", listOf(split.leftSurface), typed)
        assertEquals(1, s.part)
        assertEquals(1, s.partSplit)
        assertEquals(1, s.partAny)
        assertTrue(s.detail.toString(), s.detail.contains("\tsplit=$want/"))
    }

    @Test
    fun splitBarCanPutTheJoinedSentenceAfterTheLeftCandidates() {
        val typed = "きょうはくるまでいく"
        val keep = conv.config.splitJoinedAt
        try {
            conv.config = conv.config.copy(splitJoinedAt = 0)
            val before = conv.liveSplit(typed, 4)
            assertEquals(typed.length, before.candidates.first().consumed)
            assertEquals(before.candidates.first(), before.joined)
            // the default: after the left half's candidates
            conv.config = conv.config.copy(splitJoinedAt = ConverterConfig.JOINED_AFTER_LEFT)
            val last = conv.liveSplit(typed, 4)
            val at = last.candidates.indexOf(last.joined)
            assertTrue(at > 0 && last.candidates.subList(0, at).all { it.consumed == 4 })
            assertEquals(before.joined, last.joined)
            conv.config = conv.config.copy(splitJoinedAt = 1)
            val after = conv.liveSplit(typed, 4)
            // the left half's lead first, the joined sentence second; the same candidates otherwise
            assertEquals(4, after.candidates[0].consumed)
            assertEquals(before.joined, after.candidates[1])
            assertEquals(before.joined, after.joined)
            assertEquals(before.candidates.map { it.surface to it.consumed }.toSet(), after.candidates.map { it.surface to it.consumed }.toSet())
        } finally { conv.config = conv.config.copy(splitJoinedAt = keep) }
    }

    @Test
    fun theTuningWithoutOverridesIsTheAppDefault() {
        // the eval harness and the app must start from the same tuning
        assertEquals(ConverterConfig(), ConverterConfig.fromEnv { null })
        assertEquals(ConverterConfig.JOINED_AFTER_LEFT, ConverterConfig().splitJoinedAt)
        val c = ConverterConfig.fromEnv { if (it == "EVAL_ZENZ_KATA_FIRST") "0" else null }
        assertEquals(ConverterConfig().copy(zenzKataFirst = false), c)
    }

    @Test
    fun looksBrokenLeavesOrdinaryWritingAlone() {
        // stretched words, お / ご before katakana, proper nouns, model numbers: written that way on purpose
        val ordinary = listOf(
            "長ーい", "寒ーく", "遅ーっ", "すごーい！", "すげーカッコいい", "ちょーウケる", "やべーゲーム",
            "おススメ", "おトク", "ごハン", "東京スカイツリー", "ディズニーランド", "スーパーで買った", "コーヒー",
            "A4サイズ", "iPhone15プロ", "PS5ソフト", "第3回", "Windows11の",
        )
        for (s in ordinary) assertFalse(s, Converter.looksBroken(s))
        // what it is there for: an unknown katakana word the n-gram cut into kana and kanji
        for (s in listOf("素ーぱー", "もーニング", "ぷロンプト", "Ze2す", "今日は素ーぱーへ")) assertTrue(s, Converter.looksBroken(s))
    }
}
