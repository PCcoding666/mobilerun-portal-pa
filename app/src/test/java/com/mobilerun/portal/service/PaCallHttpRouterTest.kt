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
import com.mobilerun.portal.shell.PortalShellLauncher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

class PaCallHttpRouterTest {

    private val authToken = "portal-call-secret-token-pa5"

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

    private class FakeShellBridge : PaShellBridge {
        var running = true
        val stopAudioCalls = AtomicInteger(0)

        override fun isPaired(): Boolean = true
        override fun ping(): JSONObject? = if (!running) {
            null
        } else {
            JSONObject()
                .put("ok", true)
                .put("uid", 2000)
                .put("version", 559L)
                .put("capabilities", JSONArray(listOf("core", "virtual_display", "call_audio")))
        }
        override fun ensureRunning(): PortalShellLauncher.Result = PortalShellLauncher.Result.Running
        override fun vdOpen(width: Int, height: Int, dpi: Int, maxSize: Int?) = JSONObject().put("ok", true).put("displayId", 5)
        override fun vdStatus() = JSONObject().put("ok", true).put("active", false)
        override fun vdLaunchApp(packageName: String) = JSONObject().put("ok", true)
        override fun vdInput(params: JSONObject) = JSONObject().put("ok", true)
        override fun vdScreenshot() = JSONObject().put("ok", false).put("error", "no_active_virtual_display")
        override fun vdHandover(packageName: String) = JSONObject().put("ok", true)
        override fun vdClose() = JSONObject().put("ok", true)
        override fun callAudioStop(): JSONObject {
            stopAudioCalls.incrementAndGet()
            return JSONObject().put("ok", true).put("stopped", true)
        }
    }

    private class StubCallHandle(
        override val number: String,
        override var state: String = CallSnapshot.STATE_RINGING,
        override val direction: String = CallSnapshot.DIRECTION_INCOMING,
    ) : ManagedCallHandle {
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

    private data class RawHttpResponse(val statusCode: Int, val bodyText: String)

    private fun startServer(
        controller: PortalCallController,
        shellBridge: PaShellBridge,
    ): SocketServer {
        val apiHandler = mockk<ApiHandler>(relaxed = true)
        every { apiHandler.ping() } returns ApiResponse.Success("pong")
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.authToken } returns authToken
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val server = SocketServer(
            apiHandler = apiHandler,
            configManager = configManager,
            actionDispatcher = dispatcher,
            paShellRouter = PaShellHttpRouter(shellBridge),
            paCallController = controller,
            paShellBridge = shellBridge,
        )
        assertTrue(server.start(0))
        return server
    }

