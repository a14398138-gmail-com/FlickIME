package dev.flickime

import android.content.Context
import android.os.Handler
import android.view.inputmethod.InputConnection
import dev.flickime.engine.Candidate
import dev.flickime.engine.GlideDecoder
import java.util.concurrent.Executor

/**
 * The English keyboard's word handling: completions of the word being typed and the next word after a space
 * (shown in the candidate bar), glide typing (the glided word can be swapped for another candidate, ⌫ removes
 * it whole), and teaching the glide decoder the words the user ends up with.
 */
class EnglishTyping(private val host: Host) {
    /** What English typing needs from the keyboard service. */
    interface Host {
        val context: Context
        /** Conversion / decoding thread. */
        val worker: Executor
        /** File I/O thread. */
        val io: Executor
        val main: Handler
        val inputConnection: InputConnection?
        /** A password field or one that asked for no learning. */
        val isPrivate: Boolean
        /** The English keyboard is showing. */
        val alphaMode: Boolean
        /** Japanese is being composed (the bar belongs to the conversion then). */
        val composing: Boolean
        /** Shift is on for the glide (capitalise the word). */
        val glideCaps: Boolean
        /** What the candidate bar shows now. */
        val candidates: List<Candidate>
        /** Shows [list] in the candidate bar with [selected] highlighted (-1: none). */
        fun showCandidates(list: List<Candidate>, selected: Int)
        /** Sends one ⌫ key to the editor. */
        fun sendDelete()
    }

    // glide typing state: the last glided word can be swapped for another candidate
    /** The bar shows the alternatives of the word just glided. */
    var glideMode = false
        private set
    private var glidePrefix = ""
    private var glideCommitted = ""
    private var glidePath: List<GlideDecoder.P>? = null
    private var glideGeom: Triple<Map<Char, GlideDecoder.P>, Float, Float>? = null
    private var glidePrev = ""

    // English word being typed key by key; unknown words get learned for glide typing
    private val typedWord = StringBuilder()
    private var typedWordValid = false

    /** Candidates in the bar are completions of the word being typed (English), not conversions. */
    var typeSuggest = false
        private set
    private var suggestSeq = 0
    /** Cursor jumps until then come from accepting a suggestion, not from the user moving the cursor. */
    private var suggestEditUntil = 0L

    private fun isWordChar(ch: Char) = ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\''

    /** Forgets the word being typed (a new field). */
    fun reset() { typedWord.setLength(0); typedWordValid = false }

    /** The English word being typed (for the log). */
    fun typedWordText() = typedWord.toString()

    fun finishTypedWord() {
        val w = typedWord.toString().trim('\'')
        val valid = typedWordValid
        typedWord.setLength(0); typedWordValid = false
        if (!valid || host.isPrivate || w.length < 2 || !w.any { it.isLetter() }) return
        val ctx = host.context
        // typed words count too (the word before it, from the text in front of what was typed)
        val beforeAll = host.inputConnection?.getTextBeforeCursor(w.length + 41, 0)?.toString().orEmpty()
        val cut = beforeAll.lastIndexOf(w)
        // a sentence-start capital is not the word's spelling (Gonna would show capitalised mid-sentence too)
        val sentenceStart = cut >= 0 && GlideDecoder.startsSentence(beforeAll.substring(0, cut))
        // before learnGlide: the worker runs in order, and once learned the word is no longer new, so its spelling
        // (FlickIME, not flickime) was never kept
        host.worker.execute {
            val g = runCatching { Engine.glide(ctx) }.getOrNull() ?: return@execute
            if (!g.contains(w)) {
                g.addUserWord(w, sentenceStart)
                val keep = GlideDecoder.userForm(w, sentenceStart)
                host.io.execute { UserWordsStore.add(ctx, keep) }
            } else if (!sentenceStart && g.respell(w)) host.io.execute { UserWordsStore.add(ctx, w) }
        }
        learnGlide(w, previousWord(if (cut >= 0) beforeAll.substring(0, cut) else ""), null, null)
    }

    /** [text] was typed on the English keyboard (before it is sent to the editor). */
    fun trackTyped(text: String) {
        if (text.length == 1 && isWordChar(text[0])) {
            if (typedWord.isEmpty()) {
                // only words that start at a word boundary
                val before = host.inputConnection?.getTextBeforeCursor(1, 0)?.toString().orEmpty()
                typedWordValid = before.isEmpty() || !isWordChar(before[0]) && !before[0].isDigit()
            }
            typedWord.append(text)
            suggestTyping()
        } else {
            val prev = typedWord.toString()
            finishTypedWord()
            if (text == " " && prev.isNotEmpty()) suggestNext(prev) else clearSuggestions()
        }
    }

