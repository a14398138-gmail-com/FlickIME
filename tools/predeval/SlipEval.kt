package dev.flickime.engine

import java.io.File

/**
 * Slips (Converter.slipFix / slipRepair): the author's conversions with one slip put into the reading, replayed in
 * time order with learning like ConvEval's log set. zenz is used like on the phone when ZENZ_LIB is set (it ranks
 * the reading first, then the bar is listed). Pure JVM (tools/predeval/slip.sh).
 *
 * Kinds of slip (SLIP_KINDS, comma separated; default mark,key,maw):
 *   mark  = one ゛ / ゜ / 小 dropped (じ → し, っ → つ, ぃ → い)
 *   key   = one plain kana onto the key above / below / left / right, same flick (に → ひ)
 *   diag  = the same onto a diagonal key (に → あ行の い)
 *   flick = another flick of the same key (き → か)
 *   maw   = ま / わ ⇄ ゛: ゛ meant and ま / わ hit (が → かま), or ま / わ meant and ゛ hit (かわ → が; みま → み with
 *           the press that did nothing reported, as the IME does)
 *
 * Output (grep SLIPEVAL), one line per kind:
 *   n      = slipped readings
 *   top1   = the right conversion is first; top2 = among the first two; bar = on screen without scrolling
 *   off    = top2 with slip repairs turned off (what the plain conversion already gets right)
 *   typed  = top2 for the same readings typed correctly (about the most a repair can reach)
 *   ms     = mean time to the bar (zenz + candidates()) on a slipped reading
 * and one line for correctly typed readings:
 *   clean  = how many; noise = share that get a wrong repair in the bar; noise1 = share where it is first
 * SLIP_DUMP=FILE also writes one line per reading (kind or "clean", the answer's place with repairs off or -1, the
 * narrow n-gram repair (-1 none, 0 wrong, 1 the answer), then every repair zenz scored in n-gram order as margin,is-the-answer 0/1,n-gram gain,
 * [repairKind],hash of the meant reading, separated by ";"), so zenz's
 * thresholds, the n-gram gate and how many repairs zenz sees can be swept offline (run with EVAL_ZENZ_SLIP_SHOW=1e9,
 * a loose EVAL_ZENZ_SLIP_GATE and the largest EVAL_ZENZ_SLIP_K).
 */
object SlipEval {
    /** What kind of slip a repair of [typed] into [meant] undid: f = another flick of the key, k = a neighbouring key, d = a diagonal one, m = a mark / small kana, w = ま / わ ⇄ ゛. */
    fun repairKind(typed: String, meant: String): Char {
        if (typed.length != meant.length) return 'w'
        val i = typed.indices.firstOrNull { typed[it] != meant[it] } ?: return 'w'
        val c = typed[i]; val m = meant[i]
        return when {
            KeySlips.sameKey(c).indexOf(m) >= 0 -> 'f'
            KeySlips.neighbours(c).indexOf(m) >= 0 -> 'k'
            KeySlips.diagonals(c).indexOf(m) >= 0 -> 'd'
            else -> 'm'
        }
    }

    /** A reading with a slip in it, and where ゛ was pressed and did nothing (what the IME tells the converter). */
    class Slip(val reading: String, val missed: Set<Int> = emptySet())

    /** [reading] with one ゛ / ゜ / 小 dropped (the position picked by [seed]); null if it has none. */
    fun slipped(reading: String, seed: Int): String? {
        val at = reading.indices.filter { Kana.baseForm(reading[it]) != null }
        if (at.isEmpty()) return null
        val i = at[Math.floorMod(seed, at.size)]
        return reading.substring(0, i) + Kana.baseForm(reading[i]) + reading.substring(i + 1)
    }

    /** One kana of [reading] replaced by one of its [forms] (position and form picked by [seed]). */
    private fun substituted(reading: String, seed: Int, forms: (Char) -> String): Slip? {
        val at = reading.indices.filter { forms(reading[it]).isNotEmpty() }
        if (at.isEmpty()) return null
        val i = at[Math.floorMod(seed, at.size)]
        val f = forms(reading[i])
        return Slip(reading.substring(0, i) + f[Math.floorMod(seed / 31, f.length)] + reading.substring(i + 1))
    }

    /** One ま / わ ⇄ ゛ slip (picked by [seed]). */
    private fun maw(reading: String, seed: Int): Slip? {
        val out = ArrayList<Slip>()
        for (i in reading.indices) {
            val c = reading[i]
            // ゛ meant, ま / わ hit: the mark is missing and a ま / わ follows
            Kana.baseForm(c)?.let { b -> for (m in "まわ") out.add(Slip(reading.substring(0, i) + b + m + reading.substring(i + 1))) }
            // ま / わ meant, ゛ hit: the kana before it got a mark, or (no mark for it) the press did nothing
            if (i >= 1 && (c == 'ま' || c == 'わ')) {
                val p = reading[i - 1]
                val marked = Kana.markedForms(p)
                out.add(
                    if (marked != null) Slip(reading.substring(0, i - 1) + marked[0] + reading.substring(i + 1))
                    else Slip(reading.substring(0, i) + reading.substring(i + 1), setOf(i))
                )
            }
        }
        return if (out.isEmpty()) null else out[Math.floorMod(seed, out.size)]
    }

