package com.mobilerun.portal.shell

import android.content.Context
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Loopback-only (`127.0.0.1`) authenticated JSON-line control server running inside `uid 2000`.
 *
 * Separated from [PortalShellServerMain.main] so JVM unit tests can exercise real TCP loopback
 * authentication, command dispatch, `vd_*` lifecycle, and M3 handler extensibility cleanly.
 */
class PortalShellServer(
    port: Int,
    private val token: String,
    private val version: Long,
    private val registry: ShellCommandRegistry,
    private val uidProvider: () -> Int = { Process.myUid() },
    private val onExitRequested: () -> Unit = { exitProcess(0) },
) : Closeable {
    private val serverSocket = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(false)
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pa-shell-worker").apply { isDaemon = true }
    }
    private var acceptThread: Thread? = null

    val boundPort: Int
        get() = serverSocket.localPort

    fun startAsync() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread({ acceptLoop() }, "pa-shell-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun serveForever() {
        if (!running.compareAndSet(false, true)) return
        acceptLoop()
    }

    private fun acceptLoop() {
        while (running.get()) {
            val client = try {
                serverSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            workers.execute { serveClient(client) }
        }
    }

    private fun serveClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = CLIENT_TIMEOUT_MS
            val reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
            val writer = s.getOutputStream().bufferedWriter(Charsets.UTF_8)
            var shouldExit = false

            val reply = runCatching {
                val rawLine = reader.readLine() ?: return
                val request = JSONObject(rawLine)
                val suppliedToken = request.optString("token", "")
                if (!isAuthorized(suppliedToken)) {
                    JSONObject().put("ok", false).put("error", "unauthorized")
                } else {
                    val op = request.optString("op", "")
                    if (op == "exit") {
                        shouldExit = true
                        JSONObject().put("ok", true).put("exiting", true)
                    } else {
                        dispatchAuthorized(op, request)
                    }
                }
            }.getOrElse { err ->
                JSONObject()
                    .put("ok", false)
                    .put("error", "internal_error")
                    .put("message", err.message ?: err.toString())
            }

            runCatching {
                writer.write(reply.toString())
                writer.newLine()
                writer.flush()
            }

            if (shouldExit) {
                Thread({
                    runCatching { Thread.sleep(100L) }
                    close()
                    onExitRequested()
                }, "pa-shell-exit").start()
            }
        }
    }

    private fun isAuthorized(suppliedToken: String): Boolean {
        if (token.isEmpty() || suppliedToken.isEmpty()) return false
        return MessageDigest.isEqual(
            suppliedToken.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8),
        )
    }

    internal fun dispatchAuthorized(op: String, request: JSONObject): JSONObject {
        if (op == "ping") {
            val reply = JSONObject()
                .put("ok", true)
                .put("uid", uidProvider())
                .put("version", version)
                .put("capabilities", JSONArray(registry.capabilities()))
            for ((key, value) in registry.collectStatus()) {
                reply.put(key, value)
            }
            return reply
        }
        return registry.dispatch(op, request)
            ?: JSONObject().put("ok", false).put("error", "unknown_op").put("op", op)
    }

    override fun close() {
        val wasRunning = running.getAndSet(false)
        runCatching { registry.shutdownAll() }
        runCatching { serverSocket.close() }
        if (wasRunning) {
            acceptThread?.interrupt()
            workers.shutdownNow()
        }
    }

    companion object {
        private const val CLIENT_TIMEOUT_MS = 30_000
    }
}

/**
 * `uid 2000` process entry point started by [PortalShellLauncher]:
 *   nohup env CLASSPATH='<apk>' app_process /system/bin --nice-name=portal_pa_shell \
 *     com.mobilerun.portal.shell.PortalShellServerMain <port> '<token>' <version>
 */
object PortalShellServerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull() ?: exitWith("missing or invalid port")
        val token = args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: exitWith("missing token")
        val version = args.getOrNull(2)?.toLongOrNull() ?: 0L

        val shellContext = runCatching { PortalShellRuntime.install() }.getOrNull()
        val apkPath = resolveApkPath()
        val registry = createRegistry(shellContext, apkPath)

        val server = try {
            PortalShellServer(
                port = port,
                token = token,
                version = version,
                registry = registry,
            )
        } catch (e: Exception) {
            registry.shutdownAll()
            exitWith("cannot bind 127.0.0.1:$port: $e")
        }

        Runtime.getRuntime().addShutdownHook(
            Thread({ server.close() }, "pa-shell-shutdown-hook"),
        )
        server.serveForever()
    }

    /**
     * Central module registration hook.
     * Both virtual display and call-audio share this single `uid 2000` shell server process.
     */
    internal fun createRegistry(
        shellContext: Context?,
        apkPath: String?,
    ): ShellCommandRegistry {
        val registry = ShellCommandRegistry()
        registry.register(VirtualDisplayCommandHandler(LocalVirtualDisplayManager(apkPath = apkPath)))
        registry.register(CallAudioCommandHandler(PortalCallAudioEngine(shellContext = shellContext)))
        return registry
    }

    private fun resolveApkPath(): String? {
        val fromCodeSource = runCatching {
            PortalShellServerMain::class.java.protectionDomain?.codeSource?.location?.path
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (fromCodeSource != null) return fromCodeSource
        return System.getProperty("java.class.path")
            ?.split(java.io.File.pathSeparator)
            ?.firstOrNull { it.endsWith(".apk") }
    }

    private fun exitWith(message: String): Nothing {
        System.err.println("[PortalShellServerMain] $message")
        exitProcess(1)
    }
}
