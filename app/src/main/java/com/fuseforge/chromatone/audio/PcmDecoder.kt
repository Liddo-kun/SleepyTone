package com.fuseforge.chromatone.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

object PcmDecoder {
    private const val CACHE_VERSION = 3
    private const val CACHE_PREFIX = "pcm_v"
    private const val TARGET_SAMPLE_RATE = 48000
    private const val BYTES_PER_FRAME = 4 // 16-bit stereo
    private const val CODEC_TIMEOUT_US = 10_000L

    private val decodeLock = Any()

    /**
     * Returns the file that holds a loop as interleaved little-endian 16-bit stereo PCM at 48 kHz,
     * decoding the resource into the cache first if that has not been done yet. The loops are
     * played from these files: a few long ones are more than an app may keep on its Java heap.
     */
    fun load(context: Context, key: String, rawResId: Int): File {
        val file = File(cacheDir(context), "$key.pcm")
        synchronized(decodeLock) {
            if (file.length() < BYTES_PER_FRAME) {
                removeOldCaches(context)
                decodeToFile(context, rawResId, file)
            }
        }
        return file
    }

    private fun cacheDir(context: Context) = File(context.filesDir, "$CACHE_PREFIX$CACHE_VERSION")

    private fun removeOldCaches(context: Context) {
        val current = cacheDir(context).name
        context.filesDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(CACHE_PREFIX) && it.name != current }
            ?.forEach { it.deleteRecursively() }
    }

    /**
     * Decodes straight to disk. The data goes to a temporary file that is renamed into place at
     * the end, so a process killed mid-decode cannot leave a cut-off loop behind as the cache.
     */
    private fun decodeToFile(context: Context, rawResId: Int, target: File) {
        val dir = target.parentFile ?: throw IOException("No cache directory for $target")
        dir.mkdirs()
        val temp = File(dir, "${target.name}.tmp")

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            context.resources.openRawResourceFd(rawResId).use { afd ->
                extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: throw IOException("No audio track in resource $rawResId")
            extractor.selectTrack(track)

            val inputFormat = extractor.getTrackFormat(track)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("No MIME type in resource $rawResId")
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)

            val decoder = MediaCodec.createDecoderByType(mime).also { codec = it }
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            FileOutputStream(temp).use { stream ->
                val out = stream.channel
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val inputIndex = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputIndex)
                                ?: throw IOException("Decoder returned no input buffer")
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outputIndex = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                    if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outputFormat = decoder.outputFormat
                        channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    } else if (outputIndex >= 0) {
                        if (info.size > 0) {
                            val outputBuffer = decoder.getOutputBuffer(outputIndex)
                                ?: throw IOException("Decoder returned no output buffer")
                            outputBuffer.position(info.offset)
                            outputBuffer.limit(info.offset + info.size)
                            writeStereo(out, outputBuffer, channels)
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (sampleRate != TARGET_SAMPLE_RATE) resampleFile(temp, sampleRate)
            if (!temp.renameTo(target)) throw IOException("Could not move $temp to $target")
        } finally {
            try {
                codec?.stop()
            } catch (_: IllegalStateException) {
            }
            codec?.release()
            extractor.release()
            temp.delete()
        }
    }

    /** Writes decoder output (native-endian 16-bit PCM) as stereo, doubling mono up. */
    private fun writeStereo(out: FileChannel, pcm: ByteBuffer, channels: Int) {
        if (channels == 2) {
            while (pcm.hasRemaining()) out.write(pcm)
            return
        }
        val samples = pcm.order(ByteOrder.nativeOrder()).asShortBuffer()
        val frames = samples.remaining() / channels
        val stereo = ByteBuffer.allocate(frames * BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            val left = samples.get(frame * channels)
            val right = if (channels > 1) samples.get(frame * channels + 1) else left
            stereo.putShort(left)
            stereo.putShort(right)
        }
        stereo.flip()
        while (stereo.hasRemaining()) out.write(stereo)
    }

    private fun resampleFile(file: File, fromRate: Int) {
        val bytes = file.readBytes()
        val input = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(input)
        val output = resample(input, fromRate, TARGET_SAMPLE_RATE)
        val outBytes = ByteBuffer.allocate(output.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        outBytes.asShortBuffer().put(output)
        file.writeBytes(outBytes.array())
    }

    private fun resample(input: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val inputFrames = input.size / 2
        val outputFrames = (inputFrames / ratio).toInt()
        val output = ShortArray(outputFrames * 2)
        for (i in 0 until outputFrames) {
            val srcPos = i * ratio
            val srcFrame = srcPos.toInt()
            val frac = srcPos - srcFrame
            val nextFrame = if (srcFrame + 1 < inputFrames) srcFrame + 1 else srcFrame
            val s0L = input[srcFrame * 2].toInt()
            val s0R = input[srcFrame * 2 + 1].toInt()
            val s1L = input[nextFrame * 2].toInt()
            val s1R = input[nextFrame * 2 + 1].toInt()
            output[i * 2]     = (s0L + (s1L - s0L) * frac).toInt().toShort()
            output[i * 2 + 1] = (s0R + (s1R - s0R) * frac).toInt().toShort()
        }
        return output
    }
}
