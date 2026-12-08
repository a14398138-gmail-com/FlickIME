package dev.flickime.engine

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * "Typed the whole reading — is the right conversion on screen without scrolling the candidate bar?"
 * Pure JVM (tools/predeval/conv.sh). zenz is used like on the phone when ZENZ_LIB (host build of
 * libzenzjni, tools/loop/build_zenz_host.sh) is set; without it the numbers are n-gram only.
 *
 * Sets:
 *   log    = eval/events.tsv (the author's commit log, tools/build_predict_eval.py), replayed in time order
 *            with learning after each commit like the phone; only the given split is scored. Every pick from the
 *            candidate list counts, also when the pick was the hiragana itself (about a quarter of the picks)
 *   ajimee = AJIMEE-Bench TSV (tools/ajimee_tsv.py), fresh history, accepted answers
 *   casual = tools/eval/casual.tsv (same format), fresh history
 *
 * Output (grep CONVEVAL):
 *   part  = partial commits (only the first word of what was typed was committed, e.g. キムチ鍋 out of
 *           きむちなべのすーぷで…): scored in the bar of what was typed then, where Enter would commit it all;
 *           they count in one / taps too (log set only; eval sets built before 12/04 lack the column)
 *   one   = MAIN METRIC: share of all commits done with one action after typing the whole reading: Enter when
 *           the answer is the reading itself (plain hiragana), else a tap on a candidate visible in the bar
 *   taps  = mean actions to commit (Enter / visible tap 1, ▼ + tap 2, missing 3 + length), over all commits
 *   then, over the conversions only (answer ≠ reading):
 *   vis   = the right candidate is on screen in the bar without scrolling
 *           (bar width model: BAR_DP dp, default 380 ≈ POCO F7 minus the ▼ button; each candidate is
 *           12+12 dp padding + 17 dp per full-width character, 9.5 dp per half-width one; a candidate
 *           counts when it is the first or at least 48 dp of it is on screen)
 *   top1  = it is the first candidate
 *   mrr   = mean reciprocal rank (0 when missing)
 *   miss  = not among the candidates at all (has to be fixed by hand)
 *   barN  = mean number of candidates visible in the bar
 * BLOCKERS line: when the answer is not in the bar (further down or missing), how many of the bar's places each
 * source of candidates held (Candidate.source: FIRST_SENTENCE, ALT_SENTENCE, FIRST_WORD, DICT_PRED, ...).
 * The detail file shows each candidate's source as surface[SOURCE].
 */
object ConvEval {
    private fun map(f: File) = RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }

    val barDp = System.getenv("BAR_DP")?.toFloat() ?: 380f

    fun width(s: String): Float = 24f + s.sumOf { c -> (if (c.code < 0x2E80 || c in '｡'..'ﾟ') 9.5 else 17.0) }.toFloat()

    /**
     * How many leading candidates can be seen and tapped without scrolling: the first always, the others
     * when at least 48 dp of them is on screen (a long sentence can run past the edge and still be read).
     */
    fun visibleCount(cands: List<Candidate>, bar: Float = barDp): Int {
        var x = 0f; var n = 0
        for (c in cands) { if (n > 0 && x + 48f > bar) break; x += width(c.surface); n++ }
        return n
    }

    /** The bar right after a commit: the 📋 / float / snippet buttons (48 + 44 + 44 dp) stay at its left. */
    val nextWordBarDp = System.getenv("ZQ_BAR_DP")?.toFloat() ?: (barDp - 136f)

    fun converter(assets: File): Converter = Converter(
        Dictionary(map(File(assets, "dict.bin")), map(File(assets, "conn.bin"))),
        Kana.parseTable(File(assets, "en.tsv").readText()), Kana.parseTable(File(assets, "symbols.tsv").readText()),
        lm = LanguageModel(map(File(assets, "lm.bin"))),
        predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet(),
    ).also { c ->
        c.singleKanji = singleKanjiTable(File(assets, "single_kanji.tsv").readText())
        val lib = System.getenv("ZENZ_LIB")
        if (!lib.isNullOrEmpty()) {
            System.load(File(lib).absolutePath)
            val model = System.getenv("ZENZ_MODEL") ?: File(assets, "zenz.gguf").path
            c.zenz = Zenz.load(model, System.getenv("ZENZ_THREADS")?.toInt() ?: minOf(4, Runtime.getRuntime().availableProcessors())) ?: error("zenz model did not load: $model")
            c.zenzGenerate = true // as in the app (Engine)
        }
    }

    class Score(val set: String, val split: String) {
        /** n = conversions (answer ≠ reading); kana = answers that are the reading itself (one press of Enter) */
        var n = 0; var kana = 0; var top1 = 0; var vis = 0; var miss = 0; var rr = 0.0; var taps = 0; var barN = 0; var ms = 0L
        /** partial commits (only the first word of what was typed was committed): how many, how many in the bar */
        var part = 0; var partVis = 0
        /** answer in the list but out of the bar, or missing: where the candidates taking the bar came from */
        val blockers = java.util.TreeMap<String, Int>()
        val detail = StringBuilder()
        /** one line: which sources hold the bar when the answer is not on it (most first) */
        fun blockLine() = "BLOCKERS set=$set split=$split " + blockers.entries.sortedByDescending { it.value }
            .joinToString(" ") { "${it.key}=${it.value}" }
        private val all get() = n + kana
        fun line() = "CONVEVAL set=$set split=$split all=$all one=${pa(kana + vis)} taps=${"%.2f".format(taps.toDouble() / maxOf(all, 1))} " +
            "| conv n=$n vis=${p(vis)} top1=${p(top1)} mrr=${"%.3f".format(rr / maxOf(n, 1))} miss=${p(miss)} barN=${"%.1f".format(barN.toDouble() / maxOf(n, 1))} " +
            "zenz=${if (System.getenv("ZENZ_LIB").isNullOrEmpty()) "off" else "on"} ms/item=${ms / maxOf(n, 1)}" +
            (if (part > 0) " | part n=$part vis=${"%.1f".format(100.0 * partVis / part)}%" else "")
        private fun p(a: Int) = "%.1f%%".format(100.0 * a / maxOf(n, 1))
        private fun pa(a: Int) = "%.1f%%".format(100.0 * a / maxOf(all, 1))
    }

    /** What the bar shows after the whole reading is typed (the app's refresh(): zenz first, then candidates). */
    fun shown(conv: Converter, reading: String, ctx: String): List<Candidate> {
        if (conv.zenz != null && reading.length >= 2 && !conv.zenzRanked(reading, ctx)) conv.zenzRerank(reading, ctx)
        return conv.candidates(reading, ctx)
    }

    /**
     * [reading] committed as [answers]; [typed] is what was being composed then: longer than [reading] when only the
     * first word of it was committed (a partial commit), which is scored in the bar [typed] shows.
     */
    fun score(s: Score, conv: Converter, id: String, reading: String, ctx: String, answers: Collection<String>, typed: String = reading): List<Candidate>? {
        val partial = typed.length > reading.length && typed.startsWith(reading)
        // wanted exactly what was typed (all hiragana): Enter commits it, whatever the bar shows
        if (!partial && reading in answers) { s.kana++; s.taps += 1; s.detail.append("$id\t$reading\t$reading\tenter\n"); return null }
        val t0 = System.nanoTime()
        val cands = shown(conv, if (partial) typed else reading, ctx)
        s.ms += (System.nanoTime() - t0) / 1_000_000
        val idx = cands.indexOfFirst { it.consumed == reading.length && it.surface in answers }
        val bar = visibleCount(cands)
        if (partial) { s.part++; if (idx in 0 until bar) s.partVis++ }
        s.n++; s.barN += bar
        when {
            idx < 0 -> { s.miss++; s.taps += 3 + answers.first().length }
            idx < bar -> { s.vis++; s.taps += 1 }
            else -> s.taps += 2
        }
        if (idx < 0 || idx >= bar) for (c in cands.take(bar)) { val k = c.source?.name ?: "-"; s.blockers[k] = (s.blockers[k] ?: 0) + 1 }
        if (idx == 0) s.top1++
        if (idx >= 0) s.rr += 1.0 / (idx + 1)
        s.detail.append("$id\t${if (partial) "$reading<$typed" else reading}\t${answers.first()}\trank=${if (idx < 0) "-" else (idx + 1).toString()}\tbar=$bar\t" +
            cands.take(8).joinToString(" | ") { "${it.surface}[${it.source ?: "-"}]" } + "\n")
        return cands
    }

    /** The author's log: replay + learn (using [EvalLog.ReplayLearner], same as the app), score [split]. */
    fun runLog(conv: Converter, events: File, split: String): Score {
        val s = Score("log", split)
        val learner = EvalLog.ReplayLearner(conv)
        EvalLog.forEachEvent(events) { e ->
            // every commit counts: what was written plain (= the reading, by Enter or by tapping the kana) costs
            // one press of Enter whatever the bar shows; anything else is looked up in the candidates
            val shown = if (e.split == split && e.reading.isNotEmpty() && e.typed.length <= 40) {
                score(s, conv, e.id, e.reading, e.ctx, listOf(e.surface), e.typed)
            } else null
            learner.learn(e, shown)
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
            score(s, conv, p[0], EvalLog.unesc(p[1]), EvalLog.unesc(p.getOrElse(2) { "" }), EvalLog.unesc(p[3]).split('\u0001'))
        }
        return s
    }

    /** args: ASSETS SET(log|ajimee|casual) PATH [split] [detail-out] */
    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 3) { System.err.println("usage: ConvEval ASSETS log|ajimee|casual PATH [dev|test] [detail-out]"); return }
        val conv = converter(File(args[0]))
        val s = when (args[1]) {
            "log" -> runLog(conv, File(args[2], "events.tsv").takeIf { it.exists() } ?: File(args[2]), args.getOrElse(3) { "dev" })
            else -> runTsv(conv, args[1], File(args[2]))
        }
        args.getOrNull(4)?.let { File(it).writeText(s.detail.toString()) }
        println(s.line())
        println(s.blockLine())
    }
}
