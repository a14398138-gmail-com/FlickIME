package dev.flickime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM with a non-exportable key in the Android Keystore. */
object Crypto {
    private const val ALIAS = "flickime_log_key"
    @Volatile private var cachedKey: SecretKey? = null

    private fun key(): SecretKey = cachedKey ?: synchronized(this) {
        cachedKey ?: run {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey) ?: run {
                val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                g.init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                g.generateKey()
            }
        }.also { cachedKey = it }
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    fun encryptLine(s: String): String = Base64.encodeToString(encrypt(s.toByteArray()), Base64.NO_WRAP)
    fun decryptLine(s: String): String = String(decrypt(Base64.decode(s, Base64.NO_WRAP)))
}

/** Append-only, line-by-line encrypted log of committed conversions. */
class CommitLog(private val context: Context) {
    private val file get() = File(context.filesDir, "commits.log")

    fun append(event: JSONObject) {
        runCatching { file.appendText(Crypto.encryptLine(event.toString()) + "\n") }
    }

    fun count(): Int = if (file.exists()) file.useLines { it.count { l -> l.isNotBlank() } } else 0
    fun sizeBytes(): Long = if (file.exists()) file.length() else 0

    /**
     * Writes decrypted JSONL and, last, an "export_end" line with the number of lines before it (from 1.58: a file
     * without it was cut on the way, as a 12/13 export was at exactly 512 KiB). Returns the lines and the bytes written.
     */
    fun exportTo(out: OutputStream): Pair<Int, Long> {
        var n = 0
        var bytes = 0L
        out.bufferedWriter().use { w ->
            fun put(s: String) { w.write(s); w.write("\n"); bytes += s.toByteArray().size + 1 }
            if (file.exists()) file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                runCatching { Crypto.decryptLine(line) }.onSuccess { put(it); n++ }
            }
            put(JSONObject().put("type", "export_end").put("ts", System.currentTimeMillis()).put("lines", n)
                .put("version", BuildConfig.VERSION_NAME).toString())
        }
        return n to bytes
    }

    fun clear() { file.delete() }
}

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("flickime", Context.MODE_PRIVATE)
    fun prefs(c: Context): android.content.SharedPreferences = p(c)
    fun padParams(c: Context): PadParams = PadParams(
        heightPct = p(c).getInt("pad_height_pct", 100),
        widthPct = p(c).getInt("pad_width_pct", 100),
        sidePermille = p(c).getInt("pad_side_permille", 205),
        gapPct = p(c).getInt("pad_gap_pct", 100),
        stripExtraDp = p(c).getInt("pad_strip_extra_dp", 14),
        handMode = p(c).getInt("pad_hand_mode", PadParams.HAND_STANDARD),
        align = p(c).getInt("pad_align", PadParams.ALIGN_CENTER),
    ).clamped()
    fun setPadParams(c: Context, v: PadParams) {
        val q = v.clamped()
        p(c).edit()
            .putInt("pad_height_pct", q.heightPct)
            .putInt("pad_width_pct", q.widthPct)
            .putInt("pad_side_permille", q.sidePermille)
            .putInt("pad_gap_pct", q.gapPct)
            .putInt("pad_strip_extra_dp", q.stripExtraDp)
            .putInt("pad_hand_mode", q.handMode)
            .putInt("pad_align", q.align)
            .apply()
    }
    fun loggingEnabled(c: Context) = p(c).getBoolean("logging", true)
    fun setLoggingEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("logging", v).apply()
    /** The last id handed to a log line ([dev.flickime.engine.LogIds]). */
    fun logSeq(c: Context) = p(c).getLong("log_seq", 0L)
    fun setLogSeq(c: Context, v: Long) = p(c).edit().putLong("log_seq", v).apply()
    /** 1.55's one-off clean-up of particle-ending phrases in the history ([dev.flickime.engine.HistoryCleanup]) ran. */
    fun historyParticleCleanupDone(c: Context) = p(c).getBoolean("history_particle_cleanup", false)
    fun setHistoryParticleCleanupDone(c: Context) = p(c).edit().putBoolean("history_particle_cleanup", true).apply()
    // floating is remembered per orientation: landscape floats by default, portrait docks
    private fun land(c: Context) =
        c.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    private fun sfx(c: Context) = if (land(c)) "_land" else ""
    fun floating(c: Context) = p(c).getBoolean("floating" + sfx(c), land(c))
    fun setFloating(c: Context, v: Boolean) = p(c).edit().putBoolean("floating" + sfx(c), v).apply()
    /** Navigation bar height last seen (px), per orientation: the first frame of a new keyboard uses it. */
    fun navInset(c: Context, landscape: Boolean) = p(c).getInt(if (landscape) "nav_inset_l" else "nav_inset_p", -1)
    fun setNavInset(c: Context, landscape: Boolean, v: Int) = p(c).edit().putInt(if (landscape) "nav_inset_l" else "nav_inset_p", v).apply()
    /** Floating card width over the portrait screen width (per orientation); -1 = default. */
    fun floatScale(c: Context) = p(c).getFloat("float_scale" + sfx(c), -1f)
    fun setFloatScale(c: Context, v: Float) = p(c).edit().putFloat("float_scale" + sfx(c), v).apply()
    /** Rows of candidates in the bar (portrait, docked): 1–3. */
    fun barRows(c: Context) = p(c).getInt("bar_rows", 1).coerceIn(1, 3)
    fun setBarRows(c: Context, v: Int) = p(c).edit().putInt("bar_rows", v.coerceIn(1, 3)).apply()
    /** The ▾ button that pulls up the candidate list (the list also opens by swiping the bar up). */
    fun expandButton(c: Context) = p(c).getBoolean("expand_button", true)
    fun setExpandButton(c: Context, v: Boolean) = p(c).edit().putBoolean("expand_button", v).apply()
    fun floatPos(c: Context) = p(c).getFloat("float_x" + sfx(c), -1f) to p(c).getFloat("float_y" + sfx(c), -1f)
    fun setFloatPos(c: Context, x: Float, y: Float) =
        p(c).edit().putFloat("float_x" + sfx(c), x).putFloat("float_y" + sfx(c), y).apply()
    fun rainbowComposing(c: Context) = p(c).getBoolean("rainbow", false)
    fun setRainbowComposing(c: Context, v: Boolean) = p(c).edit().putBoolean("rainbow", v).apply()
    fun zenzEnabled(c: Context) = p(c).getBoolean("zenz", true)
    fun setZenzEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("zenz", v).apply()
    fun liveConversion(c: Context) = p(c).getBoolean("live_conversion", false)
    fun setLiveConversion(c: Context, v: Boolean) = p(c).edit().putBoolean("live_conversion", v).apply()
    /** Right after a commit, the words that came next before (Converter.nextWords) in the empty bar. */
    fun nextWordPrediction(c: Context) = p(c).getBoolean("next_word", true)
    fun setNextWordPrediction(c: Context, v: Boolean) = p(c).edit().putBoolean("next_word", v).apply()
    /** Next words may be particles / auxiliaries too (Converter.nextWordFilter 0; off = 1). */
    fun nextWordParticles(c: Context) = p(c).getBoolean("next_word_particles", true)
    fun setNextWordParticles(c: Context, v: Boolean) = p(c).edit().putBoolean("next_word_particles", v).apply()
    /** zenz judges the wider slip repairs too (a neighbouring key, わ ⇄ ゛): Converter.zenzSlipFixes. */
    fun wideSlips(c: Context) = p(c).getBoolean("wide_slips", true)
    fun setWideSlips(c: Context, v: Boolean) = p(c).edit().putBoolean("wide_slips", v).apply()
    /**
     * Plain kana first on 3+ kana readings zenz ranks as kana (ConverterConfig.kanaFirstLong, live conversion only):
     * "off" / "on" / "alternate" (on and off on alternating days, so the phone's own log compares the two).
     */
    val KANA_FIRST_LONG_VALUES = listOf("off", "on", "alternate")
    fun kanaFirstLong(c: Context): String =
        p(c).getString("kana_first_long", null)?.takeIf { it in KANA_FIRST_LONG_VALUES } ?: "alternate"
    fun setKanaFirstLong(c: Context, v: String) = p(c).edit().putString("kana_first_long", v).apply()
    /** [kanaFirstLong] for today: "alternate" is on on even days (the local date's epoch day). */
    fun kanaFirstLongOn(c: Context): Boolean = when (kanaFirstLong(c)) {
        "on" -> true
        "off" -> false
        else -> java.time.LocalDate.now().toEpochDay() % 2 == 0L
    }
    /** A held / slid ⌫ stops for a moment in front of 、。 and where the composition ends (KeyboardView.HIT_STOP_MS). */
    fun deleteHitStop(c: Context) = p(c).getBoolean("delete_hit_stop", true)
    fun setDeleteHitStop(c: Context, v: Boolean) = p(c).edit().putBoolean("delete_hit_stop", v).apply()
    fun markUnsure(c: Context) = p(c).getBoolean("mark_unsure", true)
    fun setMarkUnsure(c: Context, v: Boolean) = p(c).edit().putBoolean("mark_unsure", v).apply()
    fun romajiInput(c: Context) = p(c).getBoolean("romaji_input", false)
    fun setRomajiInput(c: Context, v: Boolean) = p(c).edit().putBoolean("romaji_input", v).apply()
    const val DEFAULT_FLICK_DP = 22
    fun flickThresholdDp(c: Context) = p(c).getInt("flick_dp", DEFAULT_FLICK_DP)
    fun setFlickThresholdDp(c: Context, v: Int) = p(c).edit().putInt("flick_dp", v).apply()
    fun glassTheme(c: Context) = p(c).getBoolean("glass", true)
    fun setGlassTheme(c: Context, v: Boolean) = p(c).edit().putBoolean("glass", v).apply()
    fun glassTransparent(c: Context) = p(c).getBoolean("glass_transparent", true)
    fun setGlassTransparent(c: Context, v: Boolean) = p(c).edit().putBoolean("glass_transparent", v).apply()
    fun glassTone(c: Context) = p(c).getInt("glass_tone", 0).coerceIn(0, 2)
    fun setGlassTone(c: Context, v: Int) = p(c).edit().putInt("glass_tone", v.coerceIn(0, 2)).apply()
    /** Changes whenever the look changes, so the keyboard knows to rebuild. */
    fun themeKey(c: Context) = "${glassTheme(c)}:${glassTransparent(c)}:${glassTone(c)}:${p(c).getLong("bg", 0)}:${glassParams(c)}:${barRows(c)}"
    fun glassParams(c: Context): GlassParams =
        GlassParams.fields.fold(GlassParams()) { acc, f -> acc.with(f.first, p(c).getInt("glass_${f.first}", 100)) }
    fun setGlassParams(c: Context, g: GlassParams) = p(c).edit().apply {
        GlassParams.fields.forEach { putInt("glass_${it.first}", g.get(it.first)) }
    }.apply()
    fun touchBackground(c: Context) = p(c).edit().putLong("bg", System.currentTimeMillis()).apply()
}

