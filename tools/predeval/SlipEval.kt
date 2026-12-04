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

    private fun unesc(s: String) = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) { append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] }); i += 2 } else { append(c); i++ }
        }
    }

    /** args: ASSETS EVAL_DIR [dev|test] */
    @JvmStatic fun main(args: Array<String>) {
        val conv = ConvEval.converter(File(args[0]))
        // tuning: FORGOT_PENALTY / SLIP_PENALTY override the converter's defaults
        System.getenv("FORGOT_PENALTY")?.let { conv.forgotPenalty = it.toInt() }
        System.getenv("SLIP_PENALTY")?.let { conv.slipPenalty = it.toInt() }
        val split = args.getOrElse(2) { "dev" }
        var n = 0; var top2 = 0; var bar = 0; var off = 0; var typed = 0; var clean = 0; var noise = 0; var ns = 0L
        File(args[1], "events.tsv").forEachLine { line ->
            val f = line.split('\t')
            val reading = unesc(f[3]); val surface = unesc(f[4]); val ctx = unesc(f.getOrElse(6) { "" })
            if (f[1] == split && reading.length in 3..40 && surface != reading) {
                clean++
                val fix = conv.slipFix(reading)
                if (fix != null && fix.surface != surface) noise++
                val s = slipped(reading, f[0].hashCode())
                if (s != null) {
                    n++
                    val t0 = System.nanoTime()
                    val cands = conv.candidates(s, ctx)
                    ns += System.nanoTime() - t0
                    val idx = cands.indexOfFirst { it.consumed == s.length && it.surface == surface }
                    if (idx in 0..1) top2++
                    if (conv.candidates(reading, ctx).take(2).any { it.consumed == reading.length && it.surface == surface }) typed++
                    if (idx >= 0 && idx < ConvEval.visibleCount(cands)) bar++
                    conv.slipFixes = false
                    if (conv.candidates(s, ctx).take(2).any { it.consumed == s.length && it.surface == surface }) off++
                    conv.slipFixes = true
                }
            }
            // learn like ConvEval.runLog (and the app)
            val segs = conv.sentences(reading, ctx).firstOrNull { it.surface == surface }?.segments
            if (segs != null && segs.size >= 2) {
                var o = 0
                for ((len, w) in segs) { if (o + len > reading.length) break; conv.history.learn(reading.substring(o, o + len), w, weight = 1); o += len }
                if (reading.length <= 10) conv.history.learn(reading, surface)
            } else if (reading.isNotEmpty()) conv.history.learn(reading, surface)
        }
        fun p(a: Int, b: Int) = "%.1f%%".format(100.0 * a / maxOf(b, 1))
        println("SLIPEVAL split=$split n=$n top2=${p(top2, n)} bar=${p(bar, n)} off=${p(off, n)} typed=${p(typed, n)} | clean=$clean noise=${p(noise, clean)} | ms=${"%.1f".format(ns / 1e6 / maxOf(n, 1))}")
    }
}
