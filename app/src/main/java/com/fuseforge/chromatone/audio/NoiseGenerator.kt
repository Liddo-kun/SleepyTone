package com.fuseforge.chromatone.audio

import com.fuseforge.chromatone.NoiseType
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tanh

/**
 * The generated noises, as interleaved 16-bit stereo at 48 kHz. Audio thread only.
 *
 * Every sample costs one step of a small random number generator and no allocation; the curves
 * that used to be computed per sample (tanh, sin) are read from tables.
 */
object NoiseGenerator {
    private const val PINK_ROWS = 16
    private const val PINK_SCALE = Short.MAX_VALUE / (PINK_ROWS * 8388608f)

    /** Brown noise is tanh(10 * level); beyond this level the curve is flat to within a step. */
    private const val BROWN_LIMIT = 0.6
    private const val BROWN_STEPS = 4096
    private const val BROWN_STEPS_PER_UNIT = BROWN_STEPS / (2 * BROWN_LIMIT)
    private val brownCurve = FloatArray(BROWN_STEPS + 2) { step ->
        val level = step / BROWN_STEPS_PER_UNIT - BROWN_LIMIT
        (tanh(level * 10.0) * Short.MAX_VALUE).toFloat()
    }

    /** One cycle of the 500 Hz wave that green noise is multiplied by: 96 samples at 48 kHz. */
    private val greenWave = FloatArray(Mixer.SAMPLE_RATE / 500) { step ->
        (sin(2 * PI * step / (Mixer.SAMPLE_RATE / 500)) * Short.MAX_VALUE).toFloat()
    }

    private const val UNIT_24_BIT = 1.0 / 8388608 // scales a signed 24-bit integer to [-1, 1)

    private var seed = System.nanoTime()

    // Pink noise state (decorrelated L/R)
    private val pinkRowsL = IntArray(PINK_ROWS)
    private val pinkRowsR = IntArray(PINK_ROWS)
    private var pinkSumL = 0
    private var pinkSumR = 0

    // Brown noise state (mono — duplicated L=R as tonal anchor)
    private var brownLast = 0.0

    // Green noise state (mono — duplicated L=R as tonal anchor)
    private var greenStep = 0

    // Blue noise state (decorrelated L/R)
    private var blueLastL = 0
    private var blueLastR = 0

    // Violet noise state (decorrelated L/R)
    private var violetLastL = 0
    private var violetLastR = 0
    private var violetLastBlueL = 0
    private var violetLastBlueR = 0

    fun reset() {
        seed = System.nanoTime()
        pinkRowsL.fill(0)
        pinkRowsR.fill(0)
        pinkSumL = 0
        pinkSumR = 0
        brownLast = 0.0
        greenStep = 0
        blueLastL = 0
        blueLastR = 0
        violetLastL = 0
        violetLastR = 0
        violetLastBlueL = 0
        violetLastBlueR = 0
    }

    /** Writes the next [frames] stereo frames of [type] to the start of [out]. */
    fun fill(type: NoiseType, out: ShortArray, frames: Int) = when (type) {
        NoiseType.White -> fillWhite(out, frames)
        NoiseType.Pink -> fillPink(out, frames)
        NoiseType.Brown -> fillBrown(out, frames)
        NoiseType.Green -> fillGreen(out, frames)
        NoiseType.Blue -> fillBlue(out, frames)
        NoiseType.Violet -> fillViolet(out, frames)
    }

    // The generator is SplitMix64: `seed` advances by a fixed step per frame and [scramble] turns
    // it into 64 random bits, which each noise cuts up into the numbers it needs.

    private const val SEED_STEP = -0x61c8864680b583ebL

