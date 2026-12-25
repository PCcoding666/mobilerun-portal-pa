package com.mobilerun.portal.shell

import android.content.Context
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64

/**
 * App-side TCP loopback client for the `uid 2000` [PortalShellServerMain] control channel.
 * Call off the main thread.
 */
class PortalShellClient internal constructor(
    val port: Int,
    val version: Long,
    private val tokenProvider: () -> String,
    private val expectedUid: Int? = SHELL_UID,
    private val host: String = LOOPBACK_HOST,
) {
    constructor(context: Context, port: Int = DEFAULT_PORT) : this(
        port = port,
        version = resolvePackageVersion(context),
        tokenProvider = { loadOrCreateToken(context) },
        expectedUid = SHELL_UID,
    )

    val token: String
        get() = tokenProvider()

    /**
     * Queries the shell server. Returns the response only when the server is alive,
     * matches our APK [version], and (when [expectedUid] is set) runs as `uid 2000`.
     */
    fun ping(): JSONObject? =
        request(JSONObject().put("op", "ping"), readTimeoutMs = 3_000)
            ?.takeIf { reply ->
                reply.optBoolean("ok") &&
                    reply.optLong("version", -1L) == version &&
                    (expectedUid == null || reply.optInt("uid", -1) == expectedUid)
            }

    fun isRunning(): Boolean = ping() != null

    fun exit(): JSONObject? = request(JSONObject().put("op", "exit"), readTimeoutMs = 3_000)

    fun vdOpen(
        width: Int = LocalVirtualDisplayManager.DEFAULT_WIDTH,
        height: Int = LocalVirtualDisplayManager.DEFAULT_HEIGHT,
        dpi: Int = LocalVirtualDisplayManager.DEFAULT_DPI,
        maxSize: Int? = null,
    ): JSONObject? {
        val body = JSONObject()
            .put("op", "vd_open")
            .put("width", width)
            .put("height", height)
            .put("dpi", dpi)
        if (maxSize != null) body.put("maxSize", maxSize)
        return request(body, readTimeoutMs = 30_000)
    }

    fun vdStatus(): JSONObject? =
        request(JSONObject().put("op", "vd_status"), readTimeoutMs = 5_000)

    fun vdLaunchApp(packageName: String): JSONObject? =
        request(
            JSONObject()
                .put("op", "vd_launch_app")
                .put("packageName", packageName),
            readTimeoutMs = 15_000,
        )

    fun vdInput(params: JSONObject): JSONObject? {
        val body = JSONObject(params.toString()).put("op", "vd_input")
        return request(body, readTimeoutMs = 15_000)
    }

    fun vdScreenshot(): JSONObject? =
        request(JSONObject().put("op", "vd_screenshot"), readTimeoutMs = 20_000)

    fun vdHandover(packageName: String): JSONObject? =
        request(
            JSONObject()
                .put("op", "vd_handover")
                .put("packageName", packageName),
            readTimeoutMs = 15_000,
        )

    fun vdClose(): JSONObject? =
        request(JSONObject().put("op", "vd_close"), readTimeoutMs = 15_000)

    fun callAudioStart(): JSONObject? =
        request(JSONObject().put("op", CallAudioCommandHandler.OP_START), readTimeoutMs = 10_000)

    fun callAudioStop(): JSONObject? =
        request(JSONObject().put("op", CallAudioCommandHandler.OP_STOP), readTimeoutMs = 10_000)

    fun callAudioStatus(): JSONObject? =
        request(JSONObject().put("op", CallAudioCommandHandler.OP_STATUS), readTimeoutMs = 5_000)

    fun request(body: JSONObject, readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS): JSONObject? =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = readTimeoutMs
                val payload = JSONObject(body.toString()).put("token", token)
                val writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                writer.write(payload.toString())
                writer.newLine()
                writer.flush()
                socket.getInputStream()
                    .bufferedReader(Charsets.UTF_8)
                    .readLine()
                    ?.let(::JSONObject)
            }
        }.getOrNull()

    companion object {
        const val DEFAULT_PORT = 47_812
        const val SHELL_UID = 2000
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val CONNECT_TIMEOUT_MS = 1_500
        private const val DEFAULT_READ_TIMEOUT_MS = 10_000
        private const val PREFS_NAME = "pa_shell_server"
        private const val KEY_TOKEN = "token"

        private fun resolvePackageVersion(context: Context): Long =
            runCatching {
                context.applicationContext.packageManager
                    .getPackageInfo(context.packageName, 0)
                    .lastUpdateTime
            }.getOrDefault(0L)

        private fun loadOrCreateToken(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }?.let { return it }
            val generated = ByteArray(24)
                .also(SecureRandom()::nextBytes)
                .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
            prefs.edit().putString(KEY_TOKEN, generated).apply()
            return generated
        }
    }
}
