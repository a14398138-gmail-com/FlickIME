package dev.flickime

import android.text.InputType
import dev.flickime.CursorMover.MoveAction
import dev.flickime.CursorMover.TextWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMoverTest {
    @Test
    fun movesWithinAsciiJapaneseAndMultilineText() {
        val mover = CursorMover()
        assertEquals(MoveAction.SetSelection(2), mover.planHorizontal(TextWindow("abc", 3, 3, 0), -1, 100))
        mover.reset()
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(TextWindow("あいう", 0, 0, 0), +1, 200))
        mover.reset()
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(TextWindow("a\nb", 2, 2, 0), -1, 300))
        mover.reset()
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abc", 1, 1, 0), 0, 400))
    }

    @Test
    fun clampsAtEdgesAndEmptyFieldWithoutSendDpad() {
        val mover = CursorMover()
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abc", 0, 0, 0), -1, 100))
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abc", 3, 3, 0), +1, 110))
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("", 0, 0, 0), -1, 120))
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("", 0, 0, 0), +1, 130))
    }

    @Test
    fun collapsesSelectionToRequestedEdge() {
        val mover = CursorMover()
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(TextWindow("abcd", 1, 3, 0), -1, 100))
        mover.reset()
        assertEquals(MoveAction.SetSelection(3), mover.planHorizontal(TextWindow("abcd", 1, 3, 0), +1, 200))

        // Selection starting at 0 collapses to 0 and subsequent left stays at 0
        mover.reset()
        assertEquals(MoveAction.SetSelection(0), mover.planHorizontal(TextWindow("abcd", 0, 2, 0), -1, 300))
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abcd", 0, 2, 0), -1, 310))

        // Selection ending at text.length collapses to end and subsequent right stays at end
        mover.reset()
        assertEquals(MoveAction.SetSelection(4), mover.planHorizontal(TextWindow("abcd", 2, 4, 0), +1, 400))
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abcd", 2, 4, 0), +1, 410))
    }

    @Test
    fun stepsByGraphemeOverSurrogatesCombiningMarksAndCrlf() {
        val mover = CursorMover()
        val emoji = "a\uD83D\uDE00b" // "a😀b" (length 4)
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(TextWindow(emoji, 3, 3, 0), -1, 100))
        mover.reset()
        assertEquals(MoveAction.SetSelection(3), mover.planHorizontal(TextWindow(emoji, 1, 1, 0), +1, 200))

        val combining = "か\u3099x" // base + combining dakuten + x (length 3)
        mover.reset()
        assertEquals(MoveAction.SetSelection(0), mover.planHorizontal(TextWindow(combining, 2, 2, 0), -1, 300))
        mover.reset()
        assertEquals(MoveAction.SetSelection(2), mover.planHorizontal(TextWindow(combining, 0, 0, 0), +1, 400))

        val crlf = "a\r\nb" // length 4
        mover.reset()
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(TextWindow(crlf, 3, 3, 0), -1, 500))
        mover.reset()
        assertEquals(MoveAction.SetSelection(3), mover.planHorizontal(TextWindow(crlf, 1, 1, 0), +1, 600))
    }

    @Test
    fun supportsNonZeroWindowOffset() {
        val mover = CursorMover()
        val w = TextWindow("hello world", 5, 5, offset = 200)
        assertEquals(MoveAction.SetSelection(204), mover.planHorizontal(w, -1, 100))
        mover.reset()
        assertEquals(MoveAction.SetSelection(206), mover.planHorizontal(w, +1, 200))
    }

    @Test
    fun optimisticStepsHandleStaleSelectionReversalUpdatesAndTimeout() {
        val mover = CursorMover()
        val stale = TextWindow("abcd", 2, 2, 0)

        // Rapid slides while editor keeps reporting sel=2..2
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(stale, -1, 100))
        assertEquals(MoveAction.SetSelection(0), mover.planHorizontal(stale, -1, 120))
        assertEquals(MoveAction.Stay, mover.planHorizontal(stale, -1, 140))

        // Reverse direction before editor catches up
        assertEquals(MoveAction.SetSelection(1), mover.planHorizontal(stale, +1, 160))

        // Unrelated/expected onSelectionUpdated clears pending state back to reported window
        mover.onSelectionUpdated(1, 1)
        assertEquals(MoveAction.SetSelection(3), mover.planHorizontal(stale, +1, 180))

        // Pending state expires after > 100ms even if onSelectionUpdated didn't clear it
        assertEquals(MoveAction.SetSelection(3), mover.planHorizontal(stale, +1, 400))
    }

    @Test
    fun unknownOffsetFallbackAndNullWindowBehavior() {
        val mover = CursorMover()
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abc", 0, 0, -1), -1, 100))
        assertEquals(MoveAction.Stay, mover.planHorizontal(TextWindow("abc", 3, 3, -1), +1, 110))
        assertEquals(MoveAction.SendDpad(-1), mover.planHorizontal(TextWindow("abc", 1, 1, -1), -1, 120))
        assertEquals(MoveAction.SendDpad(+1), mover.planHorizontal(TextWindow("abc", 1, 1, -1), +1, 130))

        // Active selection with unknown offset delegates to SendDpad
        assertEquals(MoveAction.SendDpad(-1), mover.planHorizontal(TextWindow("abc", 0, 2, -1), -1, 140))

        // Null window (e.g. TYPE_NULL terminals) uses raw SendDpad
        assertEquals(MoveAction.SendDpad(-1), mover.planHorizontal(null, -1, 150))
        assertEquals(MoveAction.SendDpad(+1), mover.planHorizontal(null, +1, 160))
    }

    @Test
    fun verticalMovementGuardsSingleLineAndDocumentEdges() {
        val mover = CursorMover()
        val singleText = InputType.TYPE_CLASS_TEXT
        val numberType = InputType.TYPE_CLASS_NUMBER
        val multiText = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE

        // Terminals allow vertical DPAD
        assertTrue(mover.canMoveVertical(InputType.TYPE_NULL, null, -1))
        assertTrue(mover.canMoveVertical(InputType.TYPE_NULL, null, +1))
        assertFalse(mover.canMoveVertical(InputType.TYPE_NULL, null, 0))

        // Single-line fields block vertical DPAD so focus never escapes
        assertFalse(mover.canMoveVertical(singleText, TextWindow("hello", 2, 2, 0), -1))
        assertFalse(mover.canMoveVertical(singleText, TextWindow("hello", 2, 2, 0), +1))
        assertFalse(mover.canMoveVertical(numberType, TextWindow("1234", 2, 2, 0), -1))

        // Multiline field (or window containing newline) allows inside text, blocks at doc start/end
        assertTrue(mover.canMoveVertical(multiText, TextWindow("line1\nline2", 6, 6, 0), -1))
        assertTrue(mover.canMoveVertical(multiText, TextWindow("line1\nline2", 2, 2, 0), +1))
        assertTrue(mover.canMoveVertical(singleText, TextWindow("line1\nline2", 6, 6, 0), -1))

        assertFalse(mover.canMoveVertical(multiText, TextWindow("line1\nline2", 0, 0, 0), -1))
        assertFalse(mover.canMoveVertical(multiText, TextWindow("line1\nline2", 11, 11, 0), +1))

        // Mid-document window (offset > 0) at local 0 can still move up
        assertTrue(mover.canMoveVertical(multiText, TextWindow("line2", 0, 0, 50), -1))
    }
}
