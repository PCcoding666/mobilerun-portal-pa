package com.mobilerun.portal.service

import android.content.Context
import com.mobilerun.portal.core.TargetDisplay
import com.mobilerun.portal.shell.LocalVirtualDisplayManager
import com.mobilerun.portal.shell.PortalShellClient
import com.mobilerun.portal.shell.PortalShellLauncher
import com.mobilerun.portal.shell.VirtualDisplayParsers
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Abstraction over [PortalShellLauncher] + [PortalShellClient] so [PaShellHttpRouter] and
 * [SocketServer] can be tested on pure JVM without real ADB or Android Context.
 */
interface PaShellBridge {
    fun isPaired(): Boolean
    fun ping(): JSONObject?
    fun ensureRunning(): PortalShellLauncher.Result
    fun vdOpen(width: Int, height: Int, dpi: Int, maxSize: Int?): JSONObject?
    fun vdStatus(): JSONObject?
    fun vdLaunchApp(packageName: String): JSONObject?
    fun vdInput(params: JSONObject): JSONObject?
    fun vdScreenshot(): JSONObject?
    fun vdHandover(packageName: String): JSONObject?
    fun vdClose(): JSONObject?
    fun callAudioStart(): JSONObject? = null
    fun callAudioStop(): JSONObject? = null
    fun callAudioStatus(): JSONObject? = null
}

class AndroidPaShellBridge(private val context: Context) : PaShellBridge {
    private val appContext = context.applicationContext

    private fun client(): PortalShellClient = PortalShellClient(appContext)

    override fun isPaired(): Boolean = PortalShellLauncher.isPaired(appContext)

    override fun ping(): JSONObject? = client().ping()

    override fun ensureRunning(): PortalShellLauncher.Result =
        PortalShellLauncher.ensureRunning(appContext)

    override fun vdOpen(width: Int, height: Int, dpi: Int, maxSize: Int?): JSONObject? =
        client().vdOpen(width = width, height = height, dpi = dpi, maxSize = maxSize)

    override fun vdStatus(): JSONObject? = client().vdStatus()

    override fun vdLaunchApp(packageName: String): JSONObject? = client().vdLaunchApp(packageName)

    override fun vdInput(params: JSONObject): JSONObject? = client().vdInput(params)

    override fun vdScreenshot(): JSONObject? = client().vdScreenshot()

    override fun vdHandover(packageName: String): JSONObject? = client().vdHandover(packageName)

    override fun vdClose(): JSONObject? = client().vdClose()

    override fun callAudioStart(): JSONObject? = client().callAudioStart()

    override fun callAudioStop(): JSONObject? = client().callAudioStop()

    override fun callAudioStatus(): JSONObject? = client().callAudioStatus()
}

data class HttpWireResponse(
    val statusCode: Int,
    val reason: String,
    val contentType: String,
    val body: ByteArray,
    val extraHeaders: Map<String, String> = emptyMap(),
)

/**
 * HTTP router for the `/pa/shell/...` and `/pa/virtual-display/...` endpoints added in `pa5-shell`.
 * All callers MUST pass strict single-header `Authorization: Bearer <AUTH_TOKEN>` verification
 * in [SocketServer] before reaching this router.
 */
