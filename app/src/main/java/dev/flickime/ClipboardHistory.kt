package dev.flickime

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.view.inputmethod.InputConnection
import java.util.concurrent.Executor

/**
 * What the user copied (the 📋 panel's data): follows the system clipboard, keeps the history (pinned items
 * first in the panel), saves it off the main thread, and pastes. [onChanged] runs on the main thread after
 * something new was copied.
 */
class ClipboardHistory(private val context: Context, private val io: Executor, private val main: Handler, private val onChanged: () -> Unit) {
    private val clipboard by lazy { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    val clips: MutableList<ClipItem> = ArrayList()
    /** The newest clip is offered as a chip in the bar until then. */
    var recentShownUntil = 0L
    private var generation = ClipStore.generation
    private val listener = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }

    /** Starts following the clipboard and loads the saved history. */
    fun start() {
        clipboard.addPrimaryClipChangedListener(listener)
        io.execute { val loaded = ClipStore.load(context); main.post { clips.addAll(0, loaded.filter { l -> clips.none { it.text == l.text } }) } }
    }

    fun stop() { runCatching { clipboard.removePrimaryClipChangedListener(listener) } }

    /** The history was cleared in the settings since it was loaded: forget it here too. */
    fun checkCleared() {
        if (generation != ClipStore.generation) { generation = ClipStore.generation; clips.clear(); recentShownUntil = 0 }
    }

    private fun onClipChanged() {
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return
        // passwords copied from password managers are flagged sensitive: never keep them
        if (Build.VERSION.SDK_INT >= 24 &&
            clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return
        val text = (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).coerceToText(context).toString() }.trim()
        // long copies are kept too (up to ~100k characters; the panel shows only the start)
        if (text.isEmpty() || text.length > 100_000) return
        if (generation != ClipStore.generation) { generation = ClipStore.generation; clips.clear() }
        ClipStore.add(clips, text)
        recentShownUntil = System.currentTimeMillis() + 60_000
        save()
        onChanged()
    }

    /** The newest clip while it is still offered as a chip. */
    fun recent(): ClipItem? = clips.firstOrNull()?.takeIf { System.currentTimeMillis() < recentShownUntil }

    fun togglePin(text: String) {
        val i = clips.indexOfFirst { it.text == text }
        if (i >= 0) clips[i] = clips[i].copy(pinned = !clips[i].pinned)
        save()
    }

    fun remove(text: String) { clips.removeAll { it.text == text }; save() }

    fun save() {
        val snapshot = clips.toList()
        io.execute { ClipStore.save(context, snapshot) }
    }

    /** Pastes [stored] (the system clipboard's own copy when it is the same clip: never shorter than ours). */
    fun paste(stored: String, ic: InputConnection) {
        val sys = runCatching {
            clipboard.primaryClip?.let { c -> (0 until c.itemCount).joinToString("\n") { c.getItemAt(it).coerceToText(context).toString() }.trim() }
        }.getOrNull()
        val text = if (sys != null && sys.length >= stored.length && sys.startsWith(stored.take(40))) sys else stored
        // long text in pieces: some editors (web pages) drop the rest of one very long commit
        ic.beginBatchEdit()
        var i = 0
        while (i < text.length) {
            var j = minOf(text.length, i + 1000)
            if (j < text.length && Character.isHighSurrogate(text[j - 1])) j--
            ic.commitText(text.substring(i, j), 1)
            i = j
        }
        ic.endBatchEdit()
        recentShownUntil = 0
    }
}