    @Suppress("NOTHING_TO_INLINE")
    private inline fun scramble(seed: Long): Long {
        var z = seed
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    /** Half of full scale: 15 random bits per channel. */
    private fun fillWhite(out: ShortArray, frames: Int) {
        var seed = seed
        for (i in 0 until frames) {
            seed += SEED_STEP
            val bits = scramble(seed)
            out[i * 2] = (bits shr 49).toShort()
            out[i * 2 + 1] = (bits.toInt() shr 17).toShort()
        }
        this.seed = seed
    }

    /** The sum of 16 random values, one of which is replaced at random for every sample. */
    private fun fillPink(out: ShortArray, frames: Int) {
        var seed = seed
        val rowsL = pinkRowsL
        val rowsR = pinkRowsR
        var sumL = pinkSumL
        var sumR = pinkSumR
        for (i in 0 until frames) {
            seed += SEED_STEP
            val bits = scramble(seed)

            // Per channel: 4 bits pick the row, the next 24 are its new value.
            val rowL = bits.toInt() and (PINK_ROWS - 1)
            val valueL = ((bits shl 36) shr 40).toInt()
            sumL += valueL - rowsL[rowL]
            rowsL[rowL] = valueL
            out[i * 2] = (sumL * PINK_SCALE).toInt().toShort()

            val rowR = (bits ushr 32).toInt() and (PINK_ROWS - 1)
            val valueR = ((bits shl 4) shr 40).toInt()
            sumR += valueR - rowsR[rowR]
            rowsR[rowR] = valueR
            out[i * 2 + 1] = (sumR * PINK_SCALE).toInt().toShort()
        }
        this.seed = seed
        pinkSumL = sumL
        pinkSumR = sumR
    }

    /** White noise through a low-pass, then tanh(10 * level) to round off the peaks. */
    private fun fillBrown(out: ShortArray, frames: Int) {
        var seed = seed
        var last = brownLast
        val curve = brownCurve
        for (i in 0 until frames) {
            seed += SEED_STEP
            val white = (scramble(seed) shr 40).toInt() * UNIT_24_BIT
            last = last * 0.9917 + 0.0083 * white

            val position = (last.coerceIn(-BROWN_LIMIT, BROWN_LIMIT) + BROWN_LIMIT) * BROWN_STEPS_PER_UNIT
            val step = position.toInt()
            val below = curve[step]
            val sample = (below + (curve[step + 1] - below) * (position - step).toFloat()).toInt().toShort()
            out[i * 2] = sample
            out[i * 2 + 1] = sample
        }
        this.seed = seed
        brownLast = last
    }

    /** White noise multiplied by a 500 Hz sine wave. */
    private fun fillGreen(out: ShortArray, frames: Int) {
        var seed = seed
        var step = greenStep
        val wave = greenWave
        for (i in 0 until frames) {
            seed += SEED_STEP
            val white = ((scramble(seed) shr 40).toInt() * UNIT_24_BIT).toFloat()
            val sample = (white * wave[step]).toInt().toShort()
            if (++step == wave.size) step = 0
            out[i * 2] = sample
            out[i * 2 + 1] = sample
        }
        this.seed = seed
        greenStep = step
    }

    // Blue is the difference between successive white samples and violet the difference between
    // successive blue ones. Both differences are up to twice (blue) or four times (violet) too big
    // for 16 bits and wrap around when stored, which turns both back into white noise at full
    // scale: no tilt towards the treble, and twice as loud as White. Kept that way because it is
    // how these two have always sounded in this app.

    private fun fillBlue(out: ShortArray, frames: Int) {
        var seed = seed
        var lastL = blueLastL
        var lastR = blueLastR
        for (i in 0 until frames) {
            seed += SEED_STEP
            val bits = scramble(seed)

            val whiteL = (bits shr 48).toInt()
            out[i * 2] = (whiteL - lastL).toShort()
            lastL = whiteL

            val whiteR = bits.toInt() shr 16
            out[i * 2 + 1] = (whiteR - lastR).toShort()
            lastR = whiteR
        }
        this.seed = seed
        blueLastL = lastL
        blueLastR = lastR
    }

    private fun fillViolet(out: ShortArray, frames: Int) {
        var seed = seed
        var lastL = violetLastL
        var lastR = violetLastR
        var lastBlueL = violetLastBlueL
        var lastBlueR = violetLastBlueR
        for (i in 0 until frames) {
            seed += SEED_STEP
            val bits = scramble(seed)

            val whiteL = (bits shr 48).toInt()
            val blueL = whiteL - lastL
            out[i * 2] = (blueL - lastBlueL).toShort()
            lastL = whiteL
            lastBlueL = blueL

            val whiteR = bits.toInt() shr 16
            val blueR = whiteR - lastR
            out[i * 2 + 1] = (blueR - lastBlueR).toShort()
            lastR = whiteR
            lastBlueR = blueR
        }
        this.seed = seed
        violetLastL = lastL
        violetLastR = lastR
        violetLastBlueL = lastBlueL
        violetLastBlueR = lastBlueR
    }
}