class PaShellHttpRouter(
    private val bridge: PaShellBridge,
    private val getTargetDisplay: () -> Int? = { TargetDisplay.id },
    private val setTargetDisplay: (Int?) -> Unit = { TargetDisplay.set(it) },
) {
    fun handle(method: String, endpoint: String, bodyText: String): HttpWireResponse {
        return when (endpoint) {
            PATH_SHELL_STATUS -> {
                if (method != "GET") return methodNotAllowed(method, "GET")
                handleShellStatus()
            }
            PATH_SHELL_ENSURE -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleShellEnsure()
            }
            PATH_VD_OPEN -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleVdOpen(bodyText)
            }
            PATH_VD_STATUS -> {
                if (method != "GET") return methodNotAllowed(method, "GET")
                handleVdStatus()
            }
            PATH_VD_LAUNCH -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleVdLaunch(bodyText)
            }
            PATH_VD_INPUT -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleVdInput(bodyText)
            }
            PATH_VD_SCREENSHOT -> {
                if (method != "GET") return methodNotAllowed(method, "GET")
                handleVdScreenshot()
            }
            PATH_VD_HANDOVER -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleVdHandover(bodyText)
            }
            PATH_VD_CLOSE -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleVdClose()
            }
            else -> jsonError(404, "Not Found", "unknown_endpoint", "Unknown PA endpoint: $endpoint")
        }
    }

    private fun handleShellStatus(): HttpWireResponse {
        return jsonSuccess(buildShellStatusPayload())
    }

    private fun handleShellEnsure(): HttpWireResponse {
        val result = bridge.ensureRunning()
        val payload = buildShellStatusPayload()
        return when (result) {
            PortalShellLauncher.Result.Running -> {
                payload.put("ensureResult", "running")
                jsonSuccess(payload)
            }
            PortalShellLauncher.Result.PairingRequired -> {
                payload.put("ensureResult", "pairing_required")
                jsonErrorWithPayload(
                    409,
                    "Conflict",
                    "pairing_required",
                    "Wireless debugging pairing is required before starting uid 2000 shell",
                    payload,
                )
            }
            PortalShellLauncher.Result.NeedsWifi -> {
                payload.put("ensureResult", "needs_wifi")
                jsonErrorWithPayload(
                    503,
                    "Service Unavailable",
                    "needs_wifi",
                    "Wi-Fi is required to start the uid 2000 shell server",
                    payload,
                )
            }
            is PortalShellLauncher.Result.Failed -> {
                payload.put("ensureResult", "failed")
                jsonErrorWithPayload(
                    503,
                    "Service Unavailable",
                    "shell_start_failed",
                    result.reason,
                    payload,
                )
            }
        }
    }

    private fun handleVdOpen(bodyText: String): HttpWireResponse {
        val params = parseOptionalJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")

        val width = if (params.has("width") && !params.isNull("width")) {
            VirtualDisplayParsers.strictInt(params, "width")
                ?: return jsonError(400, "Bad Request", "invalid_params", "width must be an integer")
        } else {
            LocalVirtualDisplayManager.DEFAULT_WIDTH
        }
        val height = if (params.has("height") && !params.isNull("height")) {
            VirtualDisplayParsers.strictInt(params, "height")
                ?: return jsonError(400, "Bad Request", "invalid_params", "height must be an integer")
        } else {
            LocalVirtualDisplayManager.DEFAULT_HEIGHT
        }
        val dpi = if (params.has("dpi") && !params.isNull("dpi")) {
            VirtualDisplayParsers.strictInt(params, "dpi")
                ?: return jsonError(400, "Bad Request", "invalid_params", "dpi must be an integer")
        } else {
            LocalVirtualDisplayManager.DEFAULT_DPI
        }
        val maxSize = if (params.has("maxSize") && !params.isNull("maxSize")) {
            VirtualDisplayParsers.strictInt(params, "maxSize")
                ?: return jsonError(400, "Bad Request", "invalid_params", "maxSize must be an integer")
        } else {
            null
        }
        if (!VirtualDisplayParsers.isValidDisplayConfig(width, height, dpi, maxSize)) {
            return jsonError(
                400,
                "Bad Request",
                "invalid_display_config",
                "Invalid virtual display config: ${width}x${height}/$dpi",
            )
        }

        when (val ensure = bridge.ensureRunning()) {
            PortalShellLauncher.Result.Running -> Unit
            PortalShellLauncher.Result.PairingRequired ->
                return jsonError(409, "Conflict", "pairing_required", "Wireless debugging pairing required")
            PortalShellLauncher.Result.NeedsWifi ->
                return jsonError(503, "Service Unavailable", "needs_wifi", "Wi-Fi required to start shell")
            is PortalShellLauncher.Result.Failed ->
                return jsonError(503, "Service Unavailable", "shell_start_failed", ensure.reason)
        }

        val reply = bridge.vdOpen(width = width, height = height, dpi = dpi, maxSize = maxSize)
            ?: return jsonError(503, "Service Unavailable", "shell_unreachable", "Shell server did not respond")
        if (!reply.optBoolean("ok")) {
            return mapShellError(reply)
        }
        val displayId = VirtualDisplayParsers.strictInt(reply, "displayId")
            ?.takeIf { it >= 1 }
            ?: return jsonError(502, "Bad Gateway", "invalid_shell_reply", "Missing displayId in vd_open response")

        // Automatically bind Portal's accessibility / input target to the newly opened virtual display.
        setTargetDisplay(displayId)

        val result = JSONObject()
            .put("displayId", displayId)
            .put("surfaceId", if (reply.isNull("surfaceId")) JSONObject.NULL else (reply.opt("surfaceId") ?: JSONObject.NULL))
            .put("width", reply.optInt("width", width))
            .put("height", reply.optInt("height", height))
            .put("dpi", reply.optInt("dpi", dpi))
            .put("maxSize", if (reply.isNull("maxSize")) JSONObject.NULL else (reply.opt("maxSize") ?: JSONObject.NULL))
            .put("targetDisplayId", getTargetDisplay() ?: JSONObject.NULL)
        return jsonSuccess(result)
    }

    private fun handleVdStatus(): HttpWireResponse {
        val reply = bridge.vdStatus()
        val active = reply?.optBoolean("ok") == true && reply.optBoolean("active")
        val result = JSONObject()
            .put("active", active)
            .put("shellRunning", reply != null)
            .put("displayId", if (active && !reply!!.isNull("displayId")) reply.optInt("displayId") else JSONObject.NULL)
            .put("surfaceId", if (active && !reply!!.isNull("surfaceId")) (reply.opt("surfaceId") ?: JSONObject.NULL) else JSONObject.NULL)
            .put("width", if (active && !reply!!.isNull("width")) reply.optInt("width") else JSONObject.NULL)
            .put("height", if (active && !reply!!.isNull("height")) reply.optInt("height") else JSONObject.NULL)
            .put("dpi", if (active && !reply!!.isNull("dpi")) reply.optInt("dpi") else JSONObject.NULL)
            .put("targetDisplayId", getTargetDisplay() ?: JSONObject.NULL)
        return jsonSuccess(result)
    }

    private fun handleVdLaunch(bodyText: String): HttpWireResponse {
        val params = parseRequiredJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val pkg = params.optString("packageName", "").trim()
        if (!VirtualDisplayParsers.isValidPackageName(pkg)) {
            return jsonError(400, "Bad Request", "invalid_package_name", "Invalid or missing packageName")
        }
        val reply = bridge.vdLaunchApp(pkg)
            ?: return jsonError(503, "Service Unavailable", "shell_unreachable", "Shell server is not running")
        if (!reply.optBoolean("ok")) {
            return mapShellError(reply)
        }
        val result = JSONObject()
            .put("packageName", reply.optString("packageName", pkg))
            .put("component", reply.optString("component", ""))
            .put("displayId", reply.optInt("displayId", getTargetDisplay() ?: -1))
        return jsonSuccess(result)
    }

    private fun handleVdInput(bodyText: String): HttpWireResponse {
        val params = parseRequiredJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val action = params.optString("action", "").trim()
        when (action) {
            "tap" -> {
                val x = VirtualDisplayParsers.strictInt(params, "x")
                val y = VirtualDisplayParsers.strictInt(params, "y")
                if (x == null || y == null ||
                    !VirtualDisplayParsers.isValidCoordinate(x) ||
                    !VirtualDisplayParsers.isValidCoordinate(y)
                ) {
                    return jsonError(400, "Bad Request", "invalid_input_params", "tap requires integer x, y in 0..10000")
                }
            }
            "swipe" -> {
                val x1 = VirtualDisplayParsers.strictInt(params, "x1")
                val y1 = VirtualDisplayParsers.strictInt(params, "y1")
                val x2 = VirtualDisplayParsers.strictInt(params, "x2")
                val y2 = VirtualDisplayParsers.strictInt(params, "y2")
                val durationMs = if (params.has("durationMs") && !params.isNull("durationMs")) {
                    VirtualDisplayParsers.strictInt(params, "durationMs")
                } else {
                    300
                }
                if (x1 == null || y1 == null || x2 == null || y2 == null || durationMs == null ||
                    !VirtualDisplayParsers.isValidCoordinate(x1) ||
                    !VirtualDisplayParsers.isValidCoordinate(y1) ||
                    !VirtualDisplayParsers.isValidCoordinate(x2) ||
                    !VirtualDisplayParsers.isValidCoordinate(y2) ||
                    !VirtualDisplayParsers.isValidSwipeDuration(durationMs)
                ) {
                    return jsonError(
                        400,
                        "Bad Request",
                        "invalid_input_params",
                        "swipe requires integer x1,y1,x2,y2 in 0..10000 and durationMs in 1..10000",
                    )
                }
            }
            "keyevent" -> {
                val keyCode = VirtualDisplayParsers.strictInt(params, "keyCode")
                if (keyCode == null || !VirtualDisplayParsers.isValidKeyCode(keyCode)) {
                    return jsonError(400, "Bad Request", "invalid_input_params", "keyevent requires integer keyCode in 0..1000")
                }
            }
            else -> return jsonError(400, "Bad Request", "invalid_action", "Unsupported action: '$action'")
        }

        val reply = bridge.vdInput(params)
            ?: return jsonError(503, "Service Unavailable", "shell_unreachable", "Shell server is not running")
        if (!reply.optBoolean("ok")) {
            return mapShellError(reply)
        }
        return jsonSuccess(
            JSONObject()
                .put("action", action)
                .put("displayId", reply.optInt("displayId", getTargetDisplay() ?: -1)),
        )
    }

    private fun handleVdScreenshot(): HttpWireResponse {
        val reply = bridge.vdScreenshot()
            ?: return jsonError(503, "Service Unavailable", "shell_unreachable", "Shell server is not running")
        if (!reply.optBoolean("ok")) {
            return mapShellError(reply)
        }
        val b64 = reply.optString("pngBase64", "")
        if (b64.isEmpty()) {
            return jsonError(502, "Bad Gateway", "screenshot_failed", "Shell server returned empty screenshot")
        }
        val pngBytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
        if (!VirtualDisplayParsers.hasPngMagic(pngBytes)) {
            return jsonError(502, "Bad Gateway", "invalid_png", "Shell server returned non-PNG screenshot data")
        }
        val displayId = reply.optInt("displayId", getTargetDisplay() ?: -1)
        return HttpWireResponse(
            statusCode = 200,
            reason = "OK",
            contentType = "image/png",
            body = pngBytes!!,
            extraHeaders = mapOf(
                HEADER_PA_DISPLAY_ID to displayId.toString(),
                "Cache-Control" to "no-store",
            ),
        )
    }

    private fun handleVdHandover(bodyText: String): HttpWireResponse {
        val params = parseRequiredJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val pkg = params.optString("packageName", "").trim()
        if (!VirtualDisplayParsers.isValidPackageName(pkg)) {
            return jsonError(400, "Bad Request", "invalid_package_name", "Invalid or missing packageName")
        }
        val reply = bridge.vdHandover(pkg)
            ?: return jsonError(503, "Service Unavailable", "shell_unreachable", "Shell server is not running")
        if (!reply.optBoolean("ok")) {
            return mapShellError(reply)
        }
        return jsonSuccess(
            JSONObject()
                .put("packageName", reply.optString("packageName", pkg))
                .put("fromDisplayId", reply.optInt("fromDisplayId", -1))
                .put("movedTaskIds", reply.optJSONArray("movedTaskIds") ?: JSONArray())
                .put("verified", reply.optBoolean("verified", false)),
        )
    }

    private fun handleVdClose(): HttpWireResponse {
        // Always reset TargetDisplay FIRST so accessibility/input never stay pinned to a dying display.
        setTargetDisplay(null)
        val reply = runCatching { bridge.vdClose() }.getOrNull()
        val wasActive = reply?.optBoolean("wasActive", false) ?: false
        return jsonSuccess(
            JSONObject()
                .put("closed", true)
                .put("wasActive", wasActive)
                .put("shellReachable", reply != null)
                .put("targetDisplayId", getTargetDisplay() ?: JSONObject.NULL),
        )
    }

    private fun buildShellStatusPayload(): JSONObject {
        val paired = bridge.isPaired()
        val ping = bridge.ping()
        val running = ping != null && ping.optBoolean("ok")
        return JSONObject()
            .put("paired", paired)
            .put("running", running)
            .put("uid", if (running) ping!!.optInt("uid", -1) else JSONObject.NULL)
            .put("version", if (running) ping!!.optLong("version", -1L) else JSONObject.NULL)
            .put("capabilities", if (running) (ping!!.optJSONArray("capabilities") ?: JSONArray()) else JSONArray())
            .put(
                "virtualDisplay",
                if (running && ping!!.has("virtualDisplay")) (ping.opt("virtualDisplay") ?: JSONObject.NULL) else JSONObject.NULL,
            )
    }

    private fun mapShellError(reply: JSONObject): HttpWireResponse {
        val code = reply.optString("error", "shell_error")
        val message = reply.optString("message", code)
        val (status, reason) = when (code) {
            "invalid_package_name",
            "invalid_input_params",
            "invalid_action",
            "invalid_display_config",
            "invalid_params" -> 400 to "Bad Request"
            "no_active_virtual_display",
            "no_task_on_display",
            "pairing_required" -> 409 to "Conflict"
            "surface_id_unavailable",
            "needs_wifi",
            "shell_unreachable" -> 503 to "Service Unavailable"
            else -> 502 to "Bad Gateway"
        }
        return jsonError(status, reason, code, message)
    }

    private fun parseOptionalJsonObject(bodyText: String): JSONObject? {
        val trimmed = bodyText.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun parseRequiredJsonObject(bodyText: String): JSONObject? {
        val trimmed = bodyText.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun methodNotAllowed(actual: String, expected: String): HttpWireResponse =
        jsonError(405, "Method Not Allowed", "method_not_allowed", "Expected $expected, got $actual")

    private fun jsonSuccess(result: JSONObject): HttpWireResponse {
        val body = JSONObject()
            .put("status", "success")
            .put("result", result)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return HttpWireResponse(
            statusCode = 200,
            reason = "OK",
            contentType = "application/json",
            body = body,
            extraHeaders = mapOf("Cache-Control" to "no-store"),
        )
    }

    private fun jsonError(status: Int, reason: String, code: String, message: String): HttpWireResponse {
        val body = JSONObject()
            .put("status", "error")
            .put("error", code)
            .put("message", message)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return HttpWireResponse(
            statusCode = status,
            reason = reason,
            contentType = "application/json",
            body = body,
            extraHeaders = mapOf("Cache-Control" to "no-store"),
        )
    }

    private fun jsonErrorWithPayload(
        status: Int,
        reason: String,
        code: String,
        message: String,
        result: JSONObject,
    ): HttpWireResponse {
        val body = JSONObject()
            .put("status", "error")
            .put("error", code)
            .put("message", message)
            .put("result", result)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return HttpWireResponse(
            statusCode = status,
            reason = reason,
            contentType = "application/json",
            body = body,
            extraHeaders = mapOf("Cache-Control" to "no-store"),
        )
    }

    companion object {
        const val PATH_SHELL_STATUS = "/pa/shell/status"
        const val PATH_SHELL_ENSURE = "/pa/shell/ensure"
        const val PATH_VD_OPEN = "/pa/virtual-display/open"
        const val PATH_VD_STATUS = "/pa/virtual-display/status"
        const val PATH_VD_LAUNCH = "/pa/virtual-display/launch"
        const val PATH_VD_INPUT = "/pa/virtual-display/input"
        const val PATH_VD_SCREENSHOT = "/pa/virtual-display/screenshot"
        const val PATH_VD_HANDOVER = "/pa/virtual-display/handover"
        const val PATH_VD_CLOSE = "/pa/virtual-display/close"
        const val HEADER_PA_DISPLAY_ID = "X-PA-Display-Id"
        const val MAX_BODY_BYTES = 65_536

        val ALL_PATHS = setOf(
            PATH_SHELL_STATUS,
            PATH_SHELL_ENSURE,
            PATH_VD_OPEN,
            PATH_VD_STATUS,
            PATH_VD_LAUNCH,
            PATH_VD_INPUT,
            PATH_VD_SCREENSHOT,
            PATH_VD_HANDOVER,
            PATH_VD_CLOSE,
        )

        fun matches(endpoint: String): Boolean = endpoint in ALL_PATHS
    }
}
