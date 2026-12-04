package dev.flickime.engine

import java.io.File

/**
 * Forgotten ゛ / ゜ / 小 (Converter.slipFix): the author's conversions with one such mark dropped from the
 * reading (じ → し, っ → つ, ぃ → い), replayed in time order with learning like ConvEval's log set.
 * Pure JVM (tools/predeval/slip.sh). Output (grep SLIPEVAL):
 *   n      = slipped readings (conversions whose reading has a ゛ / ゜ / 小 to drop)
 *   top2   = the right conversion is among the first two candidates
 *   bar    = it is on screen in the bar without scrolling
 *   off    = top2 with slip repairs turned off (what the plain conversion already gets right)
 *   typed  = top2 for the same readings typed correctly (about the most a repair can reach)
 *   clean  = correctly typed conversions; noise = share of them that get a repair candidate (it takes slot 2)
 *   ms     = mean time of one candidates() call on a slipped reading
 */
object SlipEval {
    /** [reading] with one ゛ / ゜ / 小 dropped (the position picked by [seed]); null if it has none. */
    fun slipped(reading: String, seed: Int): String? {
        val at = reading.indices.filter { Kana.baseForm(reading[it]) != null }
        if (at.isEmpty()) return null
        val i = at[Math.floorMod(seed, at.size)]
        return reading.substring(0, i) + Kana.baseForm(reading[i]) + reading.substring(i + 1)
    }

    /** args: ASSETS EVAL_DIR [dev|test] */
    @JvmStatic fun main(args: Array<String>) {
        val conv = ConvEval.converter(File(args[0]))
        // tuning: FORGOT_PENALTY / SLIP_PENALTY override the converter's defaults
        System.getenv("FORGOT_PENALTY")?.let { conv.forgotPenalty = it.toInt() }
        System.getenv("SLIP_PENALTY")?.let { conv.slipPenalty = it.toInt() }
        val split = args.getOrElse(2) { "dev" }
        var n = 0; var top2 = 0; var bar = 0; var off = 0; var typed = 0; var clean = 0; var noise = 0; var ns = 0L
        val learner = EvalLog.ReplayLearner(conv)
        EvalLog.forEachEvent(File(args[1], "events.tsv")) { e ->
            if (e.split == split && e.reading.length in 3..40 && e.surface != e.reading) {
                clean++
                val fix = conv.slipFix(e.reading)
                if (fix != null && fix.surface != e.surface) noise++
                val s = slipped(e.reading, e.id.hashCode())
                if (s != null) {
                    n++
                    val t0 = System.nanoTime()
                    val cands = conv.candidates(s, e.ctx)
                    ns += System.nanoTime() - t0
                    val idx = cands.indexOfFirst { it.consumed == s.length && it.surface == e.surface }
                    if (idx in 0..1) top2++
                    if (conv.candidates(e.reading, e.ctx).take(2).any { it.consumed == e.reading.length && it.surface == e.surface }) typed++
                    if (idx >= 0 && idx < ConvEval.visibleCount(cands)) bar++
                    conv.slipFixes = false
                    if (conv.candidates(s, e.ctx).take(2).any { it.consumed == s.length && it.surface == e.surface }) off++
                    conv.slipFixes = true
                }
            }
            learner.learn(e)
        }
        fun p(a: Int, b: Int) = "%.1f%%".format(100.0 * a / maxOf(b, 1))
        println("SLIPEVAL split=$split n=$n top2=${p(top2, n)} bar=${p(bar, n)} off=${p(off, n)} typed=${p(typed, n)} | clean=$clean noise=${p(noise, clean)} | ms=${"%.1f".format(ns / 1e6 / maxOf(n, 1))}")
    }
}
