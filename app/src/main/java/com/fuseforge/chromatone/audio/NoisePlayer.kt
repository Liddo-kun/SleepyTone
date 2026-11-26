package com.fuseforge.chromatone.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.util.Log
import kotlin.concurrent.thread

/**
 * Feeds an [AudioTrack] from [render] on its own thread.
 *
 * The thread owns the track: it creates it, rebuilds it if the system invalidates it, and releases
 * it on the way out, so the track is never torn down underneath a write. [onFailure] is called on
 * that thread if audio output cannot be (re)established.
 */
class NoisePlayer(
    private val render: (frameCount: Int) -> ShortArray,
    private val onFailure: (NoisePlayer) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var track: AudioTrack? = null
    private var playThread: Thread? = null
    private var framesPerWrite = 0

    fun start() {
        if (playThread != null) return
        running = true
        playThread = thread(name = "NoisePlayer") { playLoop() }
    }

    fun stop() {
        running = false
        try {
            track?.pause() // makes a blocked write() return
        } catch (_: IllegalStateException) {
        }
        playThread?.join(STOP_TIMEOUT_MS)
        playThread = null
    }

    private fun playLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not raise audio thread priority", e)
        }

        var failures = 0
        try {
            while (running) {
                val current = track ?: openTrack()
                val written = if (current != null) {
                    val pcm = render(framesPerWrite)
                    current.write(pcm, 0, pcm.size)
                } else {
                    AudioTrack.ERROR
                }
                if (written >= 0) {
                    failures = 0
                    continue
                }
                // Typically ERROR_DEAD_OBJECT after the audio server restarted. Without a rebuild
                // every later write fails at once and the "playing" app is silent.
                Log.w(TAG, "Audio output failed ($written), reopening")
                closeTrack()
                if (++failures >= MAX_FAILURES) break
                Thread.sleep(RETRY_DELAY_MS)
            }
        } catch (_: InterruptedException) {
        } finally {
            closeTrack()
            if (running) {
                running = false
                onFailure(this)
            }
        }
    }

    private fun openTrack(): AudioTrack? {
        val minBytes = AudioTrack.getMinBufferSize(
            Mixer.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return null
        // Enough buffered audio to ride out a busy device, fed in pieces small enough that a
        // volume change is heard promptly.
        val bufferFrames = maxOf(2 * minBytes / BYTES_PER_FRAME, Mixer.SAMPLE_RATE / 5)
        framesPerWrite = bufferFrames / 4

        val attributesBuilder = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        if (Build.VERSION.SDK_INT >= 32) {
            attributesBuilder.setSpatializationBehavior(
                AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER
            )
        }

        val format = AudioFormat.Builder()
            .setSampleRate(Mixer.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attributesBuilder.build())
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferFrames * BYTES_PER_FRAME)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
                .build()
                .also {
                    track = it
                    it.play()
                }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not open audio output", e)
            closeTrack()
            null
        }
    }

    private fun closeTrack() {
        val current = track ?: return
        track = null
        try {
            current.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not release audio output", e)
        }
    }

    companion object {
        private const val TAG = "NoisePlayer"
        private const val BYTES_PER_FRAME = 4 // 16-bit stereo
        private const val MAX_FAILURES = 5
        private const val RETRY_DELAY_MS = 500L
        private const val STOP_TIMEOUT_MS = 2000L
    }
}