/** Encrypted storage for the learned (reading → surface) history. */
object HistoryStore {
    fun f(c: Context) = File(c.filesDir, "history.bin")
    /** The history as it was before [dev.flickime.engine.HistoryCleanup] ran (written once, never replaced). */
    fun backup(c: Context) = File(c.filesDir, "history.bin.bak")
    fun load(c: Context): String = StoreIo.readText(f(c)) ?: ""
    fun save(c: Context, text: String) { StoreIo.write(f(c), text.toByteArray()) }
    fun clear(c: Context) { StoreIo.clear(f(c)) }
}

/** Encrypted storage for imported user-dictionary words. */
object UserDictStore {
    private fun f(c: Context) = File(c.filesDir, "userdict.bin")
    fun load(c: Context): String = StoreIo.readText(f(c)) ?: ""
    fun save(c: Context, text: String) { StoreIo.write(f(c), text.toByteArray()) }
    fun clear(c: Context) { StoreIo.clear(f(c)) }
}

/** Encrypted list of English words the user typed by hand (one per line). */
object UserWordsStore {
    private fun f(c: Context) = File(c.filesDir, "userwords.bin")
    fun load(c: Context): List<String> =
        StoreIo.readText(f(c))?.lines()?.filter { it.isNotBlank() } ?: emptyList()
    @Synchronized fun add(c: Context, word: String) {
        val all = (load(c) + word).distinct()
        StoreIo.write(f(c), all.joinToString("\n").toByteArray())
    }
    fun clear(c: Context) { StoreIo.clear(f(c)) }
}

