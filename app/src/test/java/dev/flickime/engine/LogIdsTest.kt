package dev.flickime.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogIdsTest {
    @Test
    fun commitsGetNewIdsAndACompositionSharesOne() {
        val saved = ArrayList<Long>()
        val ids = LogIds(41) { saved.add(it) }
        // a partial commit, a ⌫ run and the rest of the reading: one composition, two commit ids
        val comp = ids.composition
        val first = ids.next()
        assertEquals(comp, ids.composition)
        val second = ids.next()
        assertEquals(comp, ids.composition)
        assertTrue(comp > 41 && first > comp && second > first)
        // the counter goes on from where it was saved (it survives a restart)
        assertEquals(second, saved.last())
        ids.endComposition()
        val next = ids.composition
        assertNotEquals(comp, next)
        assertTrue(next > second)
        assertEquals(next, LogIds(saved.last()) {}.next() - 1)
    }

    @Test
    fun aTrackedCommitHasNoLogIdUntilItsLineIsWritten() {
        val c = CorrectionTracker.Commit("よみ", "読み", UserHistory.Undo(), 0)
        assertEquals(0L, c.logId)
        c.logId = 7
        assertEquals(7L, c.logId)
    }
}
