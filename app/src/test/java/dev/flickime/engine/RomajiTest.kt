package dev.flickime.engine

import dev.flickime.Action
import dev.flickime.KeyLayout
import dev.flickime.Layouts
import dev.flickime.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomajiTest {
    private fun type(seq: String): String {
        val sb = StringBuilder()
        var pos = 0
        for (ch in seq) {
            pos = Romaji.feed(sb, pos, ch.toString())
        }
        return sb.toString()
    }

    @Test
    fun basicGojuonAndDakuten() {
        assertEquals("あいうえお", type("aiueo"))
        assertEquals("かきくけこ", type("kakikukeko"))
        assertEquals("さしすせそ", type("sashisuseso"))
        assertEquals("しじつづふぶぷ", type("sijituduhubupu"))
        assertEquals("たちつてと", type("tachitsuteto"))
        assertEquals("ちつふ", type("tituha".dropLast(2) + "hu"))
        assertEquals("なにぬねの", type("naninuneno"))
        assertEquals("はひふへほ", type("hahifuheho"))
        assertEquals("まみむめも", type("mamimumemo"))
        assertEquals("やゆよ", type("yayuyo"))
        assertEquals("らりるれろ", type("rarirurero"))
        assertEquals("わを", type("wawo"))
        assertEquals("がぎぐげござじずぜぞだぢづでどばびぶべぼぱぴぷぺぽ", type("gagigugegozajizuzezodadidudedobabibubebopapipupepo"))
    }

    @Test
    fun hepburnKunreiAndCSeries() {
        assertEquals("しちつふじ", type("sitituhuzi"))
        assertEquals("かしくせこちゃちちゅちぇちょ", type("cacicucecochachichuchecho"))
        assertEquals("ちゃちぃちゅちぇちょ", type("cyacyicyucyecyo"))
    }

    @Test
    fun yoonAndForeignSounds() {
        assertEquals("きゃきゅきょしゃしゅしょちゃちゅちょにゃにゅにょひゃひゅひょみゃみゅみょりゃりゅりょ",
            type("kyakyukyoshashushochachuchonyanyunyohyahyuhyomyamyumyoryaryuryo"))
        assertEquals("じゃじじゅじぇじょ", type("jajijujejo"))
        assertEquals("ふぁふぃふふぇふぉ", type("fafifufefo"))
        assertEquals("てぃでぃとぅどぅ", type("thidhitwudwu"))
        assertEquals("ゔぁゔぃゔゔぇゔぉ", type("vavivuvevo"))
        assertEquals("うぃうぇをうぁうぃううぇうぉ", type("wiwewowhawhiwhuwhewho"))
    }

    @Test
    fun smallKanaAndSokuon() {
        assertEquals("ぁぃぅぇぉぁぃぅぇぉ", type("xaxixuxexolalilulelo"))
        assertEquals("ゃゅょゃゅょ", type("xyaxyuxyolyalyulyo"))
        assertEquals("っっっっ", type("xtuxtsultultsu"))
        assertEquals("ゎゎヵヵヶヶ", type("xwalwaxkalkaxkelke"))
    }

    @Test
    fun nasalNRules() {
        assertEquals("なにぬねの", type("naninuneno"))
        assertEquals("ん", type("nn"))
        assertEquals("ん", type("n'"))
        assertEquals("んk", type("nk"))
        assertEquals("んか", type("nka"))
        assertEquals("にゃ", type("nya"))
        assertEquals("んや", type("nnya"))
        assertEquals("ん、", type("n、"))
        assertEquals("ん1", type("n1"))
        assertEquals("あn", type("an"))

        val sb = StringBuilder("にほん".dropLast(1) + "n")
        assertTrue(Romaji.finalizeTrailingN(sb))
        assertEquals("にほん", sb.toString())
        assertFalse(Romaji.finalizeTrailingN(sb))
    }

    @Test
    fun doubleConsonantsSokuon() {
        assertEquals("っか", type("kka"))
        assertEquals("った", type("tta"))
        assertEquals("っしゃ", type("ssha"))
        assertEquals("まっち", type("matchi"))
        assertEquals("こっち", type("kotchi"))
        assertEquals("っっか", type("kkka"))
        // 'll' should NOT produce 'っ'
        assertEquals("lぁ", type("lla"))
    }

    @Test
    fun midCompositionAndRecovery() {
        val sb = StringBuilder("きょうは")
        var pos = 3 // between う and は: きょう|は
        pos = Romaji.feed(sb, pos, "m")
        assertEquals("きょうmは", sb.toString())
        assertEquals(4, pos)
        pos = Romaji.feed(sb, pos, "o")
        assertEquals("きょうもは", sb.toString())
        assertEquals(4, pos)

        assertEquals("kた", type("kta"))
        assertEquals("shか", type("shka"))
        assertEquals("んyk", type("nyk"))
        assertEquals("かshー", type("kashー"))
        assertEquals(0, Romaji.trailingAsciiLen("きょう"))
        assertEquals(2, Romaji.trailingAsciiLen("きょうsh"))
    }

    @Test
    fun realisticSentences() {
        val s1 = StringBuilder()
        Romaji.feed(s1, 0, "konnnichiha")
        assertEquals("こんにちは", s1.toString())

        val s2 = StringBuilder()
        Romaji.feed(s2, 0, "toukyouekimade")
        assertEquals("とうきょうえきまで", s2.toString())

        val s3 = StringBuilder()
        Romaji.feed(s3, 0, "gakkouniiku")
        assertEquals("がっこうにいく", s3.toString())

        val s4 = StringBuilder()
        Romaji.feed(s4, 0, "raーmen")
        Romaji.finalizeTrailingN(s4)
        assertEquals("らーめん", s4.toString())
    }

    private fun assertContiguousRows(layout: KeyLayout) {
        val byRow = layout.keys.groupBy { it.row }
        assertEquals(layout.rows, byRow.size)
        for (r in 0 until layout.rows) {
            val row = byRow[r]!!.sortedBy { it.x }
            assertEquals("row $r start", 0f, row.first().x, 1e-4f)
            for (i in 0 until row.size - 1) {
                assertEquals("row $r gap at $i", row[i].x + row[i].w, row[i + 1].x, 1e-4f)
            }
            assertEquals("row $r end", 1f, row.last().x + row.last().w, 1e-4f)
        }
    }

    @Test
    fun layoutsGeometry() {
        assertEquals(4, Layouts.romaji.rows)
        assertTrue(Layouts.romaji.qwerty)
        assertFalse(Layouts.romaji.glide)
        assertContiguousRows(Layouts.romaji)
        assertTrue(Layouts.romaji.keys.any { it.action == Action.Space && it.w >= 0.45f })

        // English QWERTY stays 5-row 13-col with glide
        assertEquals(5, Layouts.qwerty.rows)
        assertTrue(Layouts.qwerty.qwerty)
        assertTrue(Layouts.qwerty.glide)
        assertEquals(13, Layouts.qwerty.keys.count { it.row == 0 })

        // Flick 12-key tightened row height (52dp) and widened side columns (~20.5%)
        assertEquals(4, Layouts.kana.rows)
        assertEquals(52f, Layouts.kana.rowHeightDp, 1e-4f)
        assertEquals(52f, Layouts.number.rowHeightDp, 1e-4f)
        val row0 = Layouts.kana.keys.filter { it.row == 0 }.sortedBy { it.x }
        assertEquals(5, row0.size)
        assertEquals(0.205f, row0.first().w, 1e-4f)
        assertEquals(0.205f, row0.last().w, 1e-4f)
        assertContiguousRows(Layouts.kana)

        assertTrue(Layouts.of(Mode.KANA, romaji = false) === Layouts.kana)
        assertTrue(Layouts.of(Mode.KANA, romaji = true) === Layouts.romaji)
        assertTrue(Layouts.of(Mode.ALPHA, romaji = true) === Layouts.qwerty)
    }
}