/** What the glide decoder learned about this user (counts, word pairs), encrypted. */
object GlideStore {
    private fun f(c: Context) = File(c.filesDir, "glide.bin")
    fun load(c: Context): String = StoreIo.readText(f(c)) ?: ""
    @Synchronized fun save(c: Context, text: String) { StoreIo.write(f(c), text.toByteArray()) }
    fun clear(c: Context) { StoreIo.clear(f(c)) }
}

/** Clipboard history kept by the keyboard (encrypted, like everything else it stores). */
data class ClipItem(val text: String, val pinned: Boolean, val time: Long)

object ClipStore {
    private const val MAX_UNPINNED = 30
    private fun f(c: Context) = File(c.filesDir, "clips.bin")

    fun load(c: Context): MutableList<ClipItem> = runCatching {
        val arr = org.json.JSONArray(StoreIo.readText(f(c)) ?: return@runCatching ArrayList<ClipItem>())
        MutableList(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ClipItem(o.getString("t"), o.optBoolean("p"), o.optLong("ts"))
        }
    }.getOrElse { ArrayList() }

    fun save(c: Context, items: List<ClipItem>) {
        val arr = org.json.JSONArray()
        items.forEach { arr.put(JSONObject().put("t", it.text).put("p", it.pinned).put("ts", it.time)) }
        StoreIo.write(f(c), arr.toString().toByteArray())
    }

