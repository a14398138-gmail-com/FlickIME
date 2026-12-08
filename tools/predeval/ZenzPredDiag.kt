package dev.flickime.engine

import java.io.File

/**
 * Input-prediction diagnostic: can zenz continue the reading the user is typing, like azooKey's
 * ZenzInputTextGenerator? The v3 prompt is left open before EE01, so the model writes the rest of the
 * katakana reading itself ([Zenz.predictInput]).
 *
 * usage: ZenzPredDiag ASSETS SOURCE SPLIT
 *   SOURCE = an eval directory (reads SOURCE/events.tsv, keeps e.split == SPLIT), or
 *            tsv=FILE (lines id<TAB>reading<TAB>context, all lines, SPLIT ignored)
 *   zenz: ZENZ_LIB must be set (host build of libzenzjni); ZENZ_MODEL (else ASSETS/zenz.gguf),
 *         ZENZ_THREADS (default 4)
 *   env:  ZPRED_K = prefix lengths (default "2,3,4,6"), ZPRED_MAX = max items processed,
 *         ZPRED_SHOW = 1 prints up to 10 "prefix -> generated | rest" examples (tsv source only)
 *
 * Output (grep ZPRED), one line per k, aggregates only:
 *   gen    = predictInput returned something
 *   first1 = at least the first kana of the rest matches
 *   two    = at least two kana match (and at least two were left)
 *   ok     = the generation is a prefix of the rest (a correct prediction)
 *   full   = it predicted the whole rest exactly
 *   saved  = share of the remaining keys that correct predictions would save
 *   new_*  = the same over items whose surface was never seen before (log source; all TSV items)
 */
object ZenzPredDiag {
    private data class Item(val reading: String, val ctx: String, val new: Boolean)

    private fun kanaOnly(s: String) = s.all { it == 'ー' || it in 'ぁ'..'ゖ' }

    private class Stat {
        var n = 0; var gen = 0; var first1 = 0; var two = 0; var ok = 0; var full = 0
        var genLen = 0; var common = 0; var restLen = 0; var saved = 0
        var newN = 0; var newFirst1 = 0; var newOk = 0; var newFull = 0
        var ms = 0L

        private fun pct(a: Int, b: Int = n) = "%.1f%%".format(100.0 * a / maxOf(b, 1))

        fun line(k: Int, src: String, split: String) = "ZPRED src=$src split=$split k=$k n=$n " +
            "gen=${pct(gen)} first1=${pct(first1)} two=${pct(two)} ok=${pct(ok)} full=${pct(full)} " +
            "avg_gen=${"%.1f".format(genLen.toDouble() / maxOf(n, 1))} " +
            "avg_common=${"%.1f".format(common.toDouble() / maxOf(n, 1))} " +
            "saved=${"%.1f%%".format(100.0 * saved / maxOf(restLen, 1))} " +
            "new_n=$newN new_first1=${pct(newFirst1, newN)} new_ok=${pct(newOk, newN)} " +
            "new_full=${pct(newFull, newN)} ms=${ms / maxOf(n, 1)}"
    }

    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 3) {
            System.err.println("usage: ZenzPredDiag ASSETS SOURCE SPLIT"); return
        }
        val assets = File(args[0])
        val source = args[1]
        val split = args[2]

        val lib = System.getenv("ZENZ_LIB")
        if (lib.isNullOrEmpty()) { System.err.println("ZENZ_LIB must be set (host build of libzenzjni)"); return }
        System.load(File(lib).absolutePath)
        val model = System.getenv("ZENZ_MODEL") ?: File(assets, "zenz.gguf").path
        val zenz = Zenz.load(model, System.getenv("ZENZ_THREADS")?.toInt() ?: 4)
            ?: run { System.err.println("zenz model did not load: $model"); return }

        val max = System.getenv("ZPRED_MAX")?.toIntOrNull() ?: Int.MAX_VALUE
        val ks = (System.getenv("ZPRED_K") ?: "2,3,4,6").split('\t', ',')
            .mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.distinct()
        val show = System.getenv("ZPRED_SHOW") == "1"

        val items = ArrayList<Item>()
        val tsv = source.startsWith("tsv=")
        if (tsv) {
            for (line in File(source.removePrefix("tsv=")).readLines()) {
                if (items.size >= max) break
                if (line.isBlank()) continue
                val p = line.split('\t')
                if (p.size < 2) continue
                val r = EvalLog.unesc(p[1])
                if (r.length >= 4 && kanaOnly(r)) items.add(Item(r, EvalLog.unesc(p.getOrElse(2) { "" }), true))
            }
        } else {
            val seen = HashSet<String>()
            EvalLog.forEachEvent(File(source, "events.tsv")) { e ->
                if (items.size < max && e.split == split && e.reading.length >= 4 && kanaOnly(e.reading))
                    items.add(Item(e.reading, e.ctx, e.surface !in seen))
                seen.add(e.surface)
            }
        }

        val stats = ks.associateWith { Stat() }
        val examples = ArrayList<String>()
        for (item in items) {
            for (k in ks) {
                if (item.reading.length <= k) continue
                val s = stats.getValue(k)
                val prefix = item.reading.take(k)
                val rest = item.reading.drop(k)
                val t0 = System.nanoTime()
                val g = zenz.predictInput(prefix, item.ctx) ?: ""
                s.ms += (System.nanoTime() - t0) / 1_000_000
                var common = 0
                while (common < g.length && common < rest.length && g[common] == rest[common]) common++
                val ok = g.isNotEmpty() && rest.startsWith(g)
                s.n++
                if (g.isNotEmpty()) s.gen++
                if (common >= 1) s.first1++
                if (rest.length >= 2 && common >= 2) s.two++
                if (ok) { s.ok++; s.saved += g.length }
                if (g == rest) s.full++
                s.genLen += g.length
                s.common += common
                s.restLen += rest.length
                if (item.new) {
                    s.newN++
                    if (common >= 1) s.newFirst1++
                    if (ok) s.newOk++
                    if (g == rest) s.newFull++
                }
                if (tsv && show && examples.size < 10) examples.add("$prefix -> $g | $rest")
            }
        }
        zenz.close()
        for (k in ks) println(stats.getValue(k).line(k, if (tsv) "tsv" else "log", split))
        for (e in examples) println(e)
    }
}
