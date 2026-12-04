package dev.flickime.engine

import java.io.File

/**
 * "Is the first candidate what was wanted?" — the risk of a wrong first tap (tools/predeval/kanafirst.sh).
 *
 * ConvEval counts a commit whose answer is the reading itself (plain hiragana) as one press of Enter, so it
 * cannot see where the kana sits in the bar. But the author mostly taps the first candidate (log 11/23–12/04:
 * when the kana was first, 324 taps on it against 150 Enter), and when a conversion takes the first slot while
 * the kana was wanted, that habitual tap commits a kanji to be deleted again. This replays the same commits as
 * ConvEval (log set: time order, learning after each commit; partial commits are left out) and looks only at
 * the first candidate of the bar after the whole reading is typed.
 *
 * Output (grep KANAFIRST):
 *   kana   = commits whose answer is the reading itself; kfirst = share of them with the kana first
 *            (short: the same for readings of 1–2 kana)
 *   conv   = commits whose answer is a conversion; top1 = share with the answer first,
 *            kanatop = share with the plain kana first (the cost of putting the kana first: a wrong first tap too)
 *   first  = share of all these commits whose first candidate is the answer (one habitual tap is right)
 *   wrong  = commits whose first candidate is the kana / a conversion where the other was wanted
 *            (kana wanted: k→c, conversion wanted: c→k)
 *   kanafn = conversions whose first candidate writes in kanji / katakana a word the answer leaves in kana
 *            (the first candidate with some of its words put back into kana is the answer: で → 出 inside a
 *            sentence); one = those where every such word is a single kana (a particle turned into a kanji)
 * Detail lines (optional file): id, reading length, kana|conv, rank of the kana, whether the best sentence is
 * the plain kana, first candidate, answer, its kind.
 */
object KanaFirstEval {
    class Score(val set: String, val split: String) {
        var kana = 0; var kfirst = 0; var kshort = 0; var kshortFirst = 0
        var conv = 0; var top1 = 0; var kanaTop = 0; var kanaFn = 0; var kanaFn1 = 0
        val byLen = IntArray(5); val byLenRisk = IntArray(5)
        val detail = StringBuilder()
        fun line(): String {
            val all = kana + conv
            fun p(a: Int, b: Int) = "%.1f%%".format(100.0 * a / maxOf(b, 1))
            return "KANAFIRST set=$set split=$split all=$all first=${p(kfirst + top1, all)} wrong=${(kana - kfirst) + kanaTop}" +
                " | kana n=$kana kfirst=${p(kfirst, kana)} short n=$kshort kfirst=${p(kshortFirst, kshort)}" +
                " risk_by_len=${(1..4).joinToString("/") { "${byLenRisk[it]}:${byLen[it]}" }}" +
                " | conv n=$conv top1=${p(top1, conv)} kanatop=$kanaTop kanafn=$kanaFn one=$kanaFn1" +
                " zenz=${if (System.getenv("ZENZ_LIB").isNullOrEmpty()) "off" else "on"}"
        }
    }

    fun score(s: Score, conv: Converter, id: String, reading: String, ctx: String, answers: Collection<String>) {
        val cands = ConvEval.shown(conv, reading, ctx)
        val first = cands.firstOrNull()?.takeIf { it.consumed == reading.length }?.surface
        val kanaRank = cands.indexOfFirst { it.consumed == reading.length && it.surface == reading }
        val lenBucket = minOf(reading.length, 4)
        if (reading in answers) {
            s.kana++; s.byLen[lenBucket]++
            if (first == reading) s.kfirst++ else s.byLenRisk[lenBucket]++
            if (reading.length <= 2) { s.kshort++; if (first == reading) s.kshortFirst++ }
        } else {
            s.conv++
            if (first != null && first in answers) s.top1++
            if (first == reading) s.kanaTop++
            val c0 = cands.firstOrNull()
            if (first != null && first !in answers && c0 != null) {
                val pieces = kanaPieces(reading, c0.segments ?: listOf(reading.length to c0.surface), answers.first())
                if (pieces != null && pieces.isNotEmpty()) { s.kanaFn++; if (pieces.all { it == 1 }) s.kanaFn1++ }
            }
        }
        val topKana = conv.sentences(reading, ctx).firstOrNull()?.surface == reading
        s.detail.append("$id\t${reading.length}\t${if (reading in answers) "kana" else "conv"}\tkrank=${if (kanaRank < 0) "-" else (kanaRank + 1).toString()}\t${if (topKana) "top=kana" else "top=conv"}\t" +
            "${first ?: "-"}\t${answers.first()}\t${cands.firstOrNull()?.kind ?: "-"}\n")
    }

