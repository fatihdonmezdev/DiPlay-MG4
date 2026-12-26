package com.shilapi.xcertplay.media

import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import com.shilapi.xcertplay.airplay.toHexString
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Captures one PCM microphone stream and sends it back to the phone as sealed CarPlay RTP.
 *
 * The recorder runs only while the matching audio stream is active, so callers start this after
 * the first downlink audio packet and close it on stream teardown.
 */
internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val preferredInput: AudioDeviceInfo? = null,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val firstPacketLogged = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var opusEncoder: OpusEncoder? = null
    private var thread: Thread? = null
    private var senderThread: Thread? = null

    /**
     * Captured (already upsampled) frames waiting for encode + send. Capture and encode run on
     * separate threads so a slow software Opus encode never stalls AudioRecord.read(); a stalled
     * reader makes the HAL overrun and silently drop ~30% of the voice on MG4.
     */
    private val frameQueue = ArrayBlockingQueue<ByteArray>(FRAME_QUEUE_CAPACITY)
    private val droppedFrames = AtomicInteger(0)

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val channelMask = if (config.channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        val captureRate = if (config.sampleRate == 48_000 && config.channels == 1) 16_000 else config.sampleRate
        val minBuffer = AudioRecord.getMinBufferSize(
            captureRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "microphone unavailable rate=$captureRate channels=${config.channels}")
            running.set(false)
            return false
        }

        val sources = when (config.audioType) {
            "telephony" -> listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
            "speechrecognition" -> listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
            else -> listOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )
        }
        val nextEncoder = if (config.codec == AudioCodecKind.OPUS) {
            OpusEncoder(config.bitrate ?: 48_000, config.sampleRate).takeIf { it.available }
        } else {
            null
        }
        if (config.codec == AudioCodecKind.OPUS && nextEncoder == null) {
            Log.w(TAG, "microphone Opus encoder is unavailable")
            running.set(false)
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, config.frameBytes * 4)
        var nextRecorder: AudioRecord? = null
        for (source in sources) {
            val candidate = try {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AndroidAudioFormat.Builder()
                            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(captureRate)
                            .setChannelMask(channelMask)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .build()
            } catch (error: Exception) {
                Log.w(TAG, "microphone recorder creation failed source=$source", error)
                null
            }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "microphone initialized source=$source type=${config.audioType}")
                nextRecorder = candidate
                break
            } else {
                Log.w(TAG, "microphone recorder failed to initialize source=$source")
                candidate?.release()
            }
        }
        if (nextRecorder == null) {
            nextEncoder?.close()
            running.set(false)
            return false
        }

        // Do not call setPreferredDevice on MG4: default VOICE_RECOGNITION routing matches
        // FatihsMG4's clean 16 kHz capture path.
        val nextSocket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            }
        } catch (error: Exception) {
            Log.e(TAG, "microphone socket creation failed", error)
            nextRecorder.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        recorder = nextRecorder
        socket = nextSocket
        opusEncoder = nextEncoder
        return try {
            nextRecorder.startRecording()
            frameQueue.clear()
            senderThread = Thread({ sendLoop(nextSocket) }, "carplay-mic-send").apply {
                isDaemon = true
                start()
            }
            thread = Thread({ capture(nextRecorder, captureRate) }, "carplay-mic").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
                start()
            }
            Log.i(
                TAG,
                "microphone uplink started type=${config.audioType} " +
                    "rate=${config.sampleRate} channels=${config.channels} " +
                    "frameMs=${config.frameMillis} port=${config.port}",
            )
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed", error)
            release()
            false
        }
    }

    private fun capture(recorder: AudioRecord, captureRate: Int) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val upsample = captureRate == 16_000 && config.sampleRate == 48_000 && config.channels == 1
        val capFrameBytes = if (upsample) config.frameBytes / 3 else config.frameBytes
        val frame = ByteArray(capFrameBytes)
        val readBuffer = ByteArray(maxOf(frame.size, MIN_READ_BYTES))
        var filled = 0
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var capturedBytes = 0L
        var lastStatsAt = startedAt
        var prevSample = 0
        try {
            while (running.get()) {
                val count = recorder.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                if (count < 0) {
                    if (running.get()) Log.e(TAG, "microphone read failed code=$count")
                    return
                }
                if (count == 0) {
                    continue
                }
                capturedBytes += count
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastStatsAt >= STATS_INTERVAL_MS) {
                    lastStatsAt = now
                    val elapsed = (now - startedAt).coerceAtLeast(1)
                    val capturedMs = capturedBytes * 1000 / (captureRate.toLong() * config.channels * 2)
                    Log.i(
                        TAG,
                        "microphone capture stats elapsedMs=$elapsed capturedMs=$capturedMs " +
                            "ratio=${capturedMs * 100 / elapsed}% queued=${frameQueue.size} " +
                            "dropped=${droppedFrames.get()}",
                    )
                }
                var offset = 0
                while (offset < count && running.get()) {
                    val copied = minOf(frame.size - filled, count - offset)
                    readBuffer.copyInto(frame, filled, offset, offset + copied)
                    filled += copied
                    offset += copied
                    if (filled == frame.size) {
                        val outFrame = if (upsample) ByteArray(config.frameBytes) else frame.copyOf()
                        if (upsample) {
                            val inSamples = frame.size / 2
                            var outIdx = 0
                            for (i in 0 until inSamples) {
                                val lo = frame[i * 2].toInt() and 0xFF
                                val hi = frame[i * 2 + 1].toInt() and 0xFF
                                val cur = ((hi shl 8) or lo).toShort().toInt()
                                val s0 = prevSample + (cur - prevSample) / 3
                                val s1 = prevSample + ((cur - prevSample) * 2) / 3
                                val s2 = cur
                                outFrame[outIdx++] = (s0 and 0xFF).toByte()
                                outFrame[outIdx++] = ((s0 shr 8) and 0xFF).toByte()
                                outFrame[outIdx++] = (s1 and 0xFF).toByte()
                                outFrame[outIdx++] = ((s1 shr 8) and 0xFF).toByte()
                                outFrame[outIdx++] = (s2 and 0xFF).toByte()
                                outFrame[outIdx++] = ((s2 shr 8) and 0xFF).toByte()
                                prevSample = cur
                            }
                        }
                        enqueueFrame(outFrame)
                        filled = 0
                    }
                }
            }
        } catch (error: Exception) {
            if (running.get()) Log.e(TAG, "microphone capture failed", error)
        } finally {
            running.set(false)
            release()
        }
    }

    private fun enqueueFrame(frame: ByteArray) {
        while (!frameQueue.offer(frame)) {
            // Encoder is behind: drop the oldest frame so latency stays bounded.
            if (frameQueue.poll() != null) droppedFrames.incrementAndGet()
        }
    }

    private fun sendLoop(socket: DatagramSocket) {
        val counters = MicrophoneCounters()
        var encodedFrames = 0
        var encodeNanosTotal = 0L
        var encodeNanosMax = 0L
        try {
            while (running.get()) {
                val frame = frameQueue.poll(SENDER_POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                val started = System.nanoTime()
                sendFrame(socket, counters, frame)
                val spent = System.nanoTime() - started
                encodeNanosTotal += spent
                if (spent > encodeNanosMax) encodeNanosMax = spent
                encodedFrames++
                if (encodedFrames % STATS_FRAMES == 0) {
                    Log.i(
                        TAG,
                        "microphone encode stats frames=$encodedFrames " +
                            "avgMs=${encodeNanosTotal / encodedFrames / 1_000_000.0} " +
                            "maxMs=${encodeNanosMax / 1_000_000.0} frameMs=${config.frameMillis} " +
                            "dropped=${droppedFrames.get()}",
                    )
                    encodeNanosMax = 0L
                }
            }
        } catch (error: Exception) {
            if (running.get()) Log.e(TAG, "microphone send failed", error)
        } finally {
            running.set(false)
        }
    }

    private fun sendFrame(socket: DatagramSocket, counters: MicrophoneCounters, frame: ByteArray) {
        val bodies = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoder?.encode(frame).orEmpty()
        } else {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        }
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.samplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramSocket,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        )
        try {
            socket.send(DatagramPacket(packet, packet.size, config.host, config.port))
            if (firstPacketLogged.compareAndSet(false, true)) {
                Log.i(
                    TAG,
                    "microphone first packet bytes=${packet.size} body=${body.size} " +
                        "head=${packet.copyOf(minOf(packet.size, 16)).toHexString()} " +
                        "port=${config.port}",
                )
            }
        } catch (error: Exception) {
            if (running.get()) throw error
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        try {
            socket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        listOfNotNull(thread, senderThread).forEach { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        frameQueue.clear()
        release()
    }

    @Synchronized
    private fun release() {
        running.set(false)
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentEncoder = opusEncoder
        opusEncoder = null
        currentEncoder?.close()
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MIN_READ_BYTES = 2_048
        const val CLOSE_JOIN_MILLIS = 500L
        const val FRAME_QUEUE_CAPACITY = 25 // 500 ms of 20 ms frames
        const val SENDER_POLL_MS = 100L
        const val STATS_INTERVAL_MS = 2_000L
        const val STATS_FRAMES = 100
    }
}
