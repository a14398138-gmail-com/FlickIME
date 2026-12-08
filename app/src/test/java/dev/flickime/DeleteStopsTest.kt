package dev.flickime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteStopsTest {
    @Test fun aHeldBackspacePausesInFrontOfPunctuation() {
        // 今日は晴れ。明日| : deleting 日 leaves 明 ... deleting 明 makes 。 the next to go → pause
        assertFalse(DeleteStops.pausesAfter("今日は晴れ。明日"))
        assertTrue(DeleteStops.pausesAfter("今日は晴れ。明"))
        // the 。 itself goes without a pause, and so do stops right after each other
        assertFalse(DeleteStops.pausesAfter("今日は晴れ。"))
        assertFalse(DeleteStops.pausesAfter("え！？"))
        assertTrue(DeleteStops.pausesAfter("「だ"))
        assertTrue(DeleteStops.pausesAfter("一行目\n二"))
        // an emoji (two chars) in front of a stop
        assertTrue(DeleteStops.pausesAfter("よし。😀"))
        assertFalse(DeleteStops.pausesAfter("あ"))
        assertFalse(DeleteStops.pausesAfter(""))
    }

    @Test fun deleteToTheStopTakesTheLastClause() {
        assertEquals(2, DeleteStops.backToStop("今日は晴れ。明日"))
        // right after a 。: that sentence and its 。, back to the previous stop
        assertEquals(6, DeleteStops.backToStop("昨日。今日は晴れ。"))
        assertEquals(3, DeleteStops.backToStop("あいう"))
        assertEquals(0, DeleteStops.backToStop(""))
        assertEquals(2, DeleteStops.backToStop("一行目\n二行"))
    }

    @Test fun jumpForwardGoesPastTheNextStop() {
        assertEquals(4, DeleteStops.forwardToStop("明日は。雨"))
        assertEquals(4, DeleteStops.forwardToStop("えっ！？ほんと"))
        assertEquals(4, DeleteStops.forwardToStop("一行目\n二行目"))
        assertEquals(1, DeleteStops.forwardToStop("\n\n次"))
        assertEquals(3, DeleteStops.forwardToStop("おわり"))
    }
}