    private fun sendHttp(
        port: Int,
        method: String,
        path: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: String? = null,
    ): RawHttpResponse {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val req = StringBuilder()
                .append("$method $path HTTP/1.1\r\n")
                .append("Host: 127.0.0.1:$port\r\n")
            for ((k, v) in headers) req.append("$k: $v\r\n")
            if (body != null) {
                req.append("Content-Type: application/json\r\n")
                req.append("Content-Length: ${bodyBytes.size}\r\n")
            }
            req.append("\r\n")
            val out = socket.getOutputStream()
            out.write(req.toString().toByteArray(Charsets.US_ASCII))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()
            return readHttpResponse(socket.getInputStream())
        }
    }

    private fun readHttpResponse(input: InputStream): RawHttpResponse {
        val raw = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            raw.write(buf, 0, n)
        }
        val bytes = raw.toByteArray()
        val sep = findHeaderEnd(bytes)
        assertTrue("Malformed HTTP response", sep > 0)
        val headerText = String(bytes, 0, sep, Charsets.US_ASCII)
        val bodyBytes = bytes.copyOfRange(sep + 4, bytes.size)
        val statusCode = headerText.split("\r\n")[0].split(" ")[1].toInt()
        return RawHttpResponse(statusCode, String(bodyBytes, Charsets.UTF_8))
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    @Test
    fun enforcesStrictBearerAuthAnd409DefaultDialerRequiredWithoutBreakingShell() {
        val registry = PortalCallRegistry()
        var isDefaultDialer = false
        val bridge = FakeShellBridge()
        val controller = PortalCallController(
            platformBridge = object : CallPlatformBridge {
                override fun isDefaultDialer(): Boolean = isDefaultDialer
                override fun placeOutgoingCall(normalizedNumber: String, silent: Boolean): PlaceCallOutcome {
                    registry.onCallAdded(
                        StubCallHandle(
                            number = normalizedNumber,
                            state = CallSnapshot.STATE_DIALING,
                            direction = CallSnapshot.DIRECTION_OUTGOING,
                        ),
                    )
                    return PlaceCallOutcome.Initiated
                }
            },
            registry = registry,
            sleepMs = {},
        )
        val server = startServer(controller, bridge)
        val auth = listOf("Authorization" to "Bearer $authToken")

        try {
            // 1. Strict 401 across all /pa/call/* HTTP endpoints
            val endpoints = listOf(
                "GET" to PaCallHttpRouter.PATH_CALL_STATUS,
                "POST" to PaCallHttpRouter.PATH_CALL_PLACE,
                "POST" to PaCallHttpRouter.PATH_CALL_ANSWER,
                "POST" to PaCallHttpRouter.PATH_CALL_HANGUP,
                "POST" to PaCallHttpRouter.PATH_CALL_DTMF,
            )
            for ((method, path) in endpoints) {
                assertEquals(401, sendHttp(server.getPort(), method, path).statusCode)
                assertEquals(
                    401,
                    sendHttp(server.getPort(), method, path, listOf("Authorization" to "Bearer wrong")).statusCode,
                )
                assertEquals(
                    401,
                    sendHttp(
                        server.getPort(),
                        method,
                        path,
                        listOf("Authorization" to "Bearer $authToken", "Authorization" to "Bearer $authToken"),
                    ).statusCode,
                )
            }

            // 2. When NOT default dialer: /pa/shell/status & /pa/call/status work; call mutations return 409
            val shellStatus = sendHttp(server.getPort(), "GET", PaShellHttpRouter.PATH_SHELL_STATUS, auth)
            assertEquals(200, shellStatus.statusCode)

            val callStatus = sendHttp(server.getPort(), "GET", PaCallHttpRouter.PATH_CALL_STATUS, auth)
            assertEquals(200, callStatus.statusCode)
            val statusResult = JSONObject(callStatus.bodyText).getJSONObject("result")
            assertFalse(statusResult.getBoolean("defaultDialer"))
            assertTrue(statusResult.getBoolean("shellRunning"))
            assertTrue(statusResult.getBoolean("callAudioReady"))

            val placeNoRole = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_PLACE,
                auth,
                """{"to":"10086","silent":true}""",
            )
            assertEquals(409, placeNoRole.statusCode)
            assertEquals("default_dialer_required", JSONObject(placeNoRole.bodyText).getString("error"))

            // 3. Grant default dialer -> validation + full place/dtmf/hangup lifecycle succeeds
            isDefaultDialer = true

            val badNumber = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_PLACE,
                auth,
                """{"to":"not-a-phone"}""",
            )
            assertEquals(400, badNumber.statusCode)
            assertEquals("invalid_phone_number", JSONObject(badNumber.bodyText).getString("error"))

            val placeOk = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_PLACE,
                auth,
                """{"to":"+86 13800138000","silent":true}""",
            )
            assertEquals(200, placeOk.statusCode)
            val callId = JSONObject(placeOk.bodyText).getJSONObject("result").getString("callId")

            val badDtmf = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_DTMF,
                auth,
                """{"digits":"12A#","callId":"$callId"}""",
            )
            assertEquals(400, badDtmf.statusCode)
            assertEquals("invalid_dtmf", JSONObject(badDtmf.bodyText).getString("error"))

            val okDtmf = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_DTMF,
                auth,
                """{"digits":"123#,","callId":"$callId"}""",
            )
            assertEquals(200, okDtmf.statusCode)

            val hangupOk = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_HANGUP,
                auth,
                """{"callId":"$callId"}""",
            )
            assertEquals(200, hangupOk.statusCode)
            assertEquals("ended", JSONObject(hangupOk.bodyText).getJSONObject("result").getString("state"))
            assertTrue(bridge.stopAudioCalls.get() >= 1)

            // 4. Incoming ringing call -> answer succeeds
            val incoming = StubCallHandle(number = "10010", state = CallSnapshot.STATE_RINGING)
            val incomingSnap = registry.onCallAdded(incoming)
            val answerOk = sendHttp(
                server.getPort(),
                "POST",
                PaCallHttpRouter.PATH_CALL_ANSWER,
                auth,
                """{"callId":"${incomingSnap.callId}"}""",
            )
            assertEquals(200, answerOk.statusCode)
            assertEquals("active", JSONObject(answerOk.bodyText).getJSONObject("result").getString("state"))
        } finally {
            server.stop()
        }
    }
}
