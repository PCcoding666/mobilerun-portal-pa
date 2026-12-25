package com.mobilerun.portal.service

import android.content.ContentValues
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.mobilerun.portal.api.ApiHandler
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.call.AndroidCallPlatformBridge
import com.mobilerun.portal.call.PortalCallController
import org.json.JSONObject
import com.mobilerun.portal.config.ConfigManager
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SocketServer(
    private val apiHandler: ApiHandler,
    private val configManager: ConfigManager,
    private val actionDispatcher: ActionDispatcher,
    paShellRouter: PaShellHttpRouter? = null,
    paCallController: PortalCallController? = null,
    paShellBridge: PaShellBridge? = null,
) {
    private val resolvedShellBridge: PaShellBridge by lazy {
        paShellBridge ?: AndroidPaShellBridge(apiHandler.applicationContext)
    }
    private val paShellRouter: PaShellHttpRouter by lazy {
        paShellRouter ?: PaShellHttpRouter(resolvedShellBridge)
    }
    private val resolvedCallController: PortalCallController by lazy {
        paCallController ?: PortalCallController(AndroidCallPlatformBridge(apiHandler.applicationContext))
    }
    private val paCallRouter: PaCallHttpRouter by lazy {
        PaCallHttpRouter(resolvedCallController, resolvedShellBridge)
    }
    private val activeCallWsSessions = Collections.newSetFromMap(
        ConcurrentHashMap<PaCallWebSocketSession, Boolean>(),
    )
    private val callWsThreadCounter = AtomicInteger(0)
    companion object {
        private const val TAG = "MobilerunSocketServer"
        private const val DEFAULT_PORT = 8080
        // Request handlers run on a bounded pool that is SEPARATE from the
        // acceptor thread, so a few slow/wedged handlers can't starve accept()
        // (which would otherwise let /ping die along with /state).
        private const val HANDLER_POOL_SIZE = 8
        private const val HANDLER_QUEUE_CAPACITY = 32
        private const val CLIENT_SOCKET_TIMEOUT_MS = 15_000
        private const val ACCEPT_TIMEOUT_MS = 1_000
        private const val HTTP_STATUS_OK = 200
        private const val HTTP_REASON_OK = "OK"
        private const val HTTP_STATUS_SERVICE_UNAVAILABLE = 503
        private const val HTTP_STATUS_BAD_REQUEST = 400
        private const val HTTP_STATUS_UNAUTHORIZED = 401
        private const val AUTHORIZATION_HEADER_PREFIX = "Authorization:"
        private const val BEARER_PREFIX = "Bearer "
        private const val PRIVATE_INPUT_PATH = "/private_input"
        private const val PRIVATE_INPUT_MAX_BYTES = 32_768
        private const val POST_BODY_BUFFER_SIZE = 1024
        private const val UNAUTHORIZED = "Unauthorized"
    }

    private val traceBudget = ProbeLogBudget()
    private var serverSocket: ServerSocket? = null
    private var isRunning = AtomicBoolean(false)
    private var executorService: ExecutorService? = null
    private var acceptorThread: Thread? = null
    private var port: Int = DEFAULT_PORT

    fun start(port: Int = DEFAULT_PORT): Boolean {
        if (isRunning.get()) {
            Log.w(TAG, "Server already running on port ${this.port}")
            return true
        }

        this.port = port
        Log.i(TAG, "Starting socket server on port $port...")

        return try {
            // Bounded handler pool: bounded queue + a CallerRuns-free reject so a
            // request burst surfaces a 503 instead of growing an unbounded queue.
            executorService = java.util.concurrent.ThreadPoolExecutor(
                HANDLER_POOL_SIZE,
                HANDLER_POOL_SIZE,
                0L,
                java.util.concurrent.TimeUnit.MILLISECONDS,
                java.util.concurrent.ArrayBlockingQueue(HANDLER_QUEUE_CAPACITY),
                java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
            )
            serverSocket = ServerSocket(port).apply { soTimeout = ACCEPT_TIMEOUT_MS }
            this.port = serverSocket!!.localPort
            isRunning.set(true)

            // Accept on a DEDICATED thread, never on the handler pool, so handlers
            // can never starve the acceptor.
            acceptorThread = Thread({ acceptConnections() }, "socket-acceptor").apply {
                isDaemon = true
                start()
            }

            Log.i(TAG, "Socket server started successfully on port $port")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start socket server on port $port", e)
            isRunning.set(false)
            executorService?.shutdownNow()
            executorService = null
            false
        }
    }

    fun stop() {
        if (!isRunning.get()) return

        isRunning.set(false)

        try {
            for (session in activeCallWsSessions.toList()) {
                runCatching { session.close() }
            }
            activeCallWsSessions.clear()
            serverSocket?.close()
            acceptorThread?.interrupt()
            acceptorThread = null
            executorService?.shutdownNow()
            executorService = null
            Log.i(TAG, "Socket server stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping socket server", e)
        }
    }

    fun isRunning(): Boolean = isRunning.get()
    fun getPort(): Int = port

    private fun acceptConnections() {
        while (isRunning.get()) {
            try {
                val clientSocket = try {
                    serverSocket?.accept() ?: break
                } catch (e: java.net.SocketTimeoutException) {
                    continue // periodic wake to re-check isRunning
                }
                val receivedAt = SystemClock.elapsedRealtime()
                // Bound per-request reads so a stuck client/handler can't own a
                // worker forever.
                try { clientSocket.soTimeout = CLIENT_SOCKET_TIMEOUT_MS } catch (_: Exception) {}
                try {
                    executorService?.submit { handleClient(clientSocket, receivedAt) }
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    // Pool + queue full: fail fast with 503 instead of blocking.
                    Log.w(TAG, "handler pool saturated; rejecting request with 503")
                    try {
                        sendErrorResponse(
                            clientSocket.getOutputStream(),
                            HTTP_STATUS_SERVICE_UNAVAILABLE,
                            "Server busy",
                        )
                    } catch (_: Exception) {} finally {
                        try { clientSocket.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: SocketException) {
                if (isRunning.get()) {
                    Log.e(TAG, "Socket exception while accepting connections", e)
                }
                break
            } catch (e: Exception) {
                Log.e(TAG, "Error accepting connection", e)
            }
        }
    }

    private fun handleClient(clientSocket: Socket, receivedAt: Long) {
        val workerAt = SystemClock.elapsedRealtime()
        var closeSocket = true
        try {
            val inputStream = BufferedInputStream(clientSocket.getInputStream())
            val outputStream = clientSocket.getOutputStream()

            val requestLine = readHttpHeaderLine(inputStream) ?: return

            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                return
            }

            val method = parts[0]
            val path = parts[1]
            val privateInput = path.substringBefore('?') == PRIVATE_INPUT_PATH

            var authToken: String? = null
            var bearer: String? = null
            var authHeaders = 0
            var requestIdHeaders = 0
            var requestId: String? = null
            var lengthHeaders = 0
            var transferEncoding = false
            var upgradeHeader: String? = null
            var connectionHeader: String? = null
            var wsKeyHeader: String? = null
            var wsVersionHeader: String? = null

            // Consume headers
            var line = readHttpHeaderLine(inputStream)
            var contentLength = 0

            while (!line.isNullOrEmpty()) {
                if (line.startsWith(AUTHORIZATION_HEADER_PREFIX, ignoreCase = true)) {
                    val value = line.substring(AUTHORIZATION_HEADER_PREFIX.length).trim()
                    authToken = value.removePrefix(BEARER_PREFIX).trim()
                    bearer = value.takeIf { it.startsWith(BEARER_PREFIX, ignoreCase = true) }
                        ?.substring(BEARER_PREFIX.length)?.trim()
                    authHeaders++
                } else if (line.startsWith("X-Request-ID:", ignoreCase = true)) {
                    requestIdHeaders++
                    if (line.length <= 64) requestId = line.substringAfter(':').trim()
                } else if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substring(15).trim().toIntOrNull() ?: 0
                    lengthHeaders++
                } else if (line.startsWith("Transfer-Encoding:", ignoreCase = true)) {
                    transferEncoding = true
                } else if (line.startsWith("Upgrade:", ignoreCase = true)) {
                    upgradeHeader = line.substringAfter(':').trim()
                } else if (line.startsWith("Connection:", ignoreCase = true)) {
                    connectionHeader = line.substringAfter(':').trim()
                } else if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                    wsKeyHeader = line.substringAfter(':').trim()
                } else if (line.startsWith("Sec-WebSocket-Version:", ignoreCase = true)) {
                    wsVersionHeader = line.substringAfter(':').trim()
                }
                line = readHttpHeaderLine(inputStream)
            }

            if (privateInput) {
                val token = configManager.authToken
                if (authHeaders != 1 || bearer.isNullOrEmpty() || token.isEmpty() ||
                    !MessageDigest.isEqual(bearer.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) {
                    sendErrorResponse(outputStream, HTTP_STATUS_UNAUTHORIZED, UNAUTHORIZED)
                    return
                }
                if (path != PRIVATE_INPUT_PATH || method != "POST" || lengthHeaders != 1 || transferEncoding) {
                    sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                    return
                }
                handlePrivateInput(inputStream, outputStream, contentLength)
                return
            }

            // Keep the existing unauthenticated liveness probe.
            val endpoint = path.substringBefore('?')
            val expectedToken = configManager.authToken
            if ((path != "/ping" && authToken != expectedToken) ||
                (endpoint == "/device_status" && (authHeaders != 1 || expectedToken.isEmpty()))) {
                sendErrorResponse(outputStream, HTTP_STATUS_UNAUTHORIZED, UNAUTHORIZED)
                return
            }
            if (endpoint == LiveState.PATH) {
                if (authHeaders != 1 || bearer.isNullOrEmpty() || bearer != expectedToken) {
                    sendErrorResponse(outputStream, HTTP_STATUS_UNAUTHORIZED, UNAUTHORIZED)
                    return
                }
                val display = LiveState.display(path)
                if (display == null || method != "GET" || transferEncoding || contentLength != 0) {
                    sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                    return
                }
                sendLiveState(outputStream, display)
                return
            }
            if (PaCallHttpRouter.matchesWs(endpoint)) {
                if (!hasStrictBearerAuth(authHeaders, bearer, expectedToken)) {
                    sendErrorResponse(outputStream, HTTP_STATUS_UNAUTHORIZED, UNAUTHORIZED)
                    return
                }
                val validUpgrade = method == "GET" &&
                    upgradeHeader.equals("websocket", ignoreCase = true) &&
                    connectionHeader?.split(",")?.any { it.trim().equals("upgrade", ignoreCase = true) } == true &&
                    !wsKeyHeader.isNullOrBlank() &&
                    (wsVersionHeader == null || wsVersionHeader == "13")
                if (!validUpgrade) {
                    sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                    return
                }
                Rfc6455WebSocketConnection.writeHandshakeResponse(outputStream, wsKeyHeader!!)
                try {
                    clientSocket.soTimeout = 0
                    clientSocket.tcpNoDelay = true
                } catch (_: Exception) {}
                val wsConn = Rfc6455WebSocketConnection(inputStream, outputStream)
                val session = PaCallWebSocketSession(
                    socket = clientSocket,
                    ws = wsConn,
                    controller = resolvedCallController,
                    shellBridge = resolvedShellBridge,
                    onClosed = { activeCallWsSessions.remove(it) },
                )
                activeCallWsSessions.add(session)
                closeSocket = false
                Thread(
                    { session.runSession() },
                    "pa-call-ws-${callWsThreadCounter.incrementAndGet()}",
                ).apply {
                    isDaemon = true
                    start()
                }
                return
            }
            if (PaShellHttpRouter.matches(endpoint) || PaCallHttpRouter.matchesHttp(endpoint)) {
                if (!hasStrictBearerAuth(authHeaders, bearer, expectedToken)) {
                    sendErrorResponse(outputStream, HTTP_STATUS_UNAUTHORIZED, UNAUTHORIZED)
                    return
                }
                if (transferEncoding || lengthHeaders > 1 || contentLength < 0 ||
                    contentLength > PaShellHttpRouter.MAX_BODY_BYTES
                ) {
                    sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                    return
                }
                if (method == "GET" && contentLength != 0) {
                    sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                    return
                }
                val bodyText = if (contentLength > 0) {
                    readRequestBody(inputStream, contentLength)
                        ?: run {
                            sendErrorResponse(outputStream, HTTP_STATUS_BAD_REQUEST, "Bad Request")
                            return
                        }
                } else {
                    ""
                }
                val response = if (PaCallHttpRouter.matchesHttp(endpoint)) {
                    paCallRouter.handle(method, endpoint, bodyText)
                } else {
                    paShellRouter.handle(method, endpoint, bodyText)
                }
                sendWireResponse(outputStream, response)
                return
            }
            when (method) {
                "GET" -> {
                    val trace = ProbeTrace.create(
                        endpoint, requestId.takeIf { requestIdHeaders == 1 }, expectedToken, authToken,
                        receivedAt, workerAt, SystemClock.elapsedRealtime(), traceBudget,
                    )
                    try {
                        if (trace?.logEnabled == true) Log.i(TAG, trace.startLine())
                        handleGetRequest(path, outputStream, trace)
                    } finally {
                        if (trace?.logEnabled == true) Log.i(TAG, trace.finishLine(SystemClock.elapsedRealtime()))
                    }
                }
                "POST" -> {
                    handlePostRequest(path, inputStream, outputStream, contentLength)
                }
                else -> sendHttpResponse(
                    outputStream,
                    ApiResponse.Error("Method not allowed: $method").toJson(),
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling client", e)
        } finally {
            if (closeSocket) {
                try {
                    clientSocket.close()
                } catch (_: Exception) {}
            }
        }
    }

    private fun hasStrictBearerAuth(authHeaders: Int, bearer: String?, expectedToken: String): Boolean {
        if (authHeaders != 1 || bearer.isNullOrEmpty() || expectedToken.isEmpty()) return false
        return MessageDigest.isEqual(
            bearer.toByteArray(Charsets.UTF_8),
            expectedToken.toByteArray(Charsets.UTF_8),
        )
    }

    private fun readHttpHeaderLine(input: InputStream, maxLength: Int = 8192): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length >= maxLength) return null
            sb.append(b.toChar())
        }
    }

    private fun handlePrivateInput(input: InputStream, outputStream: OutputStream, contentLength: Int) {
        // The private bridge escapes Unicode, so characters and wire bytes have equal lengths.
        // Do not pass this body or its decoder errors to the shared dispatcher or logger.
        val response = try {
            require(contentLength in 1..PRIVATE_INPUT_MAX_BYTES)
            val body = ByteArray(contentLength)
            try {
                var read = 0
                while (read < body.size) {
                    val n = input.read(body, read, body.size - read)
                    require(n > 0)
                    read += n
                }
                require(body.all { (it.toInt() and 0xFF) < 128 })
                PrivateInputEndpoint.handle(JSONObject(String(body, Charsets.US_ASCII)))
            } finally {
                body.fill(0)
            }
        } catch (_: Exception) {
            JSONObject().put("status", "manual")
        }
        sendHttpResponse(outputStream, response.toString())
    }

    private fun handleGetRequest(path: String, outputStream: OutputStream, trace: ProbeTrace?) {
        try {
            // Special handling for legacy endpoints that map to dispatcher
            // This project reuses dispatcher for everything now
            // Dispatcher expects "method" name, we have path.
            // Dispatcher handles /action/ prefix or raw names.
            // Legacy GETs like /state need to be mapped.

            // TODO test it because Dispatcher is designed for RPC (method + params).
            // Legacy GETs don't fit perfectly. 
            // I need Binary only for handling for /screenshot.
            val response = when {
                path.startsWith("/screenshot") -> {
                    val hideOverlay = if (path.contains("?")) {
                        !path.contains("hideOverlay=false")
                    } else true
                    val params = JSONObject()
                    params.put("hideOverlay", hideOverlay)
                    actionDispatcher.dispatch("screenshot", params, ActionDispatcher.Origin.HTTP)
                }
                path.startsWith("/clipboard/get") -> {
                    actionDispatcher.dispatch("clipboard/get", JSONObject(), ActionDispatcher.Origin.HTTP)
                }
                // Fallback to legacy logic for other endpoints for now
                // or map them to dispatcher if possible

                // The legacy logic
                path.startsWith("/ping") -> apiHandler.ping()
                path.startsWith("/a11y_tree_full") -> apiHandler.getTreeFull(parseFilterParam(path))
                path.startsWith("/a11y_tree") -> apiHandler.getTree()
                path.startsWith("/state_full") -> apiHandler.getStateFull(parseFilterParam(path))
                path.startsWith("/state") -> apiHandler.getState()
                path.substringBefore('?') == "/device_status" -> apiHandler.getDeviceStatus()
                path.startsWith("/phone_state") -> apiHandler.getPhoneState()
                path.startsWith("/version") -> apiHandler.getVersion()
                path.startsWith("/packages") -> apiHandler.getPackages()
                else -> ApiResponse.Error("Unknown endpoint: $path")
            }

            if (response is ApiResponse.Binary) {
                sendBinaryResponse(outputStream, response.data, "image/png")
            } else {
                sendHttpResponse(outputStream, response.toJson(), trace)
            }
        } catch (e: Exception) {
            sendHttpResponse(
                outputStream,
                ApiResponse.Error("Internal server error: ${e.message}").toJson(),
                trace,
            )
        }
    }

    private fun handlePostRequest(
        path: String,
        input: InputStream,
        outputStream: OutputStream,
        contentLength: Int,
    ) {
        try {
            val postData = if (contentLength > 0) {
                readRequestBody(input, contentLength).orEmpty()
            } else {
                ""
            }

            // Convert ContentValues to JSONObject for Dispatcher
            val values = parsePostData(postData)
            val params = JSONObject()
            values.keySet().forEach { key ->
                val value = values.get(key)
                params.put(key, value)
            }

            val response = actionDispatcher.dispatch(path, params, ActionDispatcher.Origin.HTTP)

            if (response is ApiResponse.Binary) {
                sendBinaryResponse(outputStream, response.data, "application/octet-stream")
            } else {
                sendHttpResponse(outputStream, response.toJson())
            }
        } catch (e: Exception) {
            sendHttpResponse(
                outputStream,
                ApiResponse.Error("Internal server error: ${e.message}").toJson(),
            )
        }
    }

    // TODO put in consts
    private fun sendBinaryResponse(
        outputStream: OutputStream,
        data: ByteArray,
        contentType: String,
    ) {
        try {
            val headers = "HTTP/1.1 $HTTP_STATUS_OK $HTTP_REASON_OK\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Length: ${data.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
            outputStream.write(headers.toByteArray(Charsets.UTF_8))
            outputStream.write(data)
            outputStream.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error sending Binary response", e)
        }
    }

    private fun parsePostData(data: String): ContentValues {
        val values = ContentValues()
        if (data.isBlank()) return values

        try {
            if (data.trim().startsWith("{")) {
                val json = JSONObject(data)
                json.keys().forEach { key ->
                    val value = json.get(key)
                    when (value) {
                        is String -> values.put(key, value)
                        is Int -> values.put(key, value)
                        is Boolean -> values.put(key, value)
                        else -> values.put(key, value.toString())
                    }
                }
            } else {
                data.split("&").forEach { pair ->
                    val parts = pair.split("=", limit = 2)
                    if (parts.size == 2) {
                        val key = Uri.decode(parts[0])
                        val value = Uri.decode(parts[1])
                        val intValue = value.toIntOrNull()
                        if (intValue != null) {
                            values.put(key, intValue)
                        } else {
                            when (value.lowercase()) {
                                "true" -> values.put(key, true)
                                "false" -> values.put(key, false)
                                else -> values.put(key, value)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing POST data", e)
        }
        return values
    }

    private fun parseFilterParam(path: String): Boolean {
        if (!path.contains("?")) return true
        val queryString = path.substringAfter("?")
        return !queryString.contains("filter=false")
    }

    private fun sendLiveState(out: OutputStream, display: Int) {
        val session = com.mobilerun.portal.core.TargetDisplay.session
        val start = SystemClock.elapsedRealtime()
        val result = apiHandler.liveState(display)
        val read = SystemClock.elapsedRealtime()
        val json = result.toJson()
        val serialized = SystemClock.elapsedRealtime()
        val bytes = LiveState.encode(json)
        val encoded = SystemClock.elapsedRealtime()
        if (session !== com.mobilerun.portal.core.TargetDisplay.session) {
            sendErrorResponse(out, 409, "Display changed")
            return
        }
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json\r\nContent-Encoding: gzip\r\n" +
            "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\n" +
            "X-PA-Read-Ms: ${read-start}\r\nX-PA-Json-Ms: ${serialized-read}\r\n" +
            "X-PA-Gzip-Ms: ${encoded-serialized}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sendHttpResponse(outputStream: OutputStream, response: String, trace: ProbeTrace? = null) {
        try {
            val responseBytes = response.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $HTTP_STATUS_OK $HTTP_REASON_OK\r\n" +
                    (trace?.responseHeaders(SystemClock.elapsedRealtime()) ?: "") +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${responseBytes.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
            outputStream.write(headers.toByteArray(Charsets.UTF_8))
            outputStream.write(responseBytes)
            outputStream.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error sending HTTP response", e)
        }
    }

    private fun readRequestBody(input: InputStream, contentLength: Int): String? {
        val bytes = ByteArray(contentLength)
        var total = 0
        while (total < contentLength) {
            val n = input.read(bytes, total, contentLength - total)
            if (n <= 0) return null
            total += n
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun sendWireResponse(outputStream: OutputStream, response: HttpWireResponse) {
        try {
            val headerBuilder = StringBuilder()
                .append("HTTP/1.1 ").append(response.statusCode).append(' ').append(response.reason).append("\r\n")
                .append("Content-Type: ").append(response.contentType).append("\r\n")
                .append("Content-Length: ").append(response.body.size).append("\r\n")
            for ((name, value) in response.extraHeaders) {
                headerBuilder.append(name).append(": ").append(value).append("\r\n")
            }
            headerBuilder.append("Connection: close\r\n\r\n")
            outputStream.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
            outputStream.write(response.body)
            outputStream.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error sending PA shell HTTP response", e)
        }
    }

    private fun sendErrorResponse(outputStream: OutputStream, code: Int, message: String) {
        // Implementation similar to previous, but maybe using ApiResponse if possible, 
        // though this is for protocol-level errors (400, 500)
        try {
            val errorResponse = ApiResponse.Error(message).toJson()
            val responseBytes = errorResponse.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $code $message\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${responseBytes.size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
            outputStream.write(headers.toByteArray(Charsets.UTF_8))
            outputStream.write(responseBytes)
            outputStream.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error sending error response", e)
        }
    }
}
