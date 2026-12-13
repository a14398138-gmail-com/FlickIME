package dev.flickime.engine

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Prediction benchmark on the user's own commit log (tools/build_predict_eval.py → events.tsv).
 * Pure JVM: runs from the Gradle unit test (PredictEvalTest) or standalone (tools/predeval/run.sh, needs only a JDK).
 *
 * Replays the log in time order with a fresh history, like the phone would have lived through it:
 * every event is learned after it is scored, so personalization is part of what is measured.
 *
 * Output line (grep "PREDEVAL"):
 *   ksr   = keystroke saving rate of a simulated user (MAIN METRIC, higher is better):
 *           the user types the reading one character at a time and taps a prediction from the bar as soon as one
 *           is a prefix of what is left (reading and surface both; the longest such), then goes on with the rest;
 *           at the end of a piece the right conversion costs 1 tap if it is in the bar, 2 if further down,
 *           3 + its length if it is not offered at all. Cost is compared to typing everything + 1 tap.
 *   saved = keystrokes saved when only the exact committed surface counts as a prediction
 *   hit   = targets offered as a prediction before the reading was complete
 * Typing is replayed key press by key press on the 12-key pad (Kana.keyStates): じ is し then ゛, so the
 * state まし on the way to まじ is looked at too, and ゛ / ゜ / 小 presses count as keys.
 * "In the bar" = visible without scrolling, by width as in ConvEval (BAR_DP dp, default 380); PREDEVAL_BAR=n
 * switches back to "the first n candidates".
 *   first1 = targets offered from the first character
 *   conv1 = full reading converted to the right surface as the first candidate (regression guard)
 */
