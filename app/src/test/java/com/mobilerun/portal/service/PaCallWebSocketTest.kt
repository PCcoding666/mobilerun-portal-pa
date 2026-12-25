package com.mobilerun.portal.service

import android.os.SystemClock
import android.util.Log
import com.mobilerun.portal.api.ApiHandler
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.call.CallPlatformBridge
import com.mobilerun.portal.call.CallSnapshot
import com.mobilerun.portal.call.ManagedCallHandle
import com.mobilerun.portal.call.PlaceCallOutcome
import com.mobilerun.portal.call.PortalCallController
import com.mobilerun.portal.call.PortalCallRegistry
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.shell.CallAudioCapture
import com.mobilerun.portal.shell.CallAudioCommandHandler
import com.mobilerun.portal.shell.CallAudioIoFactory
import com.mobilerun.portal.shell.CallAudioPlayback
import com.mobilerun.portal.shell.PortalCallAudioEngine
import com.mobilerun.portal.shell.PortalShellClient
import com.mobilerun.portal.shell.PortalShellLauncher
import com.mobilerun.portal.shell.PortalShellServer
import com.mobilerun.portal.shell.ShellCommandRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PaCallWebSocketTest {

    private val authToken = "portal-ws-secret-token-pa5"

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1000L
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private class FakeCapture : CallAudioCapture {
        val frames = LinkedBlockingQueue<ByteArray>()
        override fun start() {}
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val f = frames.poll(25L, TimeUnit.MILLISECONDS) ?: return 0
            val n = minOf(f.size, length)
            System.arraycopy(f, 0, buffer, offset, n)
            return n
        }
        override fun stop() {}
        override fun release() {}
    }

    private class FakePlayback : CallAudioPlayback {
        override val routedToTelephony: Boolean = true
        override val outputDeviceType: Int = 18
        val written = CopyOnWriteArrayList<ByteArray>()
        val writeLatch = CountDownLatch(1)
        val flushLatch = CountDownLatch(1)
        val flushCount = AtomicInteger(0)
        override fun start() {}
        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            written.add(data.copyOfRange(offset, offset + length))
            writeLatch.countDown()
            return length
        }
        override fun flush() {
            flushCount.incrementAndGet()
            flushLatch.countDown()
        }
        override fun stop() {}
        override fun release() {}
    }

    private class StubCallHandle(
        override val number: String,
        override var state: String = CallSnapshot.STATE_DIALING,
    ) : ManagedCallHandle {
        override val direction: String = CallSnapshot.DIRECTION_OUTGOING
        val dtmf = StringBuilder()
        override fun answer() { state = CallSnapshot.STATE_ACTIVE }
        override fun reject(reason: String?) { state = CallSnapshot.STATE_ENDED }
        override fun disconnect() { state = CallSnapshot.STATE_ENDED }
        override fun hold() { state = CallSnapshot.STATE_HOLDING }
        override fun unhold() { state = CallSnapshot.STATE_ACTIVE }
        override fun playDtmfTone(digit: Char) { dtmf.append(digit) }
        override fun stopDtmfTone() {}
        override fun enterBackgroundAudioProcessing(): Boolean = true
        override fun exitBackgroundAudioProcessing(shouldRing: Boolean): Boolean = true
    }

    private class ShellClientBridge(private val client: PortalShellClient) : PaShellBridge {
        override fun isPaired(): Boolean = true
        override fun ping(): JSONObject? = client.ping()
        override fun ensureRunning(): PortalShellLauncher.Result = PortalShellLauncher.Result.Running
        override fun vdOpen(width: Int, height: Int, dpi: Int, maxSize: Int?): JSONObject? = client.vdOpen(width, height, dpi, maxSize)
        override fun vdStatus(): JSONObject? = client.vdStatus()
        override fun vdLaunchApp(packageName: String): JSONObject? = client.vdLaunchApp(packageName)
        override fun vdInput(params: JSONObject): JSONObject? = client.vdInput(params)
        override fun vdScreenshot(): JSONObject? = client.vdScreenshot()
        override fun vdHandover(packageName: String): JSONObject? = client.vdHandover(packageName)
        override fun vdClose(): JSONObject? = client.vdClose()
        override fun callAudioStart(): JSONObject? = client.callAudioStart()
        override fun callAudioStop(): JSONObject? = client.callAudioStop()
        override fun callAudioStatus(): JSONObject? = client.callAudioStatus()
    }

    private class TestWsClient(private val socket: Socket) : AutoCloseable {
        val rawIn = BufferedInputStream(socket.getInputStream())
        val dataIn = DataInputStream(rawIn)
        val out: OutputStream = socket.getOutputStream()
        private val rng = SecureRandom()

        fun sendMaskedFrame(opcode: Int, payload: ByteArray) {
            val mask = ByteArray(4).also(rng::nextBytes)
            val header = ByteArrayOutputStream()
            header.write(0x80 or (opcode and 0x0F))
            when {
                payload.size <= 125 -> header.write(0x80 or payload.size)
                payload.size <= 65_535 -> {
                    header.write(0x80 or 126)
                    header.write((payload.size ushr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> throw IllegalArgumentException("Payload too large for test helper")
            }
            header.write(mask)
            val masked = ByteArray(payload.size) { i ->
                (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            out.write(header.toByteArray())
            out.write(masked)
            out.flush()
        }

        fun sendText(text: String) = sendMaskedFrame(0x1, text.toByteArray(Charsets.UTF_8))

        fun sendBinary(data: ByteArray) = sendMaskedFrame(0x2, data)

        fun sendClose() = sendMaskedFrame(0x8, byteArrayOf(0x03, 0xE8.toByte()))

        fun readFrame(): Pair<Int, ByteArray> {
            val b0 = dataIn.readUnsignedByte()
            val b1 = dataIn.readUnsignedByte()
            val opcode = b0 and 0x0F
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = dataIn.readUnsignedShort().toLong()
            } else if (len == 127L) {
                len = dataIn.readLong()
            }
            val payload = ByteArray(len.toInt())
            dataIn.readFully(payload)
            return opcode to payload
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private fun connectWs(port: Int, authHeader: String?): Pair<Int, TestWsClient?> {
        val sock = Socket("127.0.0.1", port)
        sock.soTimeout = 5_000
        val key = Base64.getEncoder().encodeToString("test-ws-key-1234".toByteArray(Charsets.US_ASCII))
        val req = StringBuilder()
            .append("GET ${PaCallHttpRouter.PATH_CALL_WS} HTTP/1.1\r\n")
            .append("Host: 127.0.0.1:$port\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Key: $key\r\n")
            .append("Sec-WebSocket-Version: 13\r\n")
        if (authHeader != null) {
            req.append("Authorization: $authHeader\r\n")
        }
        req.append("\r\n")
        sock.getOutputStream().write(req.toString().toByteArray(Charsets.US_ASCII))
        sock.getOutputStream().flush()

        val client = TestWsClient(sock)
        val statusLine = readAsciiLine(client.rawIn) ?: ""
        val statusCode = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
        var acceptHeader: String? = null
        while (true) {
            val line = readAsciiLine(client.rawIn) ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Sec-WebSocket-Accept:", ignoreCase = true)) {
                acceptHeader = line.substringAfter(':').trim()
            }
        }
        if (statusCode != 101) {
            client.close()
            return statusCode to null
        }
        assertEquals(Rfc6455WebSocketConnection.computeAcceptKey(key), acceptHeader)
        return 101 to client
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    @Test
    fun enforcesAuthAndStreamsCommandsAndBidirectionalPcmOverWebSocket() {
        val fakeCapture = FakeCapture()
        val fakePlayback = FakePlayback()
        val engine = PortalCallAudioEngine(
            shellContext = null,
            ioFactory = object : CallAudioIoFactory {
                override fun createCapture(sampleRateHz: Int, frameBytes: Int) = fakeCapture
                override fun createPlayback(sampleRateHz: Int, frameBytes: Int) = fakePlayback
            },
        )
        val shellRegistry = ShellCommandRegistry().register(CallAudioCommandHandler(engine))
        val shellServer = PortalShellServer(
            port = 0,
            token = "shell-ws-token",
            version = 559L,
            registry = shellRegistry,
            uidProvider = { 2000 },
            onExitRequested = {},
        )
        shellServer.startAsync()

        val shellClient = PortalShellClient(
            port = shellServer.boundPort,
            version = 559L,
            tokenProvider = { "shell-ws-token" },
            expectedUid = 2000,
        )
        val shellBridge = ShellClientBridge(shellClient)

        val callRegistry = PortalCallRegistry()
        var isDefaultDialer = false
        var activeHandle: StubCallHandle? = null
        val controller = PortalCallController(
            platformBridge = object : CallPlatformBridge {
                override fun isDefaultDialer(): Boolean = isDefaultDialer
                override fun placeOutgoingCall(normalizedNumber: String, silent: Boolean): PlaceCallOutcome {
                    val h = StubCallHandle(normalizedNumber)
                    activeHandle = h
                    callRegistry.onCallAdded(h)
                    return PlaceCallOutcome.Initiated
                }
            },
            registry = callRegistry,
            sleepMs = {},
        )

        val apiHandler = mockk<ApiHandler>(relaxed = true)
        every { apiHandler.ping() } returns ApiResponse.Success("pong")
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.authToken } returns authToken
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val socketServer = SocketServer(
            apiHandler = apiHandler,
            configManager = configManager,
            actionDispatcher = dispatcher,
            paShellRouter = PaShellHttpRouter(shellBridge),
            paCallController = controller,
            paShellBridge = shellBridge,
        )
        assertTrue(socketServer.start(0))

        try {
            // 1. Auth enforcement on /pa/call/ws
            assertEquals(401, connectWs(socketServer.getPort(), null).first)
            assertEquals(401, connectWs(socketServer.getPort(), "Bearer wrong").first)

            // 2. Connect with defaultDialer=false -> receives hello, call.place returns error default_dialer_required
            val (status1, ws1) = connectWs(socketServer.getPort(), "Bearer $authToken")
            assertEquals(101, status1)
            ws1!!.use { ws ->
                val (opHello, helloBytes) = ws.readFrame()
                assertEquals(0x1, opHello)
                val hello = JSONObject(String(helloBytes, Charsets.UTF_8))
                assertEquals("hello", hello.getString("type"))
                assertFalse(hello.getBoolean("defaultDialer"))
                assertEquals(2000, hello.getInt("shellUid"))

                ws.sendText("""{"type":"ping","ts":12345}""")
                val (opPong, pongBytes) = ws.readFrame()
                assertEquals(0x1, opPong)
                val pong = JSONObject(String(pongBytes, Charsets.UTF_8))
                assertEquals("pong", pong.getString("type"))
                assertEquals(12345, pong.getInt("ts"))

                ws.sendText("""{"type":"call.place","to":"10086","silent":true}""")
                val (opErr, errBytes) = ws.readFrame()
                assertEquals(0x1, opErr)
                val err = JSONObject(String(errBytes, Charsets.UTF_8))
                assertEquals("error", err.getString("type"))
                assertEquals("default_dialer_required", err.getString("code"))
                ws.sendClose()
            }

            // 3. Enable defaultDialer -> place call, stream bidirectional 640-byte PCM, audio.clear, dtmf, hangup
            isDefaultDialer = true
            val (status2, ws2) = connectWs(socketServer.getPort(), "Bearer $authToken")
            assertEquals(101, status2)
            ws2!!.use { ws ->
                val hello = JSONObject(String(ws.readFrame().second, Charsets.UTF_8))
                assertEquals("hello", hello.getString("type"))
                assertTrue(hello.getBoolean("defaultDialer"))
                assertTrue(hello.getBoolean("callAudioReady"))

                ws.sendText("""{"type":"call.place","to":"10086","silent":true}""")
                // Receive dialing state event(s)
                var callId: String? = null
                repeat(2) {
                    val (op, data) = ws.readFrame()
                    assertEquals(0x1, op)
                    val ev = JSONObject(String(data, Charsets.UTF_8))
                    assertEquals("call.state", ev.getString("type"))
                    assertEquals("dialing", ev.getString("state"))
                    callId = ev.getString("callId")
                }
                assertNotNull(callId)
                assertNotNull(activeHandle)

                // Transition call to active -> pushed over WS
                callRegistry.onCallStateChanged(activeHandle!!, CallSnapshot.STATE_ACTIVE)
                val activeEv = JSONObject(String(ws.readFrame().second, Charsets.UTF_8))
                assertEquals("call.state", activeEv.getString("type"))
                assertEquals("active", activeEv.getString("state"))

                // Send 640-byte uplink PCM frame over WS -> reaches uid 2000 playback
                val uplinkPcm = ByteArray(640) { i -> ((i * 3) and 0xFF).toByte() }
                ws.sendBinary(uplinkPcm)
                assertTrue("Expected uplink PCM frame at uid 2000 playback", fakePlayback.writeLatch.await(3, TimeUnit.SECONDS))
                assertArrayEquals(uplinkPcm, fakePlayback.written[0])

                // Emit 640-byte downlink PCM frame from uid 2000 capture -> arrives as WS binary frame
                val downlinkPcm = ByteArray(640) { i -> ((i * 7) and 0xFF).toByte() }
                fakeCapture.frames.offer(downlinkPcm)
                val (binOp, binPayload) = ws.readFrame()
                assertEquals(0x2, binOp)
                assertArrayEquals(downlinkPcm, binPayload)

                // Send audio.clear -> triggers barge-in flush in uid 2000 engine
                ws.sendText("""{"type":"audio.clear"}""")
                assertTrue("Expected audio.clear to flush playback queue", fakePlayback.flushLatch.await(3, TimeUnit.SECONDS))
                assertTrue(fakePlayback.flushCount.get() >= 1)

                // Send DTMF
                ws.sendText("""{"type":"call.dtmf","digits":"12#","callId":"$callId"}""")

                // Hangup -> emits ended state and stops uid 2000 audio engine
                ws.sendText("""{"type":"call.hangup","callId":"$callId"}""")
                val endedEv = JSONObject(String(ws.readFrame().second, Charsets.UTF_8))
                assertEquals("call.state", endedEv.getString("type"))
                assertEquals("ended", endedEv.getString("state"))
                assertEquals("12#", activeHandle!!.dtmf.toString())

                ws.sendClose()
            }

            // Confirm uid 2000 audio engine is cleanly stopped after hangup/close
            val audioStatus = shellClient.callAudioStatus()!!
            assertFalse(audioStatus.getBoolean("active"))
        } finally {
            socketServer.stop()
            shellServer.close()
        }
    }
}