    fun slip(kind: String, reading: String, id: String): Slip? = when (kind) {
        "mark" -> slipped(reading, id.hashCode())?.let { Slip(it) }
        "key" -> substituted(reading, (id + kind).hashCode(), KeySlips::neighbours)
        "diag" -> substituted(reading, (id + kind).hashCode(), KeySlips::diagonals)
        "flick" -> substituted(reading, (id + kind).hashCode(), KeySlips::sameKey)
        "maw" -> maw(reading, (id + kind).hashCode())
        else -> error("unknown slip kind: $kind")
    }

    /** A repair the bar offers (second place, or first when zenz put it there). */
    private fun isRepair(c: Candidate) = c.kind == Candidate.Kind.WORD &&
        (c.source == Candidate.Source.REPAIR || c.source == Candidate.Source.FIRST_SENTENCE)

    private class Tally { var n = 0; var top1 = 0; var top2 = 0; var bar = 0; var off = 0; var typed = 0; var ns = 0L }

    /** args: ASSETS EVAL_DIR [dev|test] */
    @JvmStatic fun main(args: Array<String>) {
        val conv = ConvEval.converter(File(args[0]))
        // tuning (the other slip knobs: EVAL_KEY_SLIPS, EVAL_ZENZ_SLIP_SHOW, ... in Converter)
        fun env(name: String) = System.getenv(name)?.takeIf { it.isNotEmpty() }
        env("FORGOT_PENALTY")?.let { conv.config = conv.config.copy(forgotPenalty = it.toInt()) }
        env("SLIP_PENALTY")?.let { conv.config = conv.config.copy(slipPenalty = it.toInt()) }
        val kinds = (env("SLIP_KINDS") ?: "mark,key,maw").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val split = args.getOrElse(2) { "dev" }
        val tallies = kinds.associateWith { Tally() }
        var clean = 0; var noise = 0; var noise1 = 0
        val dump = env("SLIP_DUMP")?.let { File(it).printWriter() }
        fun dumpLine(kind: String, reading: String, ctx: String, answer: String) {
            val w = dump ?: return
            val tried = conv.zenzSlipTried(reading, ctx)
            conv.config = conv.config.copy(slipFixes = false)
            val idxOff = conv.candidates(reading, ctx).indexOfFirst { it.consumed == reading.length && it.surface == answer }
            conv.config = conv.config.copy(slipFixes = true)
            // the narrow n-gram repair the bar falls back to when zenz offers none: -1 none, 0 wrong, 1 the answer
            val narrow = conv.slipFix(reading, wide = false)?.let { if (it.surface == answer) 1 else 0 } ?: -1
            w.println("$kind	$idxOff	$narrow	" + tried.joinToString(";") { t ->
                "${t.margin},${if (t.surface == answer) 1 else 0},${t.gain},${repairKind(reading, t.reading)},${t.reading.hashCode()}"
            })
        }
        val learner = EvalLog.ReplayLearner(conv)
        EvalLog.forEachEvent(File(args[1], "events.tsv")) { e ->
            if (e.split == split && e.reading.length in 3..40 && e.surface != e.reading) {
                clean++
                val right = ConvEval.shown(conv, e.reading, e.ctx)
                val visRight = ConvEval.visibleCount(right)
                val wrong = right.withIndex().firstOrNull { (i, c) -> i < visRight && isRepair(c) && c.surface != e.surface }
                if (wrong != null) { noise++; if (wrong.index == 0) noise1++ }
                val typedOk = right.take(2).any { it.consumed == e.reading.length && it.surface == e.surface }
                dumpLine("clean", e.reading, e.ctx, e.surface)
                for (kind in kinds) {
                    val s = slip(kind, e.reading, e.id) ?: continue
                    if (s.reading == e.reading) continue
                    val t = tallies.getValue(kind)
                    t.n++
                    if (typedOk) t.typed++
                    conv.missedMaAt = s.missed
                    val t0 = System.nanoTime()
                    val cands = ConvEval.shown(conv, s.reading, e.ctx)
                    t.ns += System.nanoTime() - t0
                    val idx = cands.indexOfFirst { it.consumed == s.reading.length && it.surface == e.surface }
                    if (idx == 0) t.top1++
                    if (idx in 0..1) t.top2++
                    if (idx >= 0 && idx < ConvEval.visibleCount(cands)) t.bar++
                    conv.config = conv.config.copy(slipFixes = false)
                    if (conv.candidates(s.reading, e.ctx).take(2).any { it.consumed == s.reading.length && it.surface == e.surface }) t.off++
                    conv.config = conv.config.copy(slipFixes = true)
                    dumpLine(kind, s.reading, e.ctx, e.surface)
                    conv.missedMaAt = emptySet()
                }
            }
            learner.learn(e)
        }
        dump?.close()
        fun p(a: Int, b: Int) = "%.1f%%".format(100.0 * a / maxOf(b, 1))
        val zenz = if (conv.zenz == null) "off" else "on"
        for ((kind, t) in tallies) {
            println("SLIPEVAL split=$split kind=$kind n=${t.n} top1=${p(t.top1, t.n)} top2=${p(t.top2, t.n)} bar=${p(t.bar, t.n)} " +
                "off=${p(t.off, t.n)} typed=${p(t.typed, t.n)} zenz=$zenz ms=${"%.1f".format(t.ns / 1e6 / maxOf(t.n, 1))}")
        }
        println("SLIPEVAL split=$split clean=$clean noise=${p(noise, clean)} noise1=${p(noise1, clean)} zenz=$zenz")
    }
}