object PredEval {
    private fun map(f: File) = RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }

    /** Returns the PREDEVAL line. [out]: optional per-target detail file. */
    fun run(assets: File, dir: File, split: String = "dev", bar: Int = 0, out: File? = null): String {
        // what the bar shows without scrolling: by width like ConvEval (BAR_DP, default 380 dp), or the first [bar]
        fun visible(c: List<Candidate>) = if (bar > 0) minOf(bar, c.size) else ConvEval.visibleCount(c)
        fun shownOf(c: List<Candidate>) = c.take(visible(c))
        val conv = Converter(
            Dictionary(map(File(assets, "dict.bin")), map(File(assets, "conn.bin"))),
            Kana.parseTable(File(assets, "en.tsv").readText()), Kana.parseTable(File(assets, "symbols.tsv").readText()),
            lm = LanguageModel(map(File(assets, "lm.bin"))).also { lm -> System.getenv("EVAL_UNK_SCALE")?.let { lm.unkScale = it.toFloat() } },
            predictIds = File(assets, "predict_ids.txt").readText().trim().split(' ').map { it.toInt() }.toSet(),
            // tuning knobs for experiments (defaults = the app's; EVAL_LMW, EVAL_PFIRST, ... are read there too)
            config = ConverterConfig.fromEnv(),
        ).also { c ->
            c.singleKanji = singleKanjiTable(File(assets, "single_kanji.tsv").readText())
        }

        var simCost = 0; var simBase = 0
        var zqTaps = 0; var zqTargets = 0
        // times the bar showed next words (zq_shown) and how many of those were tapped (zq_prec = zq_taps / zq_shown)
        var zqShown = 0; var zqOpp = 0 // zq_fill = zq_shown / moments right after a commit
        // the bar while typing: views with a prediction in sight (pred_views), predictions tapped from them (pred_taps,
        // pred_rate = taps / views), and views showing a learned phrase ending in a particle (pp_views, pp_items:
        // HistoryCleanup.particlePhrase, 私は / 今日も, the noise 1.54's whole-sentence learning put in the bar)
        // pred_items: predictions on screen, summed over views; wh1_items / wh1_taps: those that are a sentence committed
        // whole just once so far (UserHistory.wholeCount == 1), and how often one was tapped (a one-off's precision)
        var predViews = 0; var predTaps = 0; var ppViews = 0; var ppItems = 0
        var predItems = 0; var wh1Items = 0; var wh1Taps = 0; var ppTaps = 0
        /**
         * Simulated key presses for entering [surface] (reading [reading]) after [ctx0], on the 12-key pad:
         * one press per kana, plus one per ゛ / ゜ / 小 (じ = し + ゛), and the candidates are looked at after
         * every press, so the states before a ゛ (まし on the way to まじ) count too.
         * Right after a commit ([afterCommit], and after every prediction tapped on the way) the words shown
         * before anything is typed ([Converter.nextWords]) are looked at too.
         */
        fun simulate(reading: String, surface: String, ctx0: String, afterCommit: Boolean = false): Int {
            var r = reading; var sf = surface; var ctx = ctx0; var cost = 0
            var zeroQuery = afterCommit; var usedZq = false
            outer@ while (r.isNotEmpty()) {
                if (zeroQuery) {
                    val next = conv.nextWords(ctx)
                    zqOpp++
                    if (next.isNotEmpty()) zqShown++
                    val pick = next.take(if (bar > 0) minOf(bar, next.size) else ConvEval.visibleCount(next, ConvEval.nextWordBarDp)).filter {
                        it.fullReading != null && r.startsWith(it.fullReading) && sf.startsWith(it.surface) &&
                            Kana.keyStates(it.fullReading).size >= 2
                    }.maxByOrNull { it.fullReading!!.length }
                    if (pick != null) {
                        cost++; zqTaps++; usedZq = true
                        r = r.substring(pick.fullReading!!.length); sf = sf.substring(pick.surface.length); ctx += pick.surface
                        continue@outer
                    }
                }
                val states = Kana.keyStates(r)
                for ((si, typed) in states.withIndex()) {
                    cost++
                    if (si < states.size - 1) {
                        val shownNow = shownOf(conv.candidates(typed, ctx))
                        val preds = shownNow.filter { it.kind == Candidate.Kind.PREDICTION && it.fullReading != null }
                        if (preds.isNotEmpty()) predViews++
                        predItems += preds.size
                        wh1Items += preds.count { conv.history.wholeCount(it.fullReading!!, it.surface) == 1 }
                        val pp = preds.count { HistoryCleanup.particlePhrase(conv, it.fullReading!!, it.surface) }
                        if (pp > 0) { ppViews++; ppItems += pp }
                        val pick = shownNow.filter {
                            it.kind == Candidate.Kind.PREDICTION && it.fullReading != null && r.startsWith(it.fullReading) &&
                                sf.startsWith(it.surface) && Kana.keyStates(it.fullReading).size > si + 1 // saves presses
                        }.maxByOrNull { it.fullReading!!.length }
                        if (pick != null) {
                            cost++; predTaps++
                            if (conv.history.wholeCount(pick.fullReading!!, pick.surface) == 1) wh1Taps++
                            if (HistoryCleanup.particlePhrase(conv, pick.fullReading!!, pick.surface)) ppTaps++
                            r = r.substring(pick.fullReading!!.length); sf = sf.substring(pick.surface.length); ctx += pick.surface
                            zeroQuery = true // the tap committed it: the bar shows the next words
                            continue@outer
                        }
                    } else {
                        val cands = conv.candidates(typed, ctx)
                        val idx = cands.indexOfFirst { it.consumed == typed.length && it.surface == sf }
                        cost += when { idx in 0 until visible(cands) -> 1; idx >= 0 -> 2; else -> 3 + sf.length }
                        break@outer
                    }
                }
            }
            if (usedZq) zqTargets++
            return cost
        }
        // the previous commit: the bar shows next words for a target only right after a composition ended
        var prevSurface = ""; var prevPartial = true

        // a commit whose text was committed before (a retyped line) is mostly saved by the user's own history;
        // new text is reported apart so a change in how much the author repeats does not read as a regression
        val seenSurfaces = HashSet<String>(); var newCost = 0; var newBase = 0; var newTargets = 0
        var targets = 0; var keys = 0; var saved = 0; var hit = 0; var first1 = 0; var conv1 = 0
        val detail = StringBuilder()
        val t0 = System.nanoTime()
        val learner = EvalLog.ReplayLearner(conv)
        EvalLog.forEachEvent(File(dir, "events.tsv")) { e ->
            var fullCands: List<Candidate>? = null
            if (e.target && e.split == split) {
                targets++
                // key presses on the 12-key pad (じ = し + ゛), and the text after each of them
                val states = Kana.keyStates(e.reading)
                val n = states.size
                keys += n
                var firstAt = -1
                for (k in 1 until n) {
                    val shown = shownOf(conv.candidates(states[k - 1], e.ctx))
                    if (shown.any { it.kind == Candidate.Kind.PREDICTION && it.surface == e.surface }) { firstAt = k; break }
                }
                if (firstAt > 0) { hit++; saved += n - firstAt; if (firstAt == 1) first1++ }
                val afterCommit = !prevPartial && prevSurface.isNotEmpty() && e.ctx.endsWith(prevSurface)
                val sim = simulate(e.reading, e.surface, e.ctx, afterCommit)
                simCost += sim; simBase += n + 1
                if (e.surface !in seenSurfaces) { newCost += sim; newBase += n + 1; newTargets++ }
                fullCands = conv.candidates(e.reading, e.ctx)
                val top = fullCands.firstOrNull()?.surface
                if (top == e.surface) conv1++
                detail.append("${e.id}\t${e.reading}\t${e.surface}\tfirst=$firstAt/$n\tsim=$sim/${n + 1}\tconv=${top == e.surface}\t$top\n")
            }
            seenSurfaces.add(e.surface)
            learner.learn(e, if (!e.partial) fullCands else null)
            prevSurface = e.surface; prevPartial = e.partial
        }
        out?.writeText(detail.toString())
        fun pct(a: Int, b: Int) = "%.1f%%".format(100.0 * a / maxOf(b, 1))
        return ("PREDEVAL split=$split targets=$targets ksr=${"%.1f%%".format(100.0 * (simBase - simCost) / simBase)} ksr_new=${"%.1f%%".format(100.0 * (newBase - newCost) / maxOf(newBase, 1))} new=${pct(newTargets, targets)} saved=${pct(saved, keys)} hit=${pct(hit, targets)} first1=${pct(first1, targets)} " +
            "conv1=${pct(conv1, targets)} zq=${pct(zqTargets, targets)} zq_taps=$zqTaps zq_shown=$zqShown zq_fill=${pct(zqShown, zqOpp)} zq_prec=${pct(zqTaps, zqShown)} " +
            "pred_views=$predViews pred_taps=$predTaps pred_rate=${pct(predTaps, predViews)} pp_views=$ppViews pp_items=$ppItems pp_taps=$ppTaps pred_items=$predItems wh1_items=$wh1Items wh1_taps=$wh1Taps time=${(System.nanoTime() - t0) / 1_000_000}ms")

    }

    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 2) { System.err.println("usage: PredEval ASSETS_DIR EVAL_DIR [dev|test] [detail-out-file]"); return }
        println(run(File(args[0]), File(args[1]), args.getOrElse(2) { "dev" }, bar = System.getenv("PREDEVAL_BAR")?.toIntOrNull() ?: 0, out = args.getOrNull(3)?.let(::File)))
    }
}