    /**
     * Reading lengths of the words of [segs] (a candidate of [reading]) that [answer] writes as their kana instead,
     * when the answer is exactly the candidate with those words put back into kana; null if it is not.
     */
    fun kanaPieces(reading: String, segs: List<Pair<Int, String>>, answer: String): List<Int>? {
        var off = 0; var j = 0
        val out = ArrayList<Int>()
        for ((len, w) in segs) {
            if (off + len > reading.length) return null
            val r = reading.substring(off, off + len); off += len
            when {
                answer.startsWith(w, j) -> j += w.length
                answer.startsWith(r, j) -> { j += r.length; out.add(len) }
                else -> return null
            }
        }
        return if (off == reading.length && j == answer.length) out else null
    }

    private fun unesc(s: String) = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) { append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] }); i += 2 } else { append(c); i++ }
        }
    }

    /** The author's log, replayed and learned exactly like ConvEval.runLog; partial commits are not scored. */
    fun runLog(conv: Converter, events: File, split: String): Score {
        val s = Score("log", split)
        events.forEachLine { line ->
            val f = line.split('\t')
            val id = f[0]; val reading = unesc(f[3]); val surface = unesc(f[4]); val ctx = unesc(f.getOrElse(6) { "" })
            val typed = unesc(f.getOrElse(8) { f[3] })
            val partial = typed.length > reading.length && typed.startsWith(reading)
            if (f[1] == split && reading.isNotEmpty() && typed.length <= 40 && !partial) score(s, conv, id, reading, ctx, listOf(surface))
            val segs = conv.sentences(reading, ctx).firstOrNull { it.surface == surface }?.segments
            if (segs != null && segs.size >= 2) {
                var off = 0
                for ((len, w) in segs) { if (off + len > reading.length) break; conv.history.learn(reading.substring(off, off + len), w, weight = 1); off += len }
                if (reading.length <= 10) conv.history.learn(reading, surface)
            } else conv.history.learn(reading, surface)
        }
        return s
    }

    /** index \t reading \t context \t answers joined by U+0001 (AJIMEE / casual). No learning. */
    fun runTsv(conv: Converter, name: String, file: File): Score {
        conv.history.clear()
        val s = Score(name, "all")
        for (line in file.readLines()) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            score(s, conv, p[0], unesc(p[1]), unesc(p.getOrElse(2) { "" }), unesc(p[3]).split('\u0001'))
        }
        return s
    }

    /** args: ASSETS SET(log|ajimee|casual) PATH [split] [detail-out] */
    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 3) { System.err.println("usage: KanaFirstEval ASSETS log|ajimee|casual PATH [dev|test] [detail-out]"); return }
        val conv = ConvEval.converter(File(args[0]))
        val s = when (args[1]) {
            "log" -> runLog(conv, File(args[2], "events.tsv").takeIf { it.exists() } ?: File(args[2]), args.getOrElse(3) { "dev" })
            else -> runTsv(conv, args[1], File(args[2]))
        }
        args.getOrNull(4)?.let { File(it).writeText(s.detail.toString()) }
        println(s.line())
    }
}
