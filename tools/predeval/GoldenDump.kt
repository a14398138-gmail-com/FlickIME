package dev.flickime.engine

import java.io.File

/**
 * Writes the whole candidate list after every key press of every reading, to check that a refactor of
 * [Converter.candidates] changes nothing (tools/predeval/golden.sh; compare two dumps with cmp / diff).
 *
 *   log    = events.tsv replayed in time order with the app's learning (all splits, every commit)
 *   ajimee / casual = TSV sets, fresh history
 *
 * Each line: set, id, the typed state, then every candidate as surface␂consumed␂kind, joined by ␁.
 * zenz is used like in ConvEval when ZENZ_LIB is set (then the full reading is reranked first, as the app does).
 */
object GoldenDump {
    private fun line(c: Candidate) = "${c.surface}\u0002${c.consumed}\u0002${c.kind}"

    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 3) { System.err.println("usage: GoldenDump ASSETS OUT log=EVAL_DIR ajimee=TSV casual=TSV ..."); return }
        val conv = ConvEval.converter(File(args[0]))
        val out = File(args[1]).bufferedWriter()
        var calls = 0
        fun dump(set: String, id: String, state: String, ctx: String, cands: List<Candidate>) {
            out.write("$set\t$id\t$state\t"); out.write(cands.joinToString("\u0001", transform = ::line)); out.write("\n"); calls++
        }
        fun states(set: String, id: String, typed: String, ctx: String): List<Candidate> {
            val ks = Kana.keyStates(typed)
            for (s in ks.dropLast(1)) dump(set, id, s, ctx, conv.candidates(s, ctx))
            val last = ConvEval.shown(conv, typed, ctx)
            dump(set, id, typed, ctx, last)
            return last
        }
        val t0 = System.nanoTime()
        for (a in args.drop(2)) {
            val (set, path) = a.split('=', limit = 2)
            if (set == "log") {
                val learner = EvalLog.ReplayLearner(conv)
                conv.history.clear()
                EvalLog.forEachEvent(File(path, "events.tsv").takeIf { it.exists() } ?: File(path)) { e ->
                    val shown = if (e.reading.isNotEmpty() && e.typed.length <= 40) states(set, e.id, e.typed, e.ctx) else null
                    learner.learn(e, shown)
                }
            } else {
                conv.history.clear()
                for (l in File(path).readLines()) {
                    if (l.isBlank()) continue
                    val p = l.split('\t')
                    val r = EvalLog.unesc(p[1])
                    if (r.isNotEmpty() && r.length <= 40) states(set, p[0], r, EvalLog.unesc(p.getOrElse(2) { "" }))
                }
            }
        }
        out.close()
        println("GOLDEN calls=$calls time=${(System.nanoTime() - t0) / 1_000_000}ms")
    }
}
