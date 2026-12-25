package com.mobilerun.portal.service

import android.os.SystemClock
import android.util.Log
import com.mobilerun.portal.api.ApiHandler
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.core.TargetDisplay
import com.mobilerun.portal.shell.PortalShellLauncher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class VirtualDisplayHttpApiTest {

    private val authToken = "portal-secret-token-pa5"
    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02, 0x03, 0x04,
    )

    private var savedTargetDisplay: Int? = null

    @Before
    fun setUp() {
        savedTargetDisplay = TargetDisplay.id
        TargetDisplay.set(null)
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
        TargetDisplay.set(savedTargetDisplay)
        unmockkAll()
    }

    private class FakePaShellBridge(private val samplePng: ByteArray) : PaShellBridge {
        var paired = true
        var running = true
        var ensureResult: PortalShellLauncher.Result = PortalShellLauncher.Result.Running
        var activeDisplayId: Int? = null
        var activeSurfaceId: Long? = 4619827677550801152L
        var returnBadPng = false
        val callLog = CopyOnWriteArrayList<String>()

        override fun isPaired(): Boolean = paired

        override fun ping(): JSONObject? {
            if (!running) return null
            return JSONObject()
                .put("ok", true)
                .put("uid", 2000)
                .put("version", 558L)
                .put("capabilities", JSONArray(listOf("core", "virtual_display")))
                .put("virtualDisplay", vdStatus())
        }

        override fun ensureRunning(): PortalShellLauncher.Result {
            callLog.add("ensureRunning")
            if (ensureResult == PortalShellLauncher.Result.Running) {
                running = true
            }
            return ensureResult
        }

        override fun vdOpen(width: Int, height: Int, dpi: Int, maxSize: Int?): JSONObject? {
            callLog.add("vdOpen:${width}x${height}/$dpi")
            if (!running) return null
            activeDisplayId = 9
            return JSONObject()
                .put("ok", true)
                .put("displayId", 9)
                .put("surfaceId", activeSurfaceId)
                .put("width", width)
                .put("height", height)
                .put("dpi", dpi)
                .put("maxSize", maxSize ?: JSONObject.NULL)
        }

        override fun vdStatus(): JSONObject? {
            if (!running) return null
            val displayId = activeDisplayId
            return JSONObject()
                .put("ok", true)
                .put("active", displayId != null)
                .put("displayId", displayId ?: JSONObject.NULL)
                .put("surfaceId", if (displayId != null) activeSurfaceId else JSONObject.NULL)
                .put("width", if (displayId != null) 610 else JSONObject.NULL)
                .put("height", if (displayId != null) 1356 else JSONObject.NULL)
                .put("dpi", if (displayId != null) 240 else JSONObject.NULL)
        }

        override fun vdLaunchApp(packageName: String): JSONObject? {
            callLog.add("vdLaunch:$packageName")
            if (!running) return null
            val d = activeDisplayId ?: return JSONObject().put("ok", false).put("error", "no_active_virtual_display")
            return JSONObject().put("ok", true).put("packageName", packageName).put("component", "$packageName/.Main").put("displayId", d)
        }

        override fun vdInput(params: JSONObject): JSONObject? {
            callLog.add("vdInput:${params.optString("action")}")
            if (!running) return null
            val d = activeDisplayId ?: return JSONObject().put("ok", false).put("error", "no_active_virtual_display")
            return JSONObject().put("ok", true).put("action", params.optString("action")).put("displayId", d)
        }

        override fun vdScreenshot(): JSONObject? {
            callLog.add("vdScreenshot")
            if (!running) return null
            val d = activeDisplayId ?: return JSONObject().put("ok", false).put("error", "no_active_virtual_display")
            val payload = if (returnBadPng) "not-a-png".toByteArray() else samplePng
            return JSONObject()
                .put("ok", true)
                .put("displayId", d)
                .put("surfaceId", activeSurfaceId)
                .put("pngBase64", Base64.getEncoder().encodeToString(payload))
        }

        override fun vdHandover(packageName: String): JSONObject? {
            callLog.add("vdHandover:$packageName")
            if (!running) return null
            val d = activeDisplayId ?: return JSONObject().put("ok", false).put("error", "no_active_virtual_display")
            return JSONObject()
                .put("ok", true)
                .put("packageName", packageName)
                .put("fromDisplayId", d)
                .put("movedTaskIds", JSONArray(listOf(42)))
                .put("verified", true)
        }

        override fun vdClose(): JSONObject? {
            callLog.add("vdClose:targetDisplay=${TargetDisplay.id}")
            if (!running) return null
            val wasActive = activeDisplayId != null
            activeDisplayId = null
            return JSONObject().put("ok", true).put("closed", true).put("wasActive", wasActive)
        }
    }

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        val bodyText: String get() = String(body, Charsets.UTF_8)
    }

    private fun startTestServer(bridge: PaShellBridge): SocketServer {
        val apiHandler = mockk<ApiHandler>(relaxed = true)
        every { apiHandler.ping() } returns ApiResponse.Success("pong")
        every { apiHandler.getDeviceStatus() } returns ApiResponse.Success(
            JSONObject().put("interactive", true).put("keyguardLocked", false),
        )
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.authToken } returns authToken
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val router = PaShellHttpRouter(bridge)
        val server = SocketServer(apiHandler, configManager, dispatcher, paShellRouter = router)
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
            for ((k, v) in headers) {
                req.append("$k: $v\r\n")
            }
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
        val lines = headerText.split("\r\n")
        val statusCode = lines[0].split(" ")[1].toInt()
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return RawHttpResponse(statusCode, headers, bodyBytes)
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
    fun enforcesStrictSingleBearerAuthAcrossAllPaEndpoints() {
        val bridge = FakePaShellBridge(samplePng)
        val server = startTestServer(bridge)
        try {
            val routes = listOf(
                "GET" to PaShellHttpRouter.PATH_SHELL_STATUS,
                "POST" to PaShellHttpRouter.PATH_SHELL_ENSURE,
                "POST" to PaShellHttpRouter.PATH_VD_OPEN,
                "GET" to PaShellHttpRouter.PATH_VD_STATUS,
                "POST" to PaShellHttpRouter.PATH_VD_LAUNCH,
                "POST" to PaShellHttpRouter.PATH_VD_INPUT,
                "GET" to PaShellHttpRouter.PATH_VD_SCREENSHOT,
                "POST" to PaShellHttpRouter.PATH_VD_HANDOVER,
                "POST" to PaShellHttpRouter.PATH_VD_CLOSE,
            )

            for ((method, path) in routes) {
                // Missing auth -> 401
                assertEquals("$method $path missing auth", 401, sendHttp(server.getPort(), method, path).statusCode)
                // Wrong token -> 401
                assertEquals(
                    "$method $path wrong token",
                    401,
                    sendHttp(server.getPort(), method, path, listOf("Authorization" to "Bearer wrong")).statusCode,
                )
                // Non-Bearer auth -> 401
                assertEquals(
                    "$method $path non-Bearer",
                    401,
                    sendHttp(server.getPort(), method, path, listOf("Authorization" to authToken)).statusCode,
                )
                // Duplicate Authorization header -> 401
                assertEquals(
                    "$method $path duplicate auth",
                    401,
                    sendHttp(
                        server.getPort(),
                        method,
                        path,
                        listOf("Authorization" to "Bearer $authToken", "Authorization" to "Bearer $authToken"),
                    ).statusCode,
                )
            }

            // Existing unauthenticated /ping remains 100% compatible.
            val pingResp = sendHttp(server.getPort(), "GET", "/ping")
            assertEquals(200, pingResp.statusCode)
            assertEquals("pong", JSONObject(pingResp.bodyText).getString("result"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun openAndCloseAutomaticallyBindAndResetTargetDisplayAndReturnRawPng() {
        val bridge = FakePaShellBridge(samplePng)
        val server = startTestServer(bridge)
        val auth = listOf("Authorization" to "Bearer $authToken")
        try {
            // 1. Shell status
            val shellStatus = sendHttp(server.getPort(), "GET", PaShellHttpRouter.PATH_SHELL_STATUS, auth)
            assertEquals(200, shellStatus.statusCode)
            val statusResult = JSONObject(shellStatus.bodyText).getJSONObject("result")
            assertTrue(statusResult.getBoolean("paired"))
            assertTrue(statusResult.getBoolean("running"))
            assertEquals(2000, statusResult.getInt("uid"))

            // 2. Open virtual display -> auto-binds TargetDisplay to displayId 9
            assertNull(TargetDisplay.id)
            val openResp = sendHttp(
                server.getPort(),
                "POST",
                PaShellHttpRouter.PATH_VD_OPEN,
                auth,
                """{"width":610,"height":1356,"dpi":240}""",
            )
            assertEquals(200, openResp.statusCode)
            val openResult = JSONObject(openResp.bodyText).getJSONObject("result")
            assertEquals(9, openResult.getInt("displayId"))
            assertEquals(9, TargetDisplay.id)
            assertEquals(9, openResult.getInt("targetDisplayId"))

            // 3. Virtual display status reflects TargetDisplay
            val vdStatus = sendHttp(server.getPort(), "GET", PaShellHttpRouter.PATH_VD_STATUS, auth)
            assertEquals(200, vdStatus.statusCode)
            assertEquals(9, JSONObject(vdStatus.bodyText).getJSONObject("result").getInt("targetDisplayId"))

            // 4. Launch app & input
            val badLaunch = sendHttp(
                server.getPort(),
                "POST",
                PaShellHttpRouter.PATH_VD_LAUNCH,
                auth,
                """{"packageName":"com.bad;id"}""",
            )
            assertEquals(400, badLaunch.statusCode)

            val launchOk = sendHttp(
                server.getPort(),
                "POST",
                PaShellHttpRouter.PATH_VD_LAUNCH,
                auth,
                """{"packageName":"com.tencent.mm"}""",
            )
            assertEquals(200, launchOk.statusCode)

            val inputOk = sendHttp(
                server.getPort(),
                "POST",
                PaShellHttpRouter.PATH_VD_INPUT,
                auth,
                """{"action":"tap","x":200,"y":300}""",
            )
            assertEquals(200, inputOk.statusCode)

            // 5. Screenshot returns raw image/png + X-PA-Display-Id header
            val shotResp = sendHttp(server.getPort(), "GET", PaShellHttpRouter.PATH_VD_SCREENSHOT, auth)
            assertEquals(200, shotResp.statusCode)
            assertEquals("image/png", shotResp.headers["content-type"])
            assertEquals("9", shotResp.headers["x-pa-display-id"])
            assertArrayEquals(samplePng, shotResp.body)

            // Bad PNG from shell returns 502 JSON error
            bridge.returnBadPng = true
            val badShot = sendHttp(server.getPort(), "GET", PaShellHttpRouter.PATH_VD_SCREENSHOT, auth)
            assertEquals(502, badShot.statusCode)
            assertEquals("invalid_png", JSONObject(badShot.bodyText).getString("error"))
            bridge.returnBadPng = false

            // 6. Handover
            val handover = sendHttp(
                server.getPort(),
                "POST",
                PaShellHttpRouter.PATH_VD_HANDOVER,
                auth,
                """{"packageName":"com.tencent.mm"}""",
            )
            assertEquals(200, handover.statusCode)
            assertTrue(JSONObject(handover.bodyText).getJSONObject("result").getBoolean("verified"))

            // 7. Close MUST reset TargetDisplay to null BEFORE calling vdClose
            val closeResp = sendHttp(server.getPort(), "POST", PaShellHttpRouter.PATH_VD_CLOSE, auth, "{}")
            assertEquals(200, closeResp.statusCode)
            assertNull(TargetDisplay.id)
            assertTrue(
                "TargetDisplay must already be null when vdClose runs",
                bridge.callLog.contains("vdClose:targetDisplay=null"),
            )

            // Screenshot after close returns 409 JSON error
            val closedShot = sendHttp(server.getPort(), "GET", PaShellHttpRouter.PATH_VD_SCREENSHOT, auth)
            assertEquals(409, closedShot.statusCode)
            assertEquals("no_active_virtual_display", JSONObject(closedShot.bodyText).getString("error"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun shellEnsureReportsPairingRequiredAndNeedsWifiClearly() {
        val bridge = FakePaShellBridge(samplePng).apply {
            paired = false
            running = false
            ensureResult = PortalShellLauncher.Result.PairingRequired
        }
        val router = PaShellHttpRouter(bridge)

        val pairingResp = router.handle("POST", PaShellHttpRouter.PATH_SHELL_ENSURE, "")
        assertEquals(409, pairingResp.statusCode)
        assertEquals("pairing_required", JSONObject(String(pairingResp.body)).getString("error"))

        bridge.paired = true
        bridge.ensureResult = PortalShellLauncher.Result.NeedsWifi
        val wifiResp = router.handle("POST", PaShellHttpRouter.PATH_SHELL_ENSURE, "")
        assertEquals(503, wifiResp.statusCode)
        assertEquals("needs_wifi", JSONObject(String(wifiResp.body)).getString("error"))
    }
}