    /** Completions of the typed word (posted back in order; stale results are dropped). */
    private fun suggestTyping() {
        val w = typedWord.toString()
        if (!typedWordValid || w.isEmpty() || host.isPrivate) { clearSuggestions(); return }
        val prev = previousWord(host.inputConnection?.getTextBeforeCursor(w.length + 40, 0)?.toString().orEmpty().dropLast(w.length))
        val my = ++suggestSeq
        val caps = w.first().isUpperCase()
        val ctx = host.context
        host.worker.execute {
            val list = runCatching { Engine.glide(ctx).complete(w, prev) }.getOrDefault(emptyList())
                .map { if (caps) it.replaceFirstChar { c -> c.uppercase() } else it }
            host.main.post {
                if (my != suggestSeq || glideMode || !host.alphaMode || typedWord.toString() != w) return@post
                showSuggestions(list)
            }
        }
    }

    /** After a word and a space: what this user usually writes next. */
    private fun suggestNext(prev: String) {
        if (host.isPrivate) return
        val my = ++suggestSeq
        val ctx = host.context
        host.worker.execute {
            val list = runCatching { Engine.glide(ctx).nextWords(prev) }.getOrDefault(emptyList())
            host.main.post { if (my == suggestSeq && !glideMode && host.alphaMode && typedWord.isEmpty()) showSuggestions(list) }
        }
    }

    fun showSuggestions(list: List<String>) {
        if (list.isEmpty()) { clearSuggestions(); return }
        typeSuggest = true
        host.showCandidates(list.map { Candidate(it, 0, Candidate.Kind.ENGLISH) }, -1)
    }

    fun clearSuggestions() {
        suggestSeq++
        if (!typeSuggest) return
        typeSuggest = false
        if (!host.composing && !glideMode) host.showCandidates(emptyList(), -1)
    }

    /** Tapped a suggestion: it replaces the word being typed, followed by a space (like Gboard). */
    fun acceptSuggestion(i: Int) {
        val ic = host.inputConnection ?: return
        val w = host.candidates.getOrNull(i)?.surface ?: return
        val typed = typedWord.toString()
        val prevForLearn = previousWord(ic.getTextBeforeCursor(typed.length + 40, 0)?.toString().orEmpty().dropLast(typed.length))
        suggestEditUntil = android.os.SystemClock.uptimeMillis() + 400
        ic.beginBatchEdit()
        if (typed.isNotEmpty() && ic.getTextBeforeCursor(typed.length, 0)?.toString() == typed) ic.deleteSurroundingText(typed.length, 0)
        ic.commitText("$w ", 1)
        ic.endBatchEdit()
        typedWord.setLength(0); typedWordValid = false
        typeSuggest = false
        learnGlide(w, prevForLearn, null, null)
        suggestNext(w)
    }

    /** Long-press → bin on an English suggestion: it is not suggested again. */
    fun blockSuggestion(c: Candidate) {
        val ctx = host.context
        host.worker.execute {
            val g = runCatching { Engine.glide(ctx) }.getOrNull() ?: return@execute
            g.block(c.surface)
            val text = g.serialize()
            host.io.execute { GlideStore.save(ctx, text) }
        }
    }

    /** A key other than a letter: updates the word being typed (before the key does its work). */
    fun beforeAction(action: Action) {
        if (action == Action.Backspace && typedWord.isNotEmpty()) { typedWord.deleteCharAt(typedWord.length - 1); if (host.alphaMode) host.main.post { suggestTyping() } }
        else if (action == Action.Left || action == Action.Right || action == Action.CursorLeft || action == Action.CursorRight) { typedWord.setLength(0); typedWordValid = false; clearSuggestions() }
        else if (action != Action.Backspace && action != Action.Shift) { finishTypedWord(); clearSuggestions() }
        else if (action == Action.Backspace && typeSuggest) clearSuggestions()
    }

    /** The cursor moved with nothing composed; a jump not explained by our own typing breaks word tracking. */
    fun cursorMoved(oldSelEnd: Int, newSelStart: Int, newSelEnd: Int) {
        val typedJump = newSelStart == newSelEnd && newSelStart - oldSelEnd in 0..(if (glideMode) glideCommitted.length else 1)
        val ownEdit = android.os.SystemClock.uptimeMillis() < suggestEditUntil
        if (!typedJump && !ownEdit) { typedWord.setLength(0); typedWordValid = false; endGlide(); clearSuggestions() }
    }

