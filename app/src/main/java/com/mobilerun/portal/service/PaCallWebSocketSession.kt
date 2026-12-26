package com.mobilerun.portal.service

import android.util.Log
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.call.CallActionResult
import com.mobilerun.portal.call.CallSnapshot
import com.mobilerun.portal.call.PortalCallController
import com.mobilerun.portal.shell.CallAudioBridgeProtocol
import com.mobilerun.portal.shell.CallAudioCommandHandler
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles a single authenticated RFC 6455 WebSocket session at `GET /pa/call/ws`.
 *
 * - Text JSON frames:
 *   - Client -> Portal: `call.place`, `call.answer`, `call.hangup`, `call.dtmf`, `audio.clear`, `ping`
 *   - Portal -> Client: `hello`, `call.state`, `error`, `pong`
 * - Binary frames:
 *   - Bidirectional raw 16 kHz / 16-bit LE mono PCM (20 ms = 640 bytes/frame), bridged
 *     internally over loopback TCP to the `uid 2000` [com.mobilerun.portal.shell.PortalCallAudioEngine].
 */
class PaCallWebSocketSession(
    private val socket: Socket,
    private val ws: Rfc6455WebSocketConnection,
    private val controller: PortalCallController,
    private val shellBridge: PaShellBridge,
    private val versionProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val onClosed: (PaCallWebSocketSession) -> Unit = {},
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val audioLock = Any()
    private var audioSocket: Socket? = null
    private var audioOutput: DataOutputStream? = null
    private var audioReaderThread: Thread? = null
    private var audioStartedBySession = false
    // Dedicated single-thread FIFO dispatcher so Call.Callback notifications delivered on
    // Android's Main Thread never trigger NetworkOnMainThreadException when writing WS frames.
    private val eventExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pa-call-ws-events").apply { isDaemon = true }
    }

    private val callStateListener: (CallSnapshot) -> Unit = { snapshot ->
        if (!closed.get()) {
            val payload = buildCallStateEvent(snapshot).toString()
            val shouldStopAudio = snapshot.state == CallSnapshot.STATE_ENDED
            runCatching {
                eventExecutor.execute {
                    if (!closed.get()) {
                        runCatching { ws.sendText(payload) }
                            .onFailure { err ->
                                runCatching { Log.w(TAG, "Failed to push call.state over WS: ${err.message}") }
                            }
                        if (shouldStopAudio) {
                            stopAudioBridge()
                        }
                    }
                }
            }
        }
    }

    fun runSession() {
        controller.registry.addListener(callStateListener)
        try {
            ws.sendText(buildHelloEvent().toString())

            // If a call is already active when the client connects, eagerly connect audio bridge.
            val active = controller.registry.activeCall()
            if (active != null && controller.isDefaultDialer()) {
                ensureAudioBridgeConnected(notifyOnError = false)
            }

            while (!closed.get()) {
                val message = ws.readMessage() ?: break
                when (message) {
                    is Rfc6455WebSocketConnection.Message.Text -> handleTextMessage(message.text)
                    is Rfc6455WebSocketConnection.Message.Binary -> handleBinaryAudio(message.bytes)
                    is Rfc6455WebSocketConnection.Message.Close -> break
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                runCatching { Log.w(TAG, "Call WebSocket session ended: ${t.message}") }
            }
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        controller.registry.removeListener(callStateListener)
        runCatching { eventExecutor.shutdownNow() }
        stopAudioBridge()
        runCatching { ws.sendClose(1000, "") }
        runCatching { socket.close() }
        runCatching { onClosed(this) }
    }

    private fun handleTextMessage(rawText: String) {
        val json = runCatching { JSONObject(rawText) }.getOrNull()
        if (json == null) {
            sendError("invalid_json", "WebSocket text frame must be valid JSON")
            return
        }
        val type = json.optString("type", "").trim()
        when (type) {
            "ping" -> {
                val pong = JSONObject().put("type", "pong")
                if (json.has("ts")) pong.put("ts", json.opt("ts"))
                ws.sendText(pong.toString())
            }
            "call.place" -> {
                val to = json.optString("to", "")
                val silent = if (json.has("silent") && !json.isNull("silent")) {
                    val raw = json.get("silent")
                    if (raw !is Boolean) {
                        sendError("invalid_params", "silent must be a boolean")
                        return
                    }
                    raw
                } else {
                    true
                }
                when (val result = controller.place(to = to, silent = silent)) {
                    is CallActionResult.Success -> {
                        ensureAudioBridgeConnected(notifyOnError = false)
                    }
                    is CallActionResult.Error -> sendError(result.code, result.message)
                }
            }
            "call.answer" -> {
                val callId = json.optString("callId", "").takeIf { it.isNotBlank() }
                val silent = if (json.has("silent") && !json.isNull("silent")) {
                    val raw = json.get("silent")
                    if (raw !is Boolean) {
                        sendError("invalid_params", "silent must be a boolean")
                        return
                    }
                    raw
                } else {
                    null
                }
                when (val result = controller.answer(callId = callId, silent = silent)) {
                    is CallActionResult.Success -> {
                        ensureAudioBridgeConnected(notifyOnError = false)
                    }
                    is CallActionResult.Error -> sendError(result.code, result.message)
                }
            }
            "call.hangup" -> {
                val callId = json.optString("callId", "").takeIf { it.isNotBlank() }
                when (val result = controller.hangup(callId = callId)) {
                    is CallActionResult.Success -> stopAudioBridge()
                    is CallActionResult.Error -> sendError(result.code, result.message)
                }
            }
            "call.dtmf" -> {
                val digits = json.optString("digits", "")
                val callId = json.optString("callId", "").takeIf { it.isNotBlank() }
                when (val result = controller.dtmf(digits = digits, callId = callId)) {
                    is CallActionResult.Success -> Unit
                    is CallActionResult.Error -> sendError(result.code, result.message)
                }
            }
            "audio.clear" -> {
                sendClearToAudioBridge()
            }
            else -> sendError("unknown_command", "Unsupported WebSocket message type: '$type'")
        }
    }

    private fun handleBinaryAudio(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        if (!controller.isDefaultDialer()) {
            sendError(
                PortalCallController.ERR_DEFAULT_DIALER_REQUIRED,
                "Default dialer role (ROLE_DIALER) is required for call audio streaming",
            )
            return
        }
        val out = ensureAudioBridgeConnected(notifyOnError = true) ?: return
        synchronized(audioLock) {
            if (audioOutput !== out) return
            runCatching {
                CallAudioBridgeProtocol.writeFrame(out, CallAudioBridgeProtocol.FRAME_PCM, pcmBytes)
            }.onFailure {
                closeAudioSocketLocked()
            }
        }
    }

    private fun ensureAudioBridgeConnected(notifyOnError: Boolean): DataOutputStream? {
        synchronized(audioLock) {
            audioOutput?.let { return it }

            val startReply = runCatching { shellBridge.callAudioStart() }.getOrNull()
            if (startReply == null || !startReply.optBoolean("ok")) {
                if (notifyOnError) {
                    val code = startReply?.optString("error", "call_audio_unavailable")
                        ?: "call_audio_unavailable"
                    val msg = startReply?.optString("message", "uid 2000 call audio engine is unavailable")
                        ?: "uid 2000 call audio engine is unavailable"
                    sendError(code, msg)
                }
                return null
            }

            val port = startReply.optInt("port", -1)
            val bridgeToken = startReply.optString("token", "")
            if (port !in 1..65535 || bridgeToken.isBlank()) {
                if (notifyOnError) {
                    sendError("call_audio_bridge_invalid", "Invalid call audio bridge parameters from shell server")
                }
                return null
            }

            return try {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", port), AUDIO_BRIDGE_CONNECT_TIMEOUT_MS)
                s.tcpNoDelay = true
                s.soTimeout = AUDIO_BRIDGE_HANDSHAKE_TIMEOUT_MS
                val rawIn = BufferedInputStream(s.getInputStream())
                val rawOut = BufferedOutputStream(s.getOutputStream())
                CallAudioBridgeProtocol.writeLineAscii(rawOut, "AUTH $bridgeToken")
                val ack = CallAudioBridgeProtocol.readLineAscii(rawIn)
                if (ack != "OK") {
                    runCatching { s.close() }
                    if (notifyOnError) {
                        sendError("call_audio_bridge_auth_failed", "Failed to authenticate with uid 2000 call audio bridge")
                    }
                    return null
                }
                s.soTimeout = 0

                val dataIn = DataInputStream(rawIn)
                val dataOut = DataOutputStream(rawOut)
                audioSocket = s
                audioOutput = dataOut
                audioStartedBySession = true

                val reader = Thread(
                    { pumpDownlinkAudio(s, dataIn) },
                    "pa-call-ws-downlink",
                ).apply {
                    isDaemon = true
                    start()
                }
                audioReaderThread = reader
                dataOut
            } catch (t: Throwable) {
                if (notifyOnError) {
                    sendError("call_audio_bridge_failed", t.message ?: t.toString())
                }
                null
            }
        }
    }

    private fun pumpDownlinkAudio(bridgeSocket: Socket, dataIn: DataInputStream) {
        try {
            while (!closed.get()) {
                val frame = CallAudioBridgeProtocol.readFrame(dataIn) ?: break
                if (frame.type == CallAudioBridgeProtocol.FRAME_PCM && frame.payload.isNotEmpty()) {
                    ws.sendBinary(frame.payload)
                }
            }
        } catch (_: Throwable) {
            // Bridge closed or WS disconnected
        } finally {
            synchronized(audioLock) {
                if (audioSocket === bridgeSocket) {
                    closeAudioSocketLocked()
                }
            }
        }
    }

    private fun sendClearToAudioBridge() {
        synchronized(audioLock) {
            val out = audioOutput ?: return
            runCatching {
                CallAudioBridgeProtocol.writeFrame(out, CallAudioBridgeProtocol.FRAME_CLEAR)
            }.onFailure {
                closeAudioSocketLocked()
            }
        }
    }

    private fun stopAudioBridge() {
        val shouldStopEngine = synchronized(audioLock) {
            closeAudioSocketLocked()
            val wasStarted = audioStartedBySession
            audioStartedBySession = false
            wasStarted
        }
        if (shouldStopEngine) {
            runCatching { shellBridge.callAudioStop() }
        }
    }

    private fun closeAudioSocketLocked() {
        audioOutput = null
        audioSocket?.let { runCatching { it.close() } }
        audioSocket = null
        audioReaderThread?.interrupt()
        audioReaderThread = null
    }

    private fun buildHelloEvent(): JSONObject {
        val ping = runCatching { shellBridge.ping() }.getOrNull()
        val running = ping != null && ping.optBoolean("ok")
        val caps = if (running) {
            ping!!.optJSONArray("capabilities") ?: JSONArray()
        } else {
            JSONArray()
        }
        val hasCallAudio = (0 until caps.length()).any { caps.optString(it) == CallAudioCommandHandler.CAPABILITY }
        val audioMeta = JSONObject()
            .put("sampleRate", CallAudioBridgeProtocol.SAMPLE_RATE_HZ)
            .put("channels", CallAudioBridgeProtocol.CHANNELS)
            .put("bitsPerSample", CallAudioBridgeProtocol.BITS_PER_SAMPLE)
            .put("frameMs", CallAudioBridgeProtocol.FRAME_MS)
            .put("frameBytes", CallAudioBridgeProtocol.FRAME_BYTES)
        return JSONObject()
            .put("type", "hello")
            .put("version", versionProvider())
            .put("capabilities", caps)
            .put("defaultDialer", controller.isDefaultDialer())
            .put("shellRunning", running)
            .put("callAudioReady", running && hasCallAudio)
            .put("shellUid", if (running) ping!!.optInt("uid", -1) else JSONObject.NULL)
            .put("audio", audioMeta)
            .put("activeCall", controller.registry.activeCall()?.toJson() ?: JSONObject.NULL)
    }

    private fun buildCallStateEvent(snapshot: CallSnapshot): JSONObject =
        JSONObject()
            .put("type", "call.state")
            .put("callId", snapshot.callId)
            .put("state", snapshot.state)
            .put("to", snapshot.to)
            .put("silent", snapshot.silent)
            .put("direction", snapshot.direction)
            .put("backgroundAudioActive", snapshot.backgroundAudioActive)

    private fun sendError(code: String, message: String) {
        val obj = JSONObject()
            .put("type", "error")
            .put("code", code)
            .put("message", message)
        runCatching { ws.sendText(obj.toString()) }
    }

    companion object {
        private const val TAG = "PaCallWebSocketSession"
        private const val AUDIO_BRIDGE_CONNECT_TIMEOUT_MS = 2_000
        private const val AUDIO_BRIDGE_HANDSHAKE_TIMEOUT_MS = 3_000
    }
}
