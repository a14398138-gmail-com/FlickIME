package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Verifies that optimized fast paths (prefix narrowing, FNV hash streaming, interpolation search,
 * JaNumbers prefix rejection, Kana tables, GlideDecoder bucketing, and Zenz unified score+generate)
 * preserve exact behavior.
 */
class OptimizationEquivalenceTest {
    private val assets = File("src/main/assets")
    private fun map(name: String) = RandomAccessFile(File(assets, name), "r").use {
        it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
    }

    @Test fun dictionaryPrefixAndHashParity() {
        val dict = Dictionary(map("dict.bin"), map("conn.bin"))
        val samples = listOf(
            "あ", "あい", "ありがとう", "きょうはいい", "くろーど", "しそうし",
            "ー", "ん", "ゔ", "てーま", "がっこう", "zzzz", "123",
        )
        for (s in samples) {
            var pr = dict.prefixStart(s[0])
            for (len in 1..s.length) {
                if (len > 1) pr = dict.prefixStep(pr, len - 1, s[len - 1], s[0])
                val rIdx = if (Dictionary.isEmptyRange(pr)) -1 else dict.exactAt(pr, len)
                val range = dict.range(s, 0, len)
                if (range == null) {
                    assertEquals("mismatch for ${s.substring(0, len)}", -1, rIdx)
                } else {
                    assertTrue("expected match for ${s.substring(0, len)}", rIdx >= 0)
                    assertEquals(range.first, dict.entryStart(rIdx))
                    assertEquals(range.last + 1, dict.entryEnd(rIdx))
                    val rStr = dict.reading(rIdx)
                    assertEquals(s.substring(0, len), rStr)
                    for (e in range) {
                        val surf = dict.surface(e)
                        assertEquals(LanguageModel.hash(surf + '\u0001' + rStr), dict.hashForLm(rIdx, e))
                        assertEquals(surf.all { it in 'ぁ'..'ゖ' }, dict.isSurfaceHiragana(e))
                    }
                }
            }
        }
    }

    @Test fun languageModelAllocationFreeParity() {
        val lm = LanguageModel(map("lm.bin"))
        val pairs = listOf(
            "私" to "わたし", "学生" to "がくせい", "です" to "です", "は" to "は",
            "思想史" to "しそうし", "研究" to "けんきゅう", "未知語XYZ" to "みちご",
            "。" to "。", "！" to "！",
        )
        for ((surf, read) in pairs) {
            val h1 = LanguageModel.hash(surf + '\u0001' + read)
            val h2 = LanguageModel.hash(surf, read)
            assertEquals(h1, h2)
            assertEquals(lm.knows(surf + '\u0001' + read), lm.knows(surf, read))
            val boxed = lm.unigram(surf + '\u0001' + read)
            val unboxed = lm.unigramCost(surf, read)
            assertEquals(boxed ?: -1, unboxed)
            val padded = "ああ" + read + "いい"
            assertEquals(h1, LanguageModel.hash(surf, padded, 2, 2 + read.length))
        }
        // Check bigram & trigram cost consistency with unigram index hints
        val hu = LanguageModel.hash("私", "わたし")
        val hv = LanguageModel.hash("は", "は")
        val hw = LanguageModel.hash("学生", "がくせい")
        assertEquals(lm.cost(hu, hv), lm.costBigram(hu, lm.unigramIndex(hu), hv, lm.unigramIndex(hv)))
        assertEquals(lm.cost(hu, hv, hw), lm.costTrigram(hu, hv, hw, lm.unigramIndex(hv), lm.unigramIndex(hw)))
    }

    @Test fun jaNumbersFastPathParity() {
        // Every single entry in JaNumbers.small and JaNumbers.words must be found by JaNumbers.at()
        for ((k, v) in JaNumbers.small) {
            val hits = JaNumbers.at(k, 0)
            assertTrue("missing small $k -> $v in $hits", hits.any { it.first == k.length && it.second == v })
        }
        for ((k, v) in JaNumbers.words) {
            val hits = JaNumbers.at(k, 0)
            assertTrue("missing word $k -> $v in $hits", hits.any { it.first == k.length && it.second == v })
        }
        // Non-number prefixes should return empty
        assertTrue(JaNumbers.at("わたしはがくせい", 0).isEmpty())
        assertTrue(JaNumbers.at("ありがとう", 0).isEmpty())
    }