    /** Newest first; pinned items are never dropped. */
    fun add(items: MutableList<ClipItem>, text: String) {
        val old = items.firstOrNull { it.text == text }
        items.removeAll { it.text == text }
        items.add(0, ClipItem(text, old?.pinned ?: false, System.currentTimeMillis()))
        var unpinned = 0
        items.removeAll { !it.pinned && ++unpinned > MAX_UNPINNED }
    }

    /** Bumped on clear so a running keyboard drops its in-memory copy too. */
    @Volatile var generation = 0

    fun clear(c: Context) { StoreIo.clear(f(c)); generation++ }
}

/**
 * Writes via a temp file + fsync + rename, so being killed mid-save can never leave a
 * half-written (and therefore undecryptable) history or dictionary behind.
 */
fun atomicWrite(target: File, bytes: ByteArray) {
    // One writer per target, each with its own temp file: a shared "<file>.tmp" let two overlapping saves
    // rename each other's temp away and lose the file.
    synchronized(StoreIo.lock(target)) {
        val tmp = File.createTempFile(target.name + ".", ".tmp", target.parentFile)
        try {
            java.io.FileOutputStream(tmp).use { o -> o.write(bytes); o.fd.sync() }
            if (!tmp.renameTo(target)) { target.delete(); check(tmp.renameTo(target)) { "rename failed" } }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}

/**
 * Reads for the encrypted stores that tells "no file yet" (empty, fine) from "could not read it" (a transient
 * Keystore error, say). On a failure the file stays where it is (a copy goes to <name>.bad) and the store is not
 * written again this process, so a bad start can never replace good data with an almost empty file; the next start
 * reads it again. When the same file already failed before (its copy is there), its key is taken as gone for good:
 * the store is written again, so learning does not stop forever, and the copy is kept.
 */
internal object StoreIo {
    private val bad = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun lock(f: File): Any = locks.getOrPut(f.path) { Any() }

    /** Decrypted bytes, or null when the file is missing or unreadable. */
    fun read(f: File): ByteArray? {
        if (!f.exists()) return null
        return try {
            Crypto.decrypt(f.readBytes()).also { bad.remove(f.path) }
        } catch (e: Exception) {
            val copy = File(f.path + ".bad")
            val seen = runCatching { copy.exists() && copy.readBytes().contentEquals(f.readBytes()) }.getOrDefault(false)
            if (!seen) {
                bad.add(f.path)
                runCatching { f.copyTo(copy, overwrite = true) }
            }
            null
        }
    }

    fun readText(f: File): String? = read(f)?.let { String(it) }

    /** Encrypts and writes, unless this store failed to load (then the old data stays untouched). */
    fun write(f: File, plain: ByteArray) {
        if (f.path in bad) return
        runCatching { atomicWrite(f, Crypto.encrypt(plain)) }
    }

    /** The user cleared the store on purpose: later saves are fine again. */
    fun clear(f: File) { f.delete(); bad.remove(f.path) }
}

/** The user's registered phrases (定型文), encrypted. */
object SnippetStore {
    private fun f(c: Context) = File(c.filesDir, "snippets.bin")
    fun load(c: Context): List<String> = runCatching {
        val arr = org.json.JSONArray(StoreIo.readText(f(c)) ?: return@runCatching emptyList<String>())
        List(arr.length()) { arr.getString(it) }
    }.getOrElse { emptyList() }
    fun save(c: Context, items: List<String>) {
        val arr = org.json.JSONArray(); items.forEach { arr.put(it) }
        StoreIo.write(f(c), arr.toString().toByteArray())
    }
}
