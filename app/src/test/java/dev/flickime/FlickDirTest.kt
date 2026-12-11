package dev.flickime

import org.junit.Assert.assertEquals
import org.junit.Test

class FlickDirTest {
    private val t = 22f

    @Test
    fun belowTheThresholdIsTheCentre() {
        assertEquals(0, KeyboardView.flickDir(0f, 0f, t))
        assertEquals(0, KeyboardView.flickDir(15f, -15f, t)) // 21.2 px
    }

    @Test
    fun theLongerAxisDecides() {
        assertEquals(1, KeyboardView.flickDir(-30f, 10f, t))
        assertEquals(2, KeyboardView.flickDir(5f, -30f, t))
        assertEquals(3, KeyboardView.flickDir(30f, -29f, t))
        assertEquals(4, KeyboardView.flickDir(0f, 22f, t))
    }

    @Test
    fun aFlickUnderWayWhenTheNextThumbLands() {
        // 14 px up: not yet a flick, but half-way through one when the second thumb lands
        assertEquals(0, KeyboardView.flickDir(2f, -14f, t))
        assertEquals(2, KeyboardView.flickDir(2f, -14f, t * KeyboardView.ROLLOVER_FLICK_FRACTION))
        // a tap's jitter stays the centre kana
        assertEquals(0, KeyboardView.flickDir(3f, -4f, t * KeyboardView.ROLLOVER_FLICK_FRACTION))
    }
}
