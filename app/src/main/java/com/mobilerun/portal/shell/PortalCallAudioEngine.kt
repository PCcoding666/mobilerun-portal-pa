package com.mobilerun.portal.shell

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware abstraction for downlink voice capture (`VOICE_DOWNLINK`) and telephony uplink
 * injection (`AudioDeviceInfo.TYPE_TELEPHONY`, type=18) inside `uid 2000`.
 */
interface CallAudioCapture {
    fun start()
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun stop()
    fun release()
}

interface CallAudioPlayback {
    val routedToTelephony: Boolean
    val outputDeviceType: Int?
    fun start()
    fun write(data: ByteArray, offset: Int, length: Int): Int
    fun flush()
    fun stop()
    fun release()
}

interface CallAudioIoFactory {
    fun createCapture(sampleRateHz: Int, frameBytes: Int): CallAudioCapture
    fun createPlayback(sampleRateHz: Int, frameBytes: Int): CallAudioPlayback
}

/**
 * Real Android `uid 2000` audio I/O implementation using [PortalShellRuntime.install]'s
 * `com.android.shell` context.
 */
class AndroidCallAudioIoFactory(
    private val shellContext: Context?,
) : CallAudioIoFactory {

    @SuppressLint("MissingPermission")
    override fun createCapture(sampleRateHz: Int, frameBytes: Int): CallAudioCapture {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(frameBytes * 4)
        val bufferSize = maxOf(minBuf, frameBytes * 8)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val builder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            shellContext?.let { ctx -> runCatching { builder.setContext(ctx) } }
        }

        val record = builder.build()
        check(record.state == AudioRecord.STATE_INITIALIZED) {
            "AudioRecord(VOICE_DOWNLINK) failed to initialize (state=${record.state})"
        }

        return object : CallAudioCapture {
            override fun start() {
                record.startRecording()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                record.read(buffer, offset, length)

            override fun stop() {
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                }
            }

            override fun release() {
                runCatching { record.release() }
            }
        }
    }

    override fun createPlayback(sampleRateHz: Int, frameBytes: Int): CallAudioPlayback {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(frameBytes * 4)
        val bufferSize = maxOf(minBuf, frameBytes * 8)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            shellContext?.let { ctx -> runCatching { builder.setContext(ctx) } }
        }

        val track = builder.build()
        check(track.state == AudioTrack.STATE_INITIALIZED) {
            "AudioTrack failed to initialize (state=${track.state})"
        }

        var routed = false
        var deviceType: Int? = null
        val audioManager = shellContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val telephonyDevice = audioManager
            ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }

        if (telephonyDevice != null) {
            routed = track.setPreferredDevice(telephonyDevice)
            deviceType = telephonyDevice.type
        }
        runCatching {
            Log.i(
                "PortalCallAudio",
                "AudioTrack created: sampleRate=$sampleRateHz, routedToTelephony=$routed, outputDeviceType=$deviceType",
            )
        }

        return object : CallAudioPlayback {
            override val routedToTelephony: Boolean = routed
            override val outputDeviceType: Int? = deviceType

            override fun start() {
                track.play()
            }

            override fun write(data: ByteArray, offset: Int, length: Int): Int =
                track.write(data, offset, length)

            override fun flush() {
                runCatching {
                    track.pause()
                    track.flush()
                    track.play()
                }
            }

            override fun stop() {
                runCatching {
                    track.pause()
                    track.flush()
                    track.stop()
                }
            }

            override fun release() {
                runCatching { track.release() }
            }
        }
    }
}

/**
 * Full-duplex 16 kHz / 16-bit LE mono PCM call audio engine running inside `uid 2000`.
 *
 * Exposes a per-session authenticated loopback TCP bridge (`127.0.0.1:<randomPort>`) so
 * Portal's app-process `/pa/call/ws` handler can exchange 20 ms (640-byte) PCM frames and
 * instant barge-in `clearPlaybackQueue()` commands without exposing a second external port.
 */
