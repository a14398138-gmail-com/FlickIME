package dev.flickime.engine

/**
 * Stateful-within-composition Romaji to Hiragana converter (Mozc / JIS X 4063 style).
 * Pending lowercase Latin letters remain in the composing [StringBuilder] until resolved into kana.
 */
object Romaji {
    private val TABLE: Map<String, String> = mapOf(
        // Vowels
        "a" to "あ", "i" to "い", "u" to "う", "e" to "え", "o" to "お",
        // K / G
        "ka" to "か", "ki" to "き", "ku" to "く", "ke" to "け", "ko" to "こ",
        "kya" to "きゃ", "kyi" to "きぃ", "kyu" to "きゅ", "kye" to "きぇ", "kyo" to "きょ",
        "kwa" to "くぁ", "kwi" to "くぃ", "kwu" to "くぅ", "kwe" to "くぇ", "kwo" to "くぉ",
        "ga" to "が", "gi" to "ぎ", "gu" to "ぐ", "ge" to "げ", "go" to "ご",
        "gya" to "ぎゃ", "gyi" to "ぎぃ", "gyu" to "ぎゅ", "gye" to "ぎぇ", "gyo" to "ぎょ",
        "gwa" to "ぐぁ", "gwi" to "ぐぃ", "gwu" to "ぐぅ", "gwe" to "ぐぇ", "gwo" to "ぐぉ",
        // C / Q (standard Mozc/Google JP convenience mappings)
        "ca" to "か", "ci" to "し", "cu" to "く", "ce" to "せ", "co" to "こ",
        "cha" to "ちゃ", "chi" to "ち", "chu" to "ちゅ", "che" to "ちぇ", "cho" to "ちょ",
        "cya" to "ちゃ", "cyi" to "ちぃ", "cyu" to "ちゅ", "cye" to "ちぇ", "cyo" to "ちょ",
        "qa" to "くぁ", "qi" to "くぃ", "qu" to "く", "qe" to "くぇ", "qo" to "くぉ",
        "qwa" to "くぁ", "qwi" to "くぃ", "qwu" to "くぅ", "qwe" to "くぇ", "qwo" to "くぉ",
        "qya" to "くゃ", "qyi" to "くぃ", "qyu" to "くゅ", "qye" to "くぇ", "qyo" to "くょ",
        // S / Z / J
        "sa" to "さ", "si" to "し", "su" to "す", "se" to "せ", "so" to "そ",
        "sha" to "しゃ", "shi" to "し", "shu" to "しゅ", "she" to "しぇ", "sho" to "しょ",
        "sya" to "しゃ", "syi" to "しぃ", "syu" to "しゅ", "sye" to "しぇ", "syo" to "しょ",
        "swa" to "すぁ", "swi" to "すぃ", "swu" to "すぅ", "swe" to "すぇ", "swo" to "すぉ",
        "za" to "ざ", "zi" to "じ", "zu" to "ず", "ze" to "ぜ", "zo" to "ぞ",
        "zya" to "じゃ", "zyi" to "じぃ", "zyu" to "じゅ", "zye" to "じぇ", "zyo" to "じょ",
        "ja" to "じゃ", "ji" to "じ", "ju" to "じゅ", "je" to "じぇ", "jo" to "じょ",
        "jya" to "じゃ", "jyi" to "じぃ", "jyu" to "じゅ", "jye" to "じぇ", "jyo" to "じょ",
        // T / D
        "ta" to "た", "ti" to "ち", "tu" to "つ", "te" to "て", "to" to "と",
        "tya" to "ちゃ", "tyi" to "ちぃ", "tyu" to "ちゅ", "tye" to "ちぇ", "tyo" to "ちょ",
        "tha" to "てゃ", "thi" to "てぃ", "thu" to "てゅ", "the" to "てぇ", "tho" to "てょ",
        "tsa" to "つぁ", "tsi" to "つぃ", "tsu" to "つ", "tse" to "つぇ", "tso" to "つぉ",
        "twa" to "とぁ", "twi" to "とぃ", "twu" to "とぅ", "twe" to "とぇ", "two" to "とぉ",
        "da" to "だ", "di" to "ぢ", "du" to "づ", "de" to "で", "do" to "ど",
        "dya" to "ぢゃ", "dyi" to "ぢぃ", "dyu" to "ぢゅ", "dye" to "ぢぇ", "dyo" to "ぢょ",
        "dha" to "でゃ", "dhi" to "でぃ", "dhu" to "でゅ", "dhe" to "でぇ", "dho" to "でょ",
        "dwa" to "どぁ", "dwi" to "どぃ", "dwu" to "どぅ", "dwe" to "どぇ", "dwo" to "どぉ",
        // N
        "na" to "な", "ni" to "に", "nu" to "ぬ", "ne" to "ね", "no" to "の",
        "nya" to "にゃ", "nyi" to "にぃ", "nyu" to "にゅ", "nye" to "にぇ", "nyo" to "にょ",
        "nn" to "ん", "n'" to "ん", "xn" to "ん",
        // H / F / B / P / V
        "ha" to "は", "hi" to "ひ", "hu" to "ふ", "he" to "へ", "ho" to "ほ",
        "hya" to "ひゃ", "hyi" to "ひぃ", "hyu" to "ひゅ", "hye" to "ひぇ", "hyo" to "ひょ",
        "fa" to "ふぁ", "fi" to "ふぃ", "fu" to "ふ", "fe" to "ふぇ", "fo" to "ふぉ",
        "fya" to "ふゃ", "fyi" to "ふぃ", "fyu" to "ふゅ", "fye" to "ふぇ", "fyo" to "ふょ",
        "fwa" to "ふぁ", "fwi" to "ふぃ", "fwu" to "ふぅ", "fwe" to "ふぇ", "fwo" to "ふぉ",
        "ba" to "ば", "bi" to "び", "bu" to "ぶ", "be" to "べ", "bo" to "ぼ",
        "bya" to "びゃ", "byi" to "びぃ", "byu" to "びゅ", "bye" to "びぇ", "byo" to "びょ",
        "pa" to "ぱ", "pi" to "ぴ", "pu" to "ぷ", "pe" to "ぺ", "po" to "ぽ",
        "pya" to "ぴゃ", "pyi" to "ぴぃ", "pyu" to "ぴゅ", "pye" to "ぴぇ", "pyo" to "ぴょ",
        "va" to "ゔぁ", "vi" to "ゔぃ", "vu" to "ゔ", "ve" to "ゔぇ", "vo" to "ゔぉ",
        "vya" to "ゔゃ", "vyi" to "ゔぃ", "vyu" to "ゔゅ", "vye" to "ゔぇ", "vyo" to "ゔょ",
        // M / Y / R / W
        "ma" to "ま", "mi" to "み", "mu" to "む", "me" to "め", "mo" to "も",
        "mya" to "みゃ", "myi" to "みぃ", "myu" to "みゅ", "mye" to "みぇ", "myo" to "みょ",
        "ya" to "や", "yi" to "い", "yu" to "ゆ", "ye" to "いぇ", "yo" to "よ",
        "ra" to "ら", "ri" to "り", "ru" to "る", "re" to "れ", "ro" to "ろ",
        "rya" to "りゃ", "ryi" to "りぃ", "ryu" to "りゅ", "rye" to "りぇ", "ryo" to "りょ",
        "wa" to "わ", "wi" to "うぃ", "wu" to "う", "we" to "うぇ", "wo" to "を",
        "wyi" to "ゐ", "wye" to "ゑ",
        "wha" to "うぁ", "whi" to "うぃ", "whu" to "う", "whe" to "うぇ", "who" to "うぉ",
        // Small kana (x / l)
        "xa" to "ぁ", "xi" to "ぃ", "xu" to "ぅ", "xe" to "ぇ", "xo" to "ぉ",
        "la" to "ぁ", "li" to "ぃ", "lu" to "ぅ", "le" to "ぇ", "lo" to "ぉ",
        "xya" to "ゃ", "xyi" to "ぃ", "xyu" to "ゅ", "xye" to "ぇ", "xyo" to "ょ",
        "lya" to "ゃ", "lyi" to "ぃ", "lyu" to "ゅ", "lye" to "ぇ", "lyo" to "ょ",
        "xtu" to "っ", "xtsu" to "っ", "ltu" to "っ", "ltsu" to "っ",
        "xwa" to "ゎ", "lwa" to "ゎ",
        "xka" to "ヵ", "lka" to "ヵ",
        "xke" to "ヶ", "lke" to "ヶ",
    )