    /** The last word before the cursor (for the glide decoder's word pairs). */
    private fun previousWord(before: String): String =
        PREV_WORD_RE.find(before.takeLast(40))?.groupValues?.get(1).orEmpty()

    /** Teach the glide decoder the word the user ended up with (and save, off the main thread). */
    private fun learnGlide(word: String, previous: String, path: List<GlideDecoder.P>?, geom: Triple<Map<Char, GlideDecoder.P>, Float, Float>?) {
        if (host.isPrivate || word.length < 2) return
        val ctx = host.context
        host.worker.execute {
            val g = runCatching { Engine.glide(ctx) }.getOrNull() ?: return@execute
            g.learn(word, previous, path, geom?.first, geom?.second ?: 1f, geom?.third ?: 1f)
            val text = g.serialize()
            host.io.execute { GlideStore.save(ctx, text) }
        }
    }

    fun endGlide(learn: Boolean = true) {
        if (!glideMode) return
        // the glided word (whichever candidate is in place now) stays: learn it
        if (learn) {
            val word = glideCommitted.removePrefix(glidePrefix)
            val before = host.inputConnection?.getTextBeforeCursor(glideCommitted.length + 2, 0)?.toString().orEmpty()
            if (word.isNotEmpty() && before.trimEnd().endsWith(word)) learnGlide(word, glidePrev, glidePath, glideGeom)
        }
        glidePath = null; glideGeom = null
        glideMode = false; glideCommitted = ""; glidePrefix = ""
        host.showCandidates(emptyList(), -1)
    }

    fun onGlide(path: List<GlideDecoder.P>, centers: Map<Char, GlideDecoder.P>, keyWidth: Float, keyHeight: Float) {
        typeSuggest = false; suggestSeq++
        finishTypedWord()
        val caps = host.glideCaps
        val prev = previousWord(host.inputConnection?.getTextBeforeCursor(40, 0)?.toString().orEmpty())
        val ctx = host.context
        host.worker.execute {
            val words = runCatching { Engine.glide(ctx).decode(path, centers, keyWidth, keyHeight, previous = prev) }.getOrDefault(emptyList())
                .map { w -> if (caps) w.replaceFirstChar { it.uppercase() } else if (w == "i" || w.startsWith("i'")) w.replaceFirstChar { it.uppercase() } else w }
            host.main.post {
                // results are posted in order, so quick successive glides are all kept
                if (words.isEmpty() || !host.alphaMode) return@post
                val ic = host.inputConnection ?: return@post
                endGlide()
                val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
                glidePrefix = if (before.isNotEmpty() && !before[0].isWhitespace() && before[0] !in "([{\"'") " " else ""
                glideCommitted = glidePrefix + words[0]
                ic.commitText(glideCommitted, 1)
                glideMode = true
                glidePath = path; glideGeom = Triple(centers, keyWidth, keyHeight); glidePrev = prev
                host.showCandidates(words.map { Candidate(it, 0, Candidate.Kind.ENGLISH) }, 0)
            }
        }
    }

    /** Tapped another candidate of the glided word: it takes the word's place. */
    fun replaceGlide(i: Int) {
        val ic = host.inputConnection ?: return
        val list = host.candidates
        val w = list.getOrNull(i)?.surface ?: return
        ic.beginBatchEdit()
        ic.deleteSurroundingText(glideCommitted.length, 0)
        glideCommitted = glidePrefix + w
        ic.commitText(glideCommitted, 1)
        ic.endBatchEdit()
        host.showCandidates(list, i)
    }

    /**
     * ⌫ right after a glide removes the whole word (like Gboard), but only if the cursor is still right after it.
     * Returns false when the last thing typed was not a glide.
     */
    fun backspaceAfterGlide(): Boolean {
        if (!glideMode) return false
        val ic = host.inputConnection ?: return false
        val word = glideCommitted.removePrefix(glidePrefix)
        val before = ic.getTextBeforeCursor(glideCommitted.length, 0)?.toString().orEmpty()
        endGlide(learn = false)   // deleted right away: not what the user wanted
        when {
            // the word plus the space we put in front of it
            before == glidePrefix + word -> ic.deleteSurroundingText(before.length, 0)
            // some apps trim or change that space: still remove the whole word
            word.isNotEmpty() && before.endsWith(word) -> ic.deleteSurroundingText(word.length, 0)
            else -> host.sendDelete()
        }
        return true
    }

    companion object {
        private val PREV_WORD_RE = Regex("([A-Za-z']+)[^A-Za-z']*$")
    }
}