class PortalCallAudioEngine(
    shellContext: Context? = null,
    private val ioFactory: CallAudioIoFactory = AndroidCallAudioIoFactory(shellContext),
    private val maxPlaybackQueueFrames: Int = DEFAULT_MAX_PLAYBACK_QUEUE_FRAMES,
) {
    private val lock = Any()
    private val active = AtomicBoolean(false)
    private val downlinkFrames = AtomicLong(0L)
    private val uplinkFrames = AtomicLong(0L)
    private val clearedCount = AtomicLong(0L)

    private var serverSocket: ServerSocket? = null
    private var bridgeToken: String? = null
    private var capture: CallAudioCapture? = null
    private var playback: CallAudioPlayback? = null
    private val activeClientSocket = AtomicReference<Socket?>(null)
    private val activeClientOutput = AtomicReference<DataOutputStream?>(null)
    private val outputWriteLock = Any()

    private val playbackQueue = LinkedBlockingQueue<ByteArray>(maxPlaybackQueueFrames)
    private var acceptThread: Thread? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var clientReaderThread: Thread? = null

    fun start(): JSONObject = synchronized(lock) {
        if (active.get()) {
            return@synchronized buildStatusJson(includeToken = true)
        }

        val createdCapture = try {
            ioFactory.createCapture(
                sampleRateHz = CallAudioBridgeProtocol.SAMPLE_RATE_HZ,
                frameBytes = CallAudioBridgeProtocol.FRAME_BYTES,
            )
        } catch (t: Throwable) {
            return@synchronized errorJson("audio_capture_init_failed", t.message ?: t.toString())
        }

        val createdPlayback = try {
            ioFactory.createPlayback(
                sampleRateHz = CallAudioBridgeProtocol.SAMPLE_RATE_HZ,
                frameBytes = CallAudioBridgeProtocol.FRAME_BYTES,
            )
        } catch (t: Throwable) {
            runCatching { createdCapture.release() }
            return@synchronized errorJson("audio_playback_init_failed", t.message ?: t.toString())
        }

        val ss = try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        } catch (t: Throwable) {
            runCatching { createdCapture.release() }
            runCatching { createdPlayback.release() }
            return@synchronized errorJson("audio_bridge_bind_failed", t.message ?: t.toString())
        }

        val token = generateBridgeToken()
        playbackQueue.clear()
        downlinkFrames.set(0L)
        uplinkFrames.set(0L)
        clearedCount.set(0L)

        capture = createdCapture
        playback = createdPlayback
        serverSocket = ss
        bridgeToken = token
        active.set(true)

        try {
            createdCapture.start()
            createdPlayback.start()
        } catch (t: Throwable) {
            stopLocked()
            return@synchronized errorJson("audio_start_failed", t.message ?: t.toString())
        }

        acceptThread = Thread({ acceptLoop(ss, token) }, "pa-call-audio-accept").apply {
            isDaemon = true
            start()
        }
        captureThread = Thread({ captureLoop(createdCapture) }, "pa-call-audio-capture").apply {
            isDaemon = true
            start()
        }
        playbackThread = Thread({ playbackLoop(createdPlayback) }, "pa-call-audio-playback").apply {
            isDaemon = true
            start()
        }

        buildStatusJson(includeToken = true)
    }

    fun stop(): JSONObject = synchronized(lock) {
        val wasActive = active.get()
        stopLocked()
        JSONObject()
            .put("ok", true)
            .put("stopped", true)
            .put("wasActive", wasActive)
    }

    fun status(): JSONObject = synchronized(lock) {
        buildStatusJson(includeToken = false)
    }

    /**
     * Immediately drops all queued uplink PCM frames and flushes [AudioTrack] for low-latency
     * barge-in / interrupt support.
     */
    fun clearPlaybackQueue() {
        playbackQueue.clear()
        clearedCount.incrementAndGet()
        runCatching { playback?.flush() }
    }

    internal fun enqueueUplinkPcm(pcm: ByteArray) {
        if (!active.get() || pcm.isEmpty()) return
        if (!playbackQueue.offer(pcm)) {
            // Bounded queue full: drop oldest frame to bound latency rather than blocking reader.
            playbackQueue.poll()
            playbackQueue.offer(pcm)
        }
    }

    private fun stopLocked() {
        active.set(false)
        playbackQueue.clear()

        closeClientLocked()
        runCatching { serverSocket?.close() }
        serverSocket = null
        bridgeToken = null

        acceptThread?.interrupt()
        captureThread?.interrupt()
        playbackThread?.interrupt()
        clientReaderThread?.interrupt()

        runCatching { capture?.stop() }
        runCatching { capture?.release() }
        capture = null

        runCatching { playback?.stop() }
        runCatching { playback?.release() }
        playback = null

        acceptThread = null
        captureThread = null
        playbackThread = null
        clientReaderThread = null
    }

    private fun closeClientLocked() {
        activeClientOutput.set(null)
        activeClientSocket.getAndSet(null)?.let { s ->
            runCatching { s.close() }
        }
    }

    private fun acceptLoop(ss: ServerSocket, expectedToken: String) {
        while (active.get()) {
            val client = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            if (!active.get()) {
                runCatching { client.close() }
                break
            }
            handleBridgeClient(client, expectedToken)
        }
    }

    private fun handleBridgeClient(client: Socket, expectedToken: String) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            val rawIn = BufferedInputStream(client.getInputStream())
            val rawOut = BufferedOutputStream(client.getOutputStream())
            val authLine = CallAudioBridgeProtocol.readLineAscii(rawIn)
            if (authLine == null || !authLine.startsWith("AUTH ")) {
                runCatching { client.close() }
                return
            }
            val supplied = authLine.substring(5).trim()
            val authorized = supplied.isNotEmpty() && MessageDigest.isEqual(
                supplied.toByteArray(Charsets.UTF_8),
                expectedToken.toByteArray(Charsets.UTF_8),
            )
            if (!authorized) {
                runCatching { client.close() }
                return
            }

            CallAudioBridgeProtocol.writeLineAscii(rawOut, "OK")
            client.soTimeout = 0

            val dataIn = DataInputStream(rawIn)
            val dataOut = DataOutputStream(rawOut)

            // Replace any previous stale bridge client cleanly.
            activeClientSocket.getAndSet(client)?.let { prev -> runCatching { prev.close() } }
            activeClientOutput.set(dataOut)

            val reader = Thread({ readClientFrames(client, dataIn, dataOut) }, "pa-call-audio-rx").apply {
                isDaemon = true
                start()
            }
            clientReaderThread = reader
        } catch (_: Throwable) {
            runCatching { client.close() }
        }
    }

    private fun readClientFrames(client: Socket, dataIn: DataInputStream, dataOut: DataOutputStream) {
        try {
            while (active.get() && activeClientSocket.get() === client) {
                val frame = CallAudioBridgeProtocol.readFrame(dataIn) ?: break
                when (frame.type) {
                    CallAudioBridgeProtocol.FRAME_PCM -> {
                        if (frame.payload.isNotEmpty()) {
                            enqueueUplinkPcm(frame.payload)
                        }
                    }
                    CallAudioBridgeProtocol.FRAME_CLEAR -> {
                        clearPlaybackQueue()
                    }
                    CallAudioBridgeProtocol.FRAME_PING -> {
                        synchronized(outputWriteLock) {
                            if (activeClientOutput.get() === dataOut) {
                                CallAudioBridgeProtocol.writeFrame(dataOut, CallAudioBridgeProtocol.FRAME_PONG)
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Normal disconnect or shutdown
        } finally {
            if (activeClientSocket.compareAndSet(client, null)) {
                activeClientOutput.compareAndSet(dataOut, null)
            }
            runCatching { client.close() }
        }
    }

    private fun captureLoop(cap: CallAudioCapture) {
        val frameSize = CallAudioBridgeProtocol.FRAME_BYTES
        val buf = ByteArray(frameSize)
        while (active.get()) {
            val read = try {
                cap.read(buf, 0, frameSize)
            } catch (_: Throwable) {
                if (!active.get()) break
                continue
            }
            if (read <= 0) {
                if (!active.get()) break
                runCatching { Thread.sleep(5L) }
                continue
            }
            val frame = buf.copyOf(read)
            downlinkFrames.incrementAndGet()
            val out = activeClientOutput.get() ?: continue
            synchronized(outputWriteLock) {
                if (activeClientOutput.get() === out) {
                    runCatching {
                        CallAudioBridgeProtocol.writeFrame(out, CallAudioBridgeProtocol.FRAME_PCM, frame)
                    }.onFailure {
                        activeClientOutput.compareAndSet(out, null)
                        activeClientSocket.getAndSet(null)?.let { s -> runCatching { s.close() } }
                    }
                }
            }
        }
    }

    private fun playbackLoop(play: CallAudioPlayback) {
        while (active.get()) {
            val frame = try {
                playbackQueue.poll(50L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (!active.get()) break
                continue
            } ?: continue
            if (!active.get()) break
            try {
                play.write(frame, 0, frame.size)
                uplinkFrames.incrementAndGet()
            } catch (_: Throwable) {
                if (!active.get()) break
            }
        }
    }

    private fun buildStatusJson(includeToken: Boolean): JSONObject {
        val isActive = active.get()
        val ss = serverSocket
        val play = playback
        val obj = JSONObject()
            .put("ok", true)
            .put("active", isActive)
            .put("port", if (isActive && ss != null) ss.localPort else JSONObject.NULL)
            .put("sampleRate", CallAudioBridgeProtocol.SAMPLE_RATE_HZ)
            .put("channels", CallAudioBridgeProtocol.CHANNELS)
            .put("bitsPerSample", CallAudioBridgeProtocol.BITS_PER_SAMPLE)
            .put("frameMs", CallAudioBridgeProtocol.FRAME_MS)
            .put("frameBytes", CallAudioBridgeProtocol.FRAME_BYTES)
            .put("routedToTelephony", play?.routedToTelephony ?: false)
            .put("outputDeviceType", play?.outputDeviceType ?: JSONObject.NULL)
            .put("downlinkFrames", downlinkFrames.get())
            .put("uplinkFrames", uplinkFrames.get())
            .put("clearedCount", clearedCount.get())
        if (includeToken && isActive && bridgeToken != null) {
            obj.put("token", bridgeToken)
        }
        return obj
    }

    private fun errorJson(code: String, message: String): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("error", code)
            .put("message", message)

    private fun generateBridgeToken(): String =
        ByteArray(24)
            .also(SecureRandom()::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val DEFAULT_MAX_PLAYBACK_QUEUE_FRAMES = 100 // 2 seconds of 20 ms frames
    }
}
