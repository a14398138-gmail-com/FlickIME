package dev.flickime.engine

import java.io.File

/**
 * Shared log parser and [CommitLearning]-backed replay learner for evaluators (`events.tsv`).
 */
object EvalLog {
    fun unesc(s: String): String = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] })
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }

    data class Event(
        val id: String,
        val split: String,
        val target: Boolean,
        val reading: String,
        val surface: String,
        val kind: Candidate.Kind,
        val ctx: String,
        val rank: Int,
        val typed: String,
    ) {
        val partial: Boolean get() = typed.length > reading.length && typed.startsWith(reading)
    }

    fun parseLine(line: String): Event {
        val f = line.split('\t')
        val reading = unesc(f[3])
        val surface = unesc(f[4])
        val kind = runCatching { Candidate.Kind.valueOf(f.getOrElse(5) { "" }) }
            .getOrDefault(if (surface == reading) Candidate.Kind.KANA else Candidate.Kind.WORD)
        return Event(
            id = f[0],
            split = f[1],
            target = f[2] == "1",
            reading = reading,
            surface = surface,
            kind = kind,
            ctx = unesc(f.getOrElse(6) { "" }),
            rank = f.getOrElse(7) { "0" }.toIntOrNull() ?: 0,
            typed = unesc(f.getOrElse(8) { f[3] }),
        )
    }

    fun forEachEvent(file: File, block: (Event) -> Unit) {
        file.forEachLine { if (it.isNotBlank()) block(parseLine(it)) }
    }

    /** Replays commit learning the way [dev.flickime.CommitLearner] does on the phone. */
    class ReplayLearner(private val conv: Converter) {
        private val compWords = ArrayList<CommitLearning.Word>()
        /** The last word of the previous composition, and of the one before the current composition if it came right before. */
        private var lastWord: CommitLearning.Word? = null
        private var before: CommitLearning.Word? = null

        fun learn(e: Event, shown: List<Candidate>? = null) {
            if (e.reading.isEmpty()) { compWords.clear(); lastWord = null; conv.leftWord = null; return }
            if (compWords.isNotEmpty() && !e.ctx.endsWith(compWords.last().surface)) compWords.clear()
            // as on the phone: the composition starts right after the previous one ended (CommitLearner)
            if (compWords.isEmpty()) before = lastWord?.takeIf { e.ctx.isNotEmpty() && e.ctx.endsWith(it.surface) }
            val (cand, rank, cands) = when {
                e.kind == Candidate.Kind.PREDICTION -> Triple(
                    Candidate(e.surface, e.reading.length, Candidate.Kind.PREDICTION, fullReading = e.reading),
                    e.rank.coerceAtLeast(0),
                    emptyList(),
                )
                e.rank < 0 -> Triple(
                    Candidate(e.surface, e.reading.length, Candidate.Kind.KANA),
                    -1,
                    emptyList(),
                )
                else -> {
                    val query = if (e.partial) e.typed else e.reading
                    val list = shown ?: if (query.length <= 40) conv.candidates(query, e.ctx) else emptyList()
                    val idx = list.indexOfFirst {
                        it.consumed == e.reading.length && it.surface == e.surface && it.kind != Candidate.Kind.PREDICTION
                    }
                    if (idx >= 0) {
                        Triple(list[idx], idx, list)
                    } else {
                        val segs = if (e.kind == Candidate.Kind.SENTENCE && e.reading.length <= 40) {
                            conv.sentences(e.reading, e.ctx).firstOrNull { it.surface == e.surface }?.segments
                                ?: conv.align(e.reading, e.surface)
                        } else null
                        Triple(Candidate(e.surface, e.reading.length, e.kind, segments = segs), 0, emptyList())
                    }
                }
            }
            compWords.addAll(CommitLearning.learn(conv, cand, e.reading, rank, cands))
            if (!e.partial) {
                CommitLearning.learnPairs(conv, compWords, before = before)
                lastWord = compWords.lastOrNull()
                compWords.clear()
            }
            // as on the phone: the converter's n-gram left context for what comes next
            conv.leftWord = compWords.lastOrNull() ?: lastWord
        }
    }
}
