package dev.flickime

import android.text.InputType
import java.text.BreakIterator

/**
 * Plans horizontal and vertical cursor moves inside the active input field so slides and arrow keys
 * stop at field boundaries instead of sending DPAD events that shift focus to adjacent views.
 */
class CursorMover {
    /** Text window around the cursor (`0 <= selStart <= selEnd <= text.length`; `offset == -1` if unknown). */
    data class TextWindow(val text: String, val selStart: Int, val selEnd: Int, val offset: Int)

    sealed class MoveAction {
        object Stay : MoveAction()
        data class SetSelection(val pos: Int) : MoveAction()
        data class SendDpad(val delta: Int) : MoveAction()
    }

    private var pendingFromStart = -1
    private var pendingFromEnd = -1
    private var pendingTarget = -1
    private var pendingAtMs = 0L

    fun reset() {
        pendingFromStart = -1
        pendingFromEnd = -1
        pendingTarget = -1
        pendingAtMs = 0L
    }

    fun onSelectionUpdated(newStart: Int, newEnd: Int) {
        if (pendingTarget >= 0 &&
            (minOf(newStart, newEnd) != pendingFromStart || maxOf(newStart, newEnd) != pendingFromEnd)
        ) {
            reset()
        }
    }

    fun planHorizontal(window: TextWindow?, delta: Int, nowMs: Long): MoveAction {
        if (delta == 0) return MoveAction.Stay
        if (window == null) {
            reset()
            return MoveAction.SendDpad(delta)
        }
        if (window.offset >= 0) {
            val reportedStart = window.offset + window.selStart
            val reportedEnd = window.offset + window.selEnd
            val stale = pendingTarget >= 0 &&
                reportedStart == pendingFromStart &&
                reportedEnd == pendingFromEnd &&
                (nowMs - pendingAtMs) in 0L..PENDING_WINDOW_MS
            if (stale) {
                val local = (pendingTarget - window.offset).coerceIn(0, window.text.length)
                val nextLocal = if (delta < 0) prevGrapheme(window.text, local) else nextGrapheme(window.text, local)
                val target = window.offset + nextLocal
                if (target == pendingTarget) {
                    pendingAtMs = nowMs
                    return MoveAction.Stay
                }
                pendingTarget = target
                pendingAtMs = nowMs
                return MoveAction.SetSelection(target)
            }
            reset()
            val nextLocal = when {
                window.selStart != window.selEnd -> if (delta < 0) window.selStart else window.selEnd
                delta < 0 -> prevGrapheme(window.text, window.selStart)
                else -> nextGrapheme(window.text, window.selEnd)
            }
            val target = window.offset + nextLocal
            if (window.selStart == window.selEnd && target == reportedStart) return MoveAction.Stay
            pendingFromStart = reportedStart
            pendingFromEnd = reportedEnd
            pendingTarget = target
            pendingAtMs = nowMs
            return MoveAction.SetSelection(target)
        }
        reset()
        if (window.selStart == window.selEnd) {
            if (delta < 0 && window.selStart <= 0) return MoveAction.Stay
            if (delta > 0 && window.selEnd >= window.text.length) return MoveAction.Stay
        }
        return MoveAction.SendDpad(delta)
    }

    fun canMoveVertical(inputType: Int, window: TextWindow?, delta: Int): Boolean {
        if (delta == 0) return false
        if (inputType == InputType.TYPE_NULL) return true
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val multiline = (cls == InputType.TYPE_CLASS_TEXT &&
            (inputType and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE)) != 0) ||
            (window?.text?.contains('\n') == true)
        if (!multiline) return false
        if (window != null && window.selStart == window.selEnd) {
            if (delta < 0 && window.selStart <= 0 && window.offset <= 0) return false
            if (delta > 0 && window.selEnd >= window.text.length) return false
        }
        return true
    }

    companion object {
        private const val PENDING_WINDOW_MS = 100L

        fun prevGrapheme(text: String, pos: Int): Int {
            if (pos <= 0 || text.isEmpty()) return 0
            val p = pos.coerceIn(0, text.length)
            val it = BreakIterator.getCharacterInstance()
            it.setText(text)
            val prev = it.preceding(p)
            return if (prev == BreakIterator.DONE) 0 else prev
        }

        fun nextGrapheme(text: String, pos: Int): Int {
            if (pos >= text.length) return text.length
            val p = pos.coerceIn(0, text.length)
            val it = BreakIterator.getCharacterInstance()
            it.setText(text)
            val next = it.following(p)
            return if (next == BreakIterator.DONE) text.length else next
        }
    }
}
