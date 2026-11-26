package com.fuseforge.chromatone.audio

import android.content.Context
import android.util.Log
import com.fuseforge.chromatone.AmbientSound
import com.fuseforge.chromatone.GeneratedNoise
import com.fuseforge.chromatone.SoundSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Mixes the selected sounds into interleaved 16-bit stereo at 48 kHz.
 *
 * [sync], [release] and [close] are called from the main thread, loops are decoded in the
 * background, and [render] runs on the audio thread. The audio thread is only ever handed
 * immutable snapshots; a loop's play position lives in its [PcmLoop] and nothing else touches it.
 * A loop the mix no longer uses is closed straight away, and reads as silence from then on.
 */
class Mixer(context: Context, private val mix: () -> Map<SoundSource, Float>) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lock = Any()

    @Volatile
    private var loops: Map<String, PcmLoop> = emptyMap()
    private var wanted: Set<String> = emptySet()
    private val loading = mutableSetOf<String>()

    // Audio-thread state.
    private var mixBuffer = FloatArray(0)
    private var sourceBuffer = ShortArray(0)
    private var output = ShortArray(0)
    private val highPassL = Biquad.highPass(40.0, SAMPLE_RATE.toDouble())
    private val highPassR = Biquad.highPass(40.0, SAMPLE_RATE.toDouble())

    /** Loads the loops [mix] needs and lets go of the ones it no longer uses. */
    fun sync(mix: Map<SoundSource, Float>) {
        val sounds = mix.keys.filterIsInstance<AmbientSound>()
        val keys = sounds.mapTo(mutableSetOf()) { it.key }
        synchronized(lock) {
            wanted = keys
            val dropped = loops.filterKeys { it !in keys }
            if (dropped.isNotEmpty()) {
                loops = loops - dropped.keys
                dropped.values.forEach { it.close() }
            }
            for (sound in sounds) {
                if (sound.key in loops || !loading.add(sound.key)) continue
                scope.launch { load(sound) }
            }
        }
    }

    private fun load(sound: AmbientSound) {
        val loop = try {
            PcmLoop.open(PcmDecoder.load(appContext, sound.key, sound.rawResId))
        } catch (t: Throwable) {
            Log.e(TAG, "Could not load ${sound.key}", t)
            null
        }
        synchronized(lock) {
            loading.remove(sound.key)
            if (loop != null && sound.key in wanted) loops = loops + (sound.key to loop) else loop?.close()
        }
    }

    /** Clears filter and generator state. Only call while nothing is rendering. */
    fun reset() {
        NoiseGenerator.reset()
        highPassL.reset()
        highPassR.reset()
    }

    /** Drops every loaded loop. */
    fun release() {
        synchronized(lock) {
            wanted = emptySet()
            val dropped = loops
            loops = emptyMap()
            dropped.values.forEach { it.close() }
        }
    }

    fun close() {
        release()
        scope.cancel()
    }

    /** Returns [frameCount] stereo frames in a buffer that is reused by the next call. */
    fun render(frameCount: Int): ShortArray {
        val sampleCount = frameCount * 2
        if (output.size != sampleCount) {
            mixBuffer = FloatArray(sampleCount)
            sourceBuffer = ShortArray(sampleCount)
            output = ShortArray(sampleCount)
        }
        val mixed = mixBuffer
        val samples = sourceBuffer
        mixed.fill(0f)

        val loops = loops
        for ((source, volume) in mix()) {
            if (volume <= 0f) continue
            when (source) {
                is GeneratedNoise -> NoiseGenerator.fill(source.noiseType, samples, frameCount)
                is AmbientSound -> (loops[source.key] ?: continue).read(samples, sampleCount) // else still decoding
            }
            val gain = volume * volume * MASTER_GAIN
            for (i in 0 until sampleCount) {
                mixed[i] += samples[i] * gain
            }
        }

        highPassL.processInterleaved(mixed, 0, 2)
        highPassR.processInterleaved(mixed, 1, 2)

        val out = output
        for (i in 0 until sampleCount) {
            out[i] = mixed[i].coerceIn(MIN_SAMPLE, MAX_SAMPLE).toInt().toShort()
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE = 48000
        private const val TAG = "Mixer"
        private const val MASTER_GAIN = 0.8f
        private const val MIN_SAMPLE = Short.MIN_VALUE.toFloat()
        private const val MAX_SAMPLE = Short.MAX_VALUE.toFloat()
    }
}

/**
 * A loop of interleaved 16-bit stereo samples in a file, and the position playback has reached in
 * it. The loop is read from the file as it plays, so the app holds none of it in memory; whatever
 * the system keeps cached of the file is the system's to drop.
 */
internal class PcmLoop private constructor(private val channel: FileChannel, private val length: Long) {
    private var position = 0L
    private var bytes: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var samples = bytes.asShortBuffer()
    private var closed = false

    /**
     * Copies the next [count] samples into [dst], wrapping around at the end of the loop. A loop
     * that has been closed, or can no longer be read, gives silence.
     */
    @Synchronized
    fun read(dst: ShortArray, count: Int) {
        if (closed || !readBytes(count * 2)) {
            dst.fill(0, 0, count)
            return
        }
        samples.position(0)
        samples.get(dst, 0, count)
    }

    private fun readBytes(byteCount: Int): Boolean {
        if (bytes.capacity() < byteCount) {
            bytes = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.LITTLE_ENDIAN)
            samples = bytes.asShortBuffer()
        }
        bytes.clear()
        try {
            while (bytes.position() < byteCount) {
                val untilLoopEnd = bytes.position() + (length - position)
                bytes.limit(minOf(byteCount.toLong(), untilLoopEnd).toInt())
                val read = channel.read(bytes, position)
                if (read <= 0) throw IOException("Loop file ends at $position, expected $length bytes")
                position += read
                if (position >= length) position = 0
            }
            return true
        } catch (e: IOException) {
            Log.e(TAG, "Could not read a loop", e)
            close()
            return false
        }
    }

    /** Safe to call while the audio thread is reading: it waits for that read to finish. */
    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        try {
            channel.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val TAG = "PcmLoop"
        private const val BYTES_PER_FRAME = 4 // 16-bit stereo

        /** Returns null if [file] holds less than one stereo frame. */
        fun open(file: File): PcmLoop? {
            val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
            val length = channel.size() / BYTES_PER_FRAME * BYTES_PER_FRAME
            if (length > 0) return PcmLoop(channel, length)
            channel.close()
            return null
        }
    }
}
