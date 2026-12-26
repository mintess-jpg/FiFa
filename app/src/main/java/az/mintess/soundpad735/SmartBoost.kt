package az.mintess.soundpad735

import kotlin.math.abs
import kotlin.math.roundToInt

// Delay one 5 ms block so both channels ramp down before the next peak.
class SmartBoost(rate: Int, private val channels: Int) {
    private val block = FloatArray((rate / 200) * channels)
    private val next = FloatArray(block.size)
    private var filled = 0
    private var pending = 0
    private var peak = 0f
    private var level = 1f
    private var ceiling = Float.MAX_VALUE
    private var first = true

    fun process(input: FloatArray, count: Int, gain: Float, output: ShortArray, end: Boolean = false): Int {
        var written = 0
        fun advance() {
            val upcoming = if (peak > 0f) (if (gain > 1f) .89f else 1f) / peak else Float.MAX_VALUE
            val target = minOf(gain, ceiling, upcoming)
            if (first) { level = target; first = false }
            val finalLevel = minOf(target, level * 1.0145f)
            for (i in 0 until pending) {
                val factor = level + (finalLevel - level) * ((i / channels + 1) * channels).toFloat() / pending
                output[written++] = (block[i] * factor * 32768f).roundToInt().coerceIn(-32768,32767).toShort()
            }
            level = finalLevel
            ceiling = upcoming
            next.copyInto(block, endIndex = filled)
            pending = filled
            filled = 0
            peak = 0f
        }
        for (i in 0 until count) {
            val x = input[i]
            next[filled++] = x
            peak = maxOf(peak, abs(x))
            if (filled == next.size) advance()
        }
        if (end) {
            if (filled > 0) advance()
            if (pending > 0) advance()
        }
        return written
    }
    val extra get() = block.size * 2
}
