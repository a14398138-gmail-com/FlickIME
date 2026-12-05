package dev.flickime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassParamsTest {
    @Test
    fun defaultsAreAll100() {
        val p = GlassParams()
        assertEquals(100, p.body)
        assertEquals(100, p.sheen)
        assertEquals(100, p.rim)
        assertEquals(100, p.radius)
        assertEquals(100, p.shadow)
        assertEquals(100, p.color)
        assertEquals(100, p.veil)
        assertEquals(100, p.blur)
    }

    @Test
    fun fieldsCoverAllKeysAndRoundTripWithoutSideEffects() {
        val keys = GlassParams.fields.map { it.first }
        assertEquals(8, keys.distinct().size)
        assertTrue(keys.contains("blur"))
        assertTrue(keys.contains("veil"))

        for (target in keys) {
            val updated = GlassParams().with(target, 145)
            assertEquals(145, updated.get(target))
            for (other in keys) {
                if (other != target) {
                    assertEquals("changing $target mutated $other", 100, updated.get(other))
                }
            }
        }
    }

    @Test
    fun toneOverridesNightForDarkGlass() {
        assertTrue(Theme(glass = true, night = false, dp = 3f, tone = 1).darkGlass)
        assertFalse(Theme(glass = true, night = true, dp = 3f, tone = 2).darkGlass)
        assertTrue(Theme(glass = true, night = true, dp = 3f, tone = 0).darkGlass)
        assertFalse(Theme(glass = true, night = false, dp = 3f, tone = 0).darkGlass)
    }
}
