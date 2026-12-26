package com.shilapi.xcertplay.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusBandwidth
import io.github.jaredmdobson.concentus.OpusEncoder as SoftwareOpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import java.io.Closeable

/**
 * Encodes 20 ms chunks of 48 kHz mono PCM into raw Opus access units for the CarPlay
 * microphone uplink. Uses platform MediaCodec when available and falls back to the
 * pure-Java Concentus software encoder on Android 9 head units.
 */
internal class OpusEncoder(bitrate: Int, private val sampleRate: Int = 48_000) : Closeable {
    private val frameSamples = sampleRate / 50 // 20 ms
    private val codec: MediaCodec? = try {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            sampleRate,
            CHANNELS,
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).also {
            it.configure(
                format,
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            it.start()
            Log.i(TAG, "Opus microphone encoder started (MediaCodec) bitrate=$bitrate")
        }
    } catch (error: Exception) {
        Log.w(TAG, "MediaCodec Opus unavailable; trying Concentus software encoder", error)
        null
    }
    private val softEncoder: SoftwareOpusEncoder? = if (codec == null) {
        try {
            SoftwareOpusEncoder(sampleRate, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                setBitrate(32_000)
                // MT2712 A35 cores cannot sustain complexity 5 in pure Java within the 20 ms budget.
                complexity = 1
                signalType = OpusSignal.OPUS_SIGNAL_VOICE
                useVBR = false
            }.also {
                Log.i(TAG, "Opus microphone encoder started (Concentus software) rate=$sampleRate bitrate=32000")
            }
        } catch (error: Exception) {
            Log.w(TAG, "Concentus software Opus encoder failed to start", error)
            null
        }
    } else {
        null
    }
    private val softPcm = ShortArray(frameSamples)
    private val softOut = ByteArray(1_276)
    private val bufferInfo = MediaCodec.BufferInfo()
    private var presentationTimeUs = 0L
    private var closed = false
    private var outputPackets = 0

    val available: Boolean get() = (codec != null || softEncoder != null) && !closed

    /**
     * Queues one 20 ms PCM frame and returns all Opus access units made available by the codec.
     */
    fun encode(pcm: ByteArray): List<ByteArray> {
        if (closed) return emptyList()
        val sw = softEncoder
        if (sw != null) {
            return encodeSoftware(sw, pcm)
        }
        val codec = codec ?: return emptyList()
        val inputIndex = try {
            codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        } catch (error: Exception) {
            Log.w(TAG, "Opus microphone input dequeue failed", error)
            return emptyList()
        }
        if (inputIndex >= 0) {
            val input = codec.getInputBuffer(inputIndex)
            if (input == null || pcm.size > input.remaining()) {
                codec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0)
            } else {
                input.clear()
                input.put(pcm)
                codec.queueInputBuffer(
                    inputIndex,
                    0,
                    pcm.size,
                    presentationTimeUs,
                    0,
                )
                presentationTimeUs += INPUT_DURATION_US
            }
        }
        return drain()
    }

    private fun drain(): List<ByteArray> {
        val codec = codec ?: return emptyList()
        val output = ArrayList<ByteArray>()
        while (!closed) {
            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, 0)
            } catch (error: Exception) {
                Log.w(TAG, "Opus microphone output dequeue failed", error)
                return output
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return output
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                index >= 0 -> {
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        codec.releaseOutputBuffer(index, false)
                        continue
                    }
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && bufferInfo.size > 0) {
                        val bytes = ByteArray(bufferInfo.size)
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        buffer.get(bytes)
                        output.add(bytes)
                        outputPackets++
                        if (outputPackets <= FIRST_PACKET_LOG_COUNT) {
                            Log.i(
                                TAG,
                                "Opus microphone packet=$outputPackets bytes=${bytes.size} " +
                                    "head=${bytes.copyOf(minOf(bytes.size, 16)).toHexString()}",
                            )
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
        return output
    }

    override fun close() {
        if (closed) return
        closed = true
        val codec = codec ?: return
        try {
            codec.stop()
        } catch (_: Exception) {
            // Best effort.
        }
        try {
            codec.release()
        } catch (_: Exception) {
            // Best effort.
        }
    }

    private fun encodeSoftware(sw: SoftwareOpusEncoder, pcm: ByteArray): List<ByteArray> {
        val sampleCount = minOf(frameSamples, pcm.size / 2)
        if (sampleCount < frameSamples) return emptyList()
        for (i in 0 until frameSamples) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt() and 0xFF
            softPcm[i] = ((hi shl 8) or lo).toShort()
        }
        return try {
            val encodedLen = sw.encode(softPcm, 0, frameSamples, softOut, 0, softOut.size)
            if (encodedLen <= 0) return emptyList()
            val packet = softOut.copyOf(encodedLen)
            outputPackets++
            if (outputPackets <= FIRST_PACKET_LOG_COUNT) {
                Log.i(
                    TAG,
                    "Opus software packet=$outputPackets bytes=${packet.size} " +
                        "head=${packet.copyOf(minOf(packet.size, 16)).toHexString()}",
                )
            }
            listOf(packet)
        } catch (error: Exception) {
            Log.w(TAG, "Concentus software Opus encode failed", error)
            emptyList()
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val CHANNELS = 1
        const val INPUT_TIMEOUT_US = 10_000L
        const val INPUT_DURATION_US = 20_000L
        const val MAX_INPUT_BYTES = 4_096
        const val FIRST_PACKET_LOG_COUNT = 3
    }
}
