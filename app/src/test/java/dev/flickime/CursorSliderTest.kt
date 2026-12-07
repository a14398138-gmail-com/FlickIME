package dev.flickime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorSliderTest {
    private fun sweep(distanceDp: Float, totalMs: Long, events: Int): Int {
        val slider = CursorSlider(baseStepDp = 12f)
        slider.reset(0f, 0L)
        var total = 0
        for (i in 1..events) {
            val pos = distanceDp * i / events
            val t = totalMs * i / events
            total += slider.update(pos, t)
        }
        return total
    }

    @Test
    fun slowMovementUsesReducedGain() {
        val steps = sweep(60f, totalMs = 2000L, events = 40)
        assertTrue("slow sweep expected <= 3 steps, got $steps", steps in 2..3)
    }

    @Test
    fun normalSpeedMatchesBaseStep() {
        val steps = sweep(60f, totalMs = 320L, events = 16)
        assertEquals(5, steps)
    }

    @Test
    fun fastSwipeAccelerates() {
        val slow = sweep(60f, totalMs = 2000L, events = 40)
        val fast = sweep(60f, totalMs = 80L, events = 10)
        assertTrue("fast sweep should accelerate >= 10 steps (got $fast, slow=$slow)", fast >= 10)
    }

    @Test
    fun directionReversalClearsMomentum() {
        val slider = CursorSlider(baseStepDp = 12f)
        slider.reset(0f, 0L)
        var t = 0L
        var pos = 0f
        repeat(8) {
            t += 8L
            pos += 8f
            slider.update(pos, t)
        }
        // Slowly drag 30dp back left over 1000ms (~30 dp/s) -> should be 1 step (0.55 * 30 / 12 = 1.375)
        var leftSteps = 0
        repeat(20) {
            t += 50L
            pos -= 1.5f
            leftSteps += slider.update(pos, t)
        }
        assertEquals(-1, leftSteps)
    }

    @Test
    fun pauseResetsSpeed() {
        val slider = CursorSlider(baseStepDp = 12f)
        slider.reset(0f, 0L)
        slider.update(40f, 40L) // fast burst (1000 dp/s)
        // 200ms pause followed by slow 30dp drift (30 dp/s)
        var t = 240L
        var pos = 40f
        var steps = 0
        repeat(20) {
            t += 50L
            pos += 1.5f
            steps += slider.update(pos, t)
        }
        assertTrue("expected slow drift <= 2 steps after pause, got $steps", steps <= 2)
    }
}
