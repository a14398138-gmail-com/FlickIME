package dev.flickime

import android.content.Context
import dev.flickime.engine.Converter
import dev.flickime.engine.Dictionary
import dev.flickime.engine.GlideDecoder
import dev.flickime.engine.Kana
import dev.flickime.engine.LanguageModel
import java.io.FileInputStream
import java.nio.channels.FileChannel

/** Loads the dictionary once per process. */
object Engine {
    @Volatile var converter: Converter? = null
    @Volatile private var zenzTried = false

    /** A zenz model the user imported (e.g. one fine-tuned on their own posts); used instead of the bundled one. */
    fun customZenz(c: Context) = java.io.File(c.filesDir, "zenz-custom.gguf")

    private val zenzLock = Any()
    private val glideLock = Any()
    private val lock = Any()

    /** Swaps the loaded model after an import / reset (slow; call off the main thread). */
    fun reloadZenz(c: Context) {
        synchronized(zenzLock) {
            val old = converter?.zenz
            converter?.zenz = null
            old?.cancel()
            old?.close()
            zenzTried = false
            loadZenz(c)
        }
    }

    /** Loads zenz into the converter (slow; call off the main thread). */
    fun loadZenz(c: Context) {
        synchronized(zenzLock) {
            if (zenzTried) return
            zenzTried = true
            runCatching {
                System.loadLibrary("zenzjni")
                val custom = customZenz(c)
                if (custom.length() > 0) {
                    dev.flickime.engine.Zenz.v2Prompt = false // imported models are v3 fine-tunes
                    get(c).let { it.config = it.config.copy(zenzGenerate = true) }
                    val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                    dev.flickime.engine.Zenz.load(custom.path, threads)?.let { z -> get(c).zenz = z; return }
                    android.util.Log.e("FlickIME", "imported zenz did not load; using the bundled one")
                }
                // llama.cpp needs a real file: copy the model out of the APK once.
                // zenz-medium.gguf (zenz-v2.5-medium, v2 prompt) when the build has it, else zenz.gguf (v3.1-small)
                val medium = runCatching { c.assets.openFd("zenz-medium.gguf").use { true } }.getOrDefault(false)
                val asset = if (medium) "zenz-medium.gguf" else "zenz.gguf"
                val f = java.io.File(c.filesDir, if (medium) "zenz-v2.5-medium.gguf" else "zenz-small.gguf")
                // drop copies of other / older models
                for (old in listOf("zenz-v3.1-small.gguf", if (medium) "zenz-small.gguf" else "zenz-v2.5-medium.gguf")) java.io.File(c.filesDir, old).delete()
                val size = c.assets.openFd(asset).use { it.length }
                if (!f.exists() || f.length() != size) {
                    val tmp = java.io.File(c.filesDir, "zenz.tmp")
                    c.assets.open(asset).use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                    tmp.renameTo(f)
                }
                dev.flickime.engine.Zenz.v2Prompt = medium
                // zenz's own greedy conversion joins the candidates (AJIMEE-Bench: 80.5% -> 87.5% with small v3.2)
                get(c).let { it.config = it.config.copy(zenzGenerate = true) }
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                dev.flickime.engine.Zenz.load(f.path, threads)?.let { z -> get(c).zenz = z }
            }.onFailure { android.util.Log.e("FlickIME", "zenz unavailable", it) }
        }
    }
    @Volatile private var glide: GlideDecoder? = null

    fun glide(c: Context): GlideDecoder = glide ?: synchronized(glideLock) {
        glide ?: run {
            val words = ArrayList<String>(40960)
            c.assets.open("en_words.txt").bufferedReader().use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isNotBlank()) words.add(line)
                }
            }
            GlideDecoder(words).also { g ->
                UserWordsStore.load(c).forEach { g.addUserWord(it) }
                g.load(GlideStore.load(c))
                glide = g
            }
        }
    }

    fun get(c: Context): Converter = converter ?: synchronized(lock) {
        converter ?: run {
            fun map(name: String) = c.assets.openFd(name).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.length)
            }
            fun readAsset(name: String) = c.assets.open(name).bufferedReader().use { it.readText() }
            fun table(name: String) = Kana.parseTable(readAsset(name))
            val conn = map("conn.bin").also { it.load() }
            val lm = runCatching { LanguageModel(map("lm.bin")) }.getOrNull()
            val predictIds = runCatching { readAsset("predict_ids.txt").trim().split(' ').map { it.toInt() }.toSet() }.getOrNull()
            Converter(Dictionary(map("dict.bin"), conn), table("en.tsv"), table("symbols.tsv"), lm = lm, predictIds = predictIds).also {
                it.singleKanji = runCatching { dev.flickime.engine.singleKanjiTable(readAsset("single_kanji.tsv")) }.getOrDefault(emptyMap())
                it.history.load(HistoryStore.load(c))
                it.userDict.load(UserDictStore.load(c))
                converter = it
            }
        }
    }
}