    @Test fun kanaTablesAndConversions() {
        assertEquals("アイウエオヴァァー123abc", Kana.toKatakana("あいうえおゔぁァー123abc"))
        assertEquals("あいうえおゔぁー123abc", Kana.toHiragana("アイウエオヴァー123abc"))
        assertEquals('か', Kana.baseForm('が'))
        assertEquals('は', Kana.baseForm('ぱ'))
        assertEquals('つ', Kana.baseForm('っ'))
        assertEquals('う', Kana.baseForm('ゔ'))
        assertEquals(null, Kana.baseForm('あ'))
        assertEquals("が", Kana.markedForms('か'))
        assertEquals("ばぱ", Kana.markedForms('は'))
        assertEquals("っづ", Kana.markedForms('つ'))
        assertEquals(listOf("かき", "かぎ"), Kana.lastKanaForms("かき"))
        assertEquals(null, Kana.markedForms('ん'))
    }

    @Test fun glideCompleteAndRoundtrip() {
        val d = GlideDecoder(listOf("the", "thanks", "thank", "that", "there", "apple", "app", "apply"))
        assertEquals(listOf("thank", "thanks"), d.complete("thank"))
        d.learn("apple", previous = "eat")
        d.learn("apple", previous = "eat")
        assertEquals(listOf("apple"), d.nextWords("eat"))
        val saved = d.serialize()
        val d2 = GlideDecoder(listOf("the", "thanks", "thank", "that", "there", "apple", "app", "apply"))
        d2.load(saved)
        assertEquals(listOf("apple"), d2.nextWords("eat"))
        d2.block("apple")
        assertFalse("apple" in d2.complete("app"))
        assertFalse("apple" in d2.nextWords("eat"))
    }

    @Test fun zenzScoreAndGenerateParityAndCancel() {
        val lib = System.getenv("ZENZ_LIB")
        val model = System.getenv("ZENZ_MODEL")
        assumeTrue(!lib.isNullOrEmpty() && !model.isNullOrEmpty())
        System.load(lib!!)
        val z = Zenz.load(model!!, 2)
        assertNotNull(z)
        z!!
        try {
            val cases = listOf(
                Triple("わたしはがくせいです", "", listOf("私は学生です", "渡しは学生です", "わたしは学生です")),
                Triple("きょうはいいてんき", "", listOf("今日は良い天気", "今日はいい天気", "京はいい天気")),
                // Divergent case: none of the candidates matches the true greedy output
                Triple("ありがとう", "", listOf("有りが当", "蟻が十")),
            )
            for ((r, ctx, cands) in cases) {
                val expectedNll = z.score(r, ctx, cands)
                val expectedGen = z.generate(r, ctx)
                val sg = z.scoreAndGenerate(r, ctx, cands)
                assertNotNull("scoreAndGenerate returned null for $r", sg)
                assertEquals("greedy mismatch for $r", expectedGen, sg!!.generated)
                assertNotNull(expectedNll)
                for (i in cands.indices) {
                    assertEquals("NLL mismatch at $i for $r", expectedNll!![i], sg.nlls[i], 0.05f)
                }
                if (expectedGen != null && !sg.genNll.isNaN()) {
                    val genScore = z.score(r, ctx, listOf(expectedGen))!![0]
                    assertEquals("genNll mismatch for $r", genScore, sg.genNll, 0.05f)
                }
            }
            // Verify cancel() is safe when idle and does not corrupt subsequent calls
            z.cancel()
            val afterCancel = z.scoreAndGenerate("わたしはがくせいです", "", listOf("私は学生です", "渡しは学生です"))
            assertNotNull(afterCancel)
            assertTrue(afterCancel!!.nlls[0] < afterCancel.nlls[1])
        } finally {
            z.close()
        }
    }
}