    private val PREFIXES: Set<String> = buildSet {
        for (k in TABLE.keys) {
            for (len in 1 until k.length) add(k.substring(0, len))
        }
    }

    private val DOUBLE_CONSONANTS = setOf(
        'b', 'c', 'd', 'f', 'g', 'h', 'j', 'k', 'm', 'p', 'q', 'r', 's', 't', 'v', 'w', 'y', 'z',
    )

    private const val MAX_KEY_LEN = 4

    private fun resolve(raw: String): String {
        val out = StringBuilder(raw.length + 2)
        var s = raw
        while (s.isNotEmpty()) {
            val match = TABLE[s]
            if (match != null) {
                out.append(match)
                break
            }
            if (s in PREFIXES) {
                out.append(s)
                break
            }
            if (s.length == 2 && s[0] == s[1] && s[0] in DOUBLE_CONSONANTS) {
                out.append('っ')
                s = s.substring(1)
                continue
            }
            if (s == "tc") {
                out.append('っ')
                s = "c"
                continue
            }
            if (s.length >= 2 && s[0] == 'n' && s[1] !in "aiueo") {
                out.append('ん')
                s = s.substring(1)
                continue
            }
            out.append(s[0])
            s = s.substring(1)
        }
        return out.toString()
    }

    /**
     * Feeds [input] into [reading] at character index [at], converting completed romaji
     * sequences into hiragana in place. Returns the updated cursor position.
     */
    fun feed(reading: StringBuilder, at: Int, input: String): Int {
        var pos = at.coerceIn(0, reading.length)
        for (ch in input) {
            var pStart = pos
            while (pStart > 0 && pos - pStart < MAX_KEY_LEN && reading[pStart - 1] in 'a'..'z') {
                pStart--
            }
            val pending = reading.substring(pStart, pos)
            if (ch == '\'' && pending == "n") {
                reading.replace(pStart, pos, "ん")
                pos = pStart + 1
            } else if (ch !in 'a'..'z') {
                if (pending == "n") {
                    reading.replace(pStart, pos, "ん")
                    pos = pStart + 1
                }
                reading.insert(pos, ch)
                pos += 1
            } else {
                val resolved = resolve(pending + ch)
                reading.replace(pStart, pos, resolved)
                pos = pStart + resolved.length
            }
        }
        return pos
    }

    /** Converts a lone pending 'n' immediately before [at] to 'ん'. Returns true if changed. */
    fun finalizeTrailingN(reading: StringBuilder, at: Int = reading.length): Boolean {
        if (at > 0 && at <= reading.length && reading[at - 1] == 'n') {
            reading.setCharAt(at - 1, 'ん')
            return true
        }
        return false
    }

    /** Number of pending lowercase Latin characters at the end of [s]. */
    fun trailingAsciiLen(s: CharSequence): Int {
        var n = 0
        var i = s.length - 1
        while (i >= 0 && s[i] in 'a'..'z') {
            n++
            i--
        }
        return n
    }
}
