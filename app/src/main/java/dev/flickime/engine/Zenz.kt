package dev.flickime.engine

/**
 * zenz (azooKey's neural kana-kanji model, GPT-2 small, CC BY-SA 4.0) running through llama.cpp.
 * Used to re-rank the converter's whole-sentence candidates.
 */
class Zenz private constructor(@Volatile private var handle: Long) {
    private val cancelLock = Any()

    class ScoreGen(val nlls: FloatArray, val generated: String?, val genNll: Float = Float.NaN)

    /**
     * Signals any in-flight native decode to abort promptly. Safe to call from the UI thread without
     * blocking on the worker thread that holds this instance's monitor.
     */
    fun cancel() {
        synchronized(cancelLock) {
            val h = handle
            if (h != 0L) nativeCancel(h)
        }
    }

    /** Negative log-likelihood (nats) of each candidate; null if the model is gone or aborted. */
    @Synchronized fun score(reading: String, context: String, candidates: List<String>): FloatArray? {
        val h = handle
        if (h == 0L || candidates.isEmpty()) return null
        val r = nativeScore(h, prompt(reading, context).toByteArray(), candidates.map { it.replace(' ', '　').toByteArray() }.toTypedArray())
        return if (r.any { it.isNaN() }) null else r
    }

    /**
     * Scores [candidates] and produces zenz's greedy output in a single prefix-tree pass when possible,
     * falling back to autoregressive decode only for a divergent suffix. Null on failure or abort.
     */
    @Synchronized fun scoreAndGenerate(reading: String, context: String, candidates: List<String>): ScoreGen? {
        val h = handle
        if (h == 0L || candidates.isEmpty()) return null
        val n = candidates.size
        val buf = FloatArray(n + 1) { Float.NaN }
        val b = nativeScoreAndGenerate(
            h,
            prompt(reading, context).toByteArray(),
            candidates.map { it.replace(' ', '　').toByteArray() }.toTypedArray(),
            reading.length * 2 + 8,
            buf,
        ) ?: return null
        for (i in 0 until n) if (buf[i].isNaN()) return null
        val gen = String(b, Charsets.UTF_8).replace('　', ' ').ifEmpty { null }
        return ScoreGen(buf.copyOf(n), gen, buf[n])
    }

    /** zenz's own greedy conversion of [reading] (can fall outside the dictionary's N-best). */
    @Synchronized fun generate(reading: String, context: String): String? {
        val h = handle
        if (h == 0L) return null
        val b = nativeGenerate(h, prompt(reading, context).toByteArray(), reading.length * 2 + 8)
        return String(b, Charsets.UTF_8).replace('　', ' ').ifEmpty { null }
    }

    /** zenz's greedy continuation of [prefix] (the reading typed so far), with the prompt left open before EE01: the katakana
     *  it goes on with, as hiragana, cut at EE01 / anything that is not katakana or ー / 、。！？; null if none (v2 prompts: null). */
    @Synchronized fun predictInput(prefix: String, context: String, maxTokens: Int = 16): String? {
        val h = handle
        if (h == 0L || v2Prompt) return null
        val ctx = context.takeLast(40).replace(' ', '\u3000')
        val prompt = (if (ctx.isNotEmpty()) "\uEE02$ctx" else "") + "\uEE00" + Kana.toKatakana(prefix)
        val text = String(nativeGenerate(h, prompt.toByteArray(), maxTokens), Charsets.UTF_8)
        val out = StringBuilder()
        for (ch in text) {
            if (ch in '\u30A1'..'\u30F6' || ch == 'ー') out.append(ch) else break
        }
        return if (out.isEmpty()) null else Kana.toHiragana(out.toString())
    }

    @Synchronized fun close() {
        val h = synchronized(cancelLock) { val cur = handle; handle = 0L; cur }
        if (h != 0L) nativeFree(h)
    }

    companion object {
        @JvmStatic external fun nativeLoad(path: String, threads: Int): Long
        @JvmStatic external fun nativeCancel(handle: Long)
        @JvmStatic external fun nativeScore(handle: Long, prompt: ByteArray, candidates: Array<ByteArray>): FloatArray
        @JvmStatic external fun nativeScoreAndGenerate(handle: Long, prompt: ByteArray, candidates: Array<ByteArray>, maxTokens: Int, outNlls: FloatArray): ByteArray?
        @JvmStatic external fun nativeFree(handle: Long)
        @JvmStatic external fun nativeGenerate(handle: Long, prompt: ByteArray, maxTokens: Int): ByteArray

        fun load(path: String, threads: Int): Zenz? = nativeLoad(path, threads).takeIf { it != 0L }?.let { Zenz(it) }

        /**
         * Prompt layout. v3: [EE02 left context] EE00 katakana EE01.
         * v2 / v2.5 (the medium model): EE00 katakana [EE02 left context] EE01 (AzooKey's ZenzPromptBuilder).
         */
        @Volatile var v2Prompt = false

        fun prompt(reading: String, context: String): String {
            val ctx = context.takeLast(40).replace(' ', '\u3000')
            val input = "\uEE00" + Kana.toKatakana(reading)
            return if (v2Prompt) input + (if (ctx.isNotEmpty()) "\uEE02$ctx" else "") + "\uEE01"
            else (if (ctx.isNotEmpty()) "\uEE02$ctx" else "") + input + "\uEE01"
        }
    }
}
