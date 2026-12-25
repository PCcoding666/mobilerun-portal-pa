package com.mobilerun.portal.service

import com.mobilerun.portal.call.CallActionResult
import com.mobilerun.portal.call.PortalCallController
import com.mobilerun.portal.shell.CallAudioCommandHandler
import org.json.JSONObject

/**
 * HTTP router for the `/pa/call/...` endpoints introduced in `0.7.28-pa5`.
 * All callers MUST pass strict single-header `Authorization: Bearer <AUTH_TOKEN>` verification
 * in [SocketServer] before reaching this router.
 */
class PaCallHttpRouter(
    private val controller: PortalCallController,
    private val shellBridge: PaShellBridge,
) {
    fun handle(method: String, endpoint: String, bodyText: String): HttpWireResponse {
        return when (endpoint) {
            PATH_CALL_STATUS -> {
                if (method != "GET") return methodNotAllowed(method, "GET")
                handleStatus()
            }
            PATH_CALL_PLACE -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handlePlace(bodyText)
            }
            PATH_CALL_ANSWER -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleAnswer(bodyText)
            }
            PATH_CALL_HANGUP -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleHangup(bodyText)
            }
            PATH_CALL_DTMF -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleDtmf(bodyText)
            }
            PATH_CALL_REJECT -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleReject(bodyText)
            }
            PATH_CALL_HOLD -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleHold(bodyText)
            }
            PATH_CALL_UNHOLD -> {
                if (method != "POST") return methodNotAllowed(method, "POST")
                handleUnhold(bodyText)
            }
            else -> jsonError(404, "Not Found", "unknown_endpoint", "Unknown PA call endpoint: $endpoint")
        }
    }

    private fun handleStatus(): HttpWireResponse {
        val ping = runCatching { shellBridge.ping() }.getOrNull()
        val shellRunning = ping != null && ping.optBoolean("ok")
        val callAudioReady = shellRunning && hasCallAudioCapability(ping)
        return jsonSuccess(controller.status(shellRunning = shellRunning, callAudioReady = callAudioReady))
    }

    private fun handlePlace(bodyText: String): HttpWireResponse {
        val params = parseRequiredJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val to = params.optString("to", "")
        val silent = if (params.has("silent") && !params.isNull("silent")) {
            val raw = params.get("silent")
            if (raw !is Boolean) {
                return jsonError(400, "Bad Request", "invalid_params", "silent must be a boolean")
            }
            raw
        } else {
            true
        }
        return toWireResponse(controller.place(to = to, silent = silent))
    }

    private fun handleAnswer(bodyText: String): HttpWireResponse {
        val params = parseOptionalJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val callId = params.optString("callId", "").takeIf { it.isNotBlank() }
        val silent = if (params.has("silent") && !params.isNull("silent")) {
            val raw = params.get("silent")
            if (raw !is Boolean) {
                return jsonError(400, "Bad Request", "invalid_params", "silent must be a boolean")
            }
            raw
        } else {
            null
        }
        return toWireResponse(controller.answer(callId = callId, silent = silent))
    }

    private fun handleHangup(bodyText: String): HttpWireResponse {
        val params = parseOptionalJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val callId = params.optString("callId", "").takeIf { it.isNotBlank() }
        val result = controller.hangup(callId = callId)
        if (result is CallActionResult.Success) {
            runCatching { shellBridge.callAudioStop() }
        }
        return toWireResponse(result)
    }

    private fun handleReject(bodyText: String): HttpWireResponse {
        val params = parseOptionalJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val callId = params.optString("callId", "").takeIf { it.isNotBlank() }
        val result = controller.reject(callId = callId)
        if (result is CallActionResult.Success) {
            runCatching { shellBridge.callAudioStop() }
        }
        return toWireResponse(result)
    }

    private fun handleHold(bodyText: String): HttpWireResponse {
        val params = parseOptionalJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val callId = params.optString("callId", "").takeIf { it.isNotBlank() }
        return toWireResponse(controller.hold(callId = callId))
    }

    private fun handleUnhold(bodyText: String): HttpWireResponse {
        val params = parseOptionalJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val callId = params.optString("callId", "").takeIf { it.isNotBlank() }
        return toWireResponse(controller.unhold(callId = callId))
    }

    private fun handleDtmf(bodyText: String): HttpWireResponse {
        val params = parseRequiredJsonObject(bodyText)
            ?: return jsonError(400, "Bad Request", "invalid_json", "Request body must be a JSON object")
        val digits = params.optString("digits", "")
        val callId = params.optString("callId", "").takeIf { it.isNotBlank() }
        return toWireResponse(controller.dtmf(digits = digits, callId = callId))
    }

    private fun toWireResponse(result: CallActionResult): HttpWireResponse = when (result) {
        is CallActionResult.Success -> jsonSuccess(result.payload)
        is CallActionResult.Error -> jsonError(
            status = result.httpStatus,
            reason = reasonForStatus(result.httpStatus),
            code = result.code,
            message = result.message,
        )
    }

    private fun hasCallAudioCapability(ping: JSONObject?): Boolean {
        val caps = ping?.optJSONArray("capabilities") ?: return false
        for (i in 0 until caps.length()) {
            if (caps.optString(i) == CallAudioCommandHandler.CAPABILITY) return true
        }
        return false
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

    private fun reasonForStatus(status: Int): String = when (status) {
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        const val PATH_CALL_STATUS = "/pa/call/status"
        const val PATH_CALL_PLACE = "/pa/call/place"
        const val PATH_CALL_ANSWER = "/pa/call/answer"
        const val PATH_CALL_HANGUP = "/pa/call/hangup"
        const val PATH_CALL_DTMF = "/pa/call/dtmf"
        const val PATH_CALL_REJECT = "/pa/call/reject"
        const val PATH_CALL_HOLD = "/pa/call/hold"
        const val PATH_CALL_UNHOLD = "/pa/call/unhold"
        const val PATH_CALL_WS = "/pa/call/ws"

        val HTTP_PATHS = setOf(
            PATH_CALL_STATUS,
            PATH_CALL_PLACE,
            PATH_CALL_ANSWER,
            PATH_CALL_HANGUP,
            PATH_CALL_DTMF,
            PATH_CALL_REJECT,
            PATH_CALL_HOLD,
            PATH_CALL_UNHOLD,
        )

        fun matchesHttp(endpoint: String): Boolean = endpoint in HTTP_PATHS

        fun matchesWs(endpoint: String): Boolean = endpoint == PATH_CALL_WS
    }
}
