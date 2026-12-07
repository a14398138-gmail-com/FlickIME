package dev.flickime

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/**
 * Velocity-adaptive trackpad scaler for cursor sliding:
 * slow finger motion gives fine precision ([minGain]), while fast swipes accelerate up to [maxGain].
 */
class CursorSlider(
    private val baseStepDp: Float = 12f,
    private val minGain: Float = 0.55f,
    private val maxGain: Float = 3.2f,
    private val slowSpeedDpPerSec: Float = 65f,
    private val normalSpeedDpPerSec: Float = 180f,
    private val fastSpeedDpPerSec: Float = 750f,
    private val tauMs: Float = 40f,
) {
    private var lastDp = Float.NaN
    private var lastTimeMs = 0L
    private var emaSpeed = 0f
    private var lastDir = 0
    private var accum = 0f

    fun reset(startDp: Float = Float.NaN, timeMs: Long = 0L) {
        lastDp = startDp
        lastTimeMs = timeMs
        emaSpeed = 0f
        lastDir = 0
        accum = 0f
    }

    fun gainForSpeed(speedDpPerSec: Float): Float {
        if (speedDpPerSec <= slowSpeedDpPerSec) return minGain
        if (speedDpPerSec <= normalSpeedDpPerSec) {
            val t = (speedDpPerSec - slowSpeedDpPerSec) / (normalSpeedDpPerSec - slowSpeedDpPerSec)
            return minGain + (1f - minGain) * t
        }
        val t = ((speedDpPerSec - normalSpeedDpPerSec) / (fastSpeedDpPerSec - normalSpeedDpPerSec)).coerceIn(0f, 1f)
        return 1f + (maxGain - 1f) * t.pow(1.35f)
    }

    fun update(posDp: Float, timeMs: Long): Int {
        if (lastDp.isNaN()) {
            lastDp = posDp
            lastTimeMs = timeMs
            return 0
        }
        val dx = posDp - lastDp
        val dtMs = (timeMs - lastTimeMs).coerceAtLeast(1L)
        lastDp = posDp
        lastTimeMs = timeMs
        if (dx == 0f) return 0

        val dir = if (dx > 0f) 1 else -1
        if (lastDir != 0 && dir != lastDir) {
            emaSpeed = 0f
            accum = 0f
        }
        lastDir = dir
        if (dtMs > 120L) {
            emaSpeed = 0f
        }

        val instSpeed = (abs(dx) * 1000f / dtMs).coerceAtMost(2500f)
        val alpha = (1.0 - exp(-dtMs / tauMs.toDouble())).toFloat().coerceIn(0.08f, 1f)
        emaSpeed = if (emaSpeed == 0f) instSpeed else emaSpeed + alpha * (instSpeed - emaSpeed)

        accum += dx * gainForSpeed(emaSpeed)
        val steps = (accum / baseStepDp).toInt()
        if (steps != 0) accum -= steps * baseStepDp
        return steps
    }
}
