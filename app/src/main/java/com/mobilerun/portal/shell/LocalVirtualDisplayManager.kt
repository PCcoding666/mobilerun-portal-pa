package com.mobilerun.portal.shell

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Manages a local scrcpy-backed virtual display directly inside the `uid 2000` shell server,
 * eliminating any dependency on a PC running `adb` / `scrcpy`.
 *
 * Security invariants:
 * - Every subprocess command (`app_process`, `cmd`, `am`, `input`, `screencap`, `dumpsys`) is
 *   invoked via `ProcessBuilder(List<String>)` argument arrays — never via `sh -c` concatenation.
 * - Package names, coordinates, swipe durations, key codes, and display dimensions are strictly
 *   validated before execution.
 * - Bundled `scrcpy-server` is verified by SHA-256 before copying to a one-time run jar.
 */
class LocalVirtualDisplayManager(
    private val apkPath: String? = null,
    private val workDir: File = File(DEFAULT_WORK_DIR),
    private val assetProvider: ScrcpyAssetProvider = ApkScrcpyAssetProvider(apkPath),
    private val processRunner: ProcessRunner = SystemProcessRunner(),
    private val socketConnector: ScrcpySocketConnector = AndroidLocalSocketConnector(),
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    private val openTimeoutMs: Long = DEFAULT_OPEN_TIMEOUT_MS,
) {
    data class CommandResult(val exitCode: Int, val stdout: ByteArray) {
        val stdoutText: String
            get() = String(stdout, Charsets.UTF_8)
    }

    interface ManagedProcess {
        val isAlive: Boolean
        fun readLogSnapshot(): String
        fun stop(graceMs: Long = 3_000L)
    }

    interface ProcessRunner {
        fun exec(args: List<String>, timeoutMs: Long = 15_000L): CommandResult
        fun spawn(args: List<String>, env: Map<String, String> = emptyMap()): ManagedProcess
    }

    interface ScrcpySocketConnector {
        /**
         * Attempts to connect to `localabstract:scrcpy_<scid>`, reads the 1-byte dummy byte,
         * and starts a daemon thread to drain & discard the video stream until closed.
         * Returns a [Closeable] handle on success, or null if the server isn't listening yet.
         */
        fun connectAndDrain(scid: String): Closeable?
    }

    interface ScrcpyAssetProvider {
        fun loadMeta(): VirtualDisplayParsers.ScrcpyAssetMeta
        fun openServerStream(): InputStream
    }

    private data class ActiveSession(
        val process: ManagedProcess,
        val drainHandle: Closeable,
        val runJar: File,
        val scid: String,
        val displayId: Int,
        @Volatile var surfaceId: Long?,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val maxSize: Int?,
    )

    private val lock = Any()
    private val random = SecureRandom()

    @Volatile
    private var activeSession: ActiveSession? = null

    fun open(
        width: Int = DEFAULT_WIDTH,
        height: Int = DEFAULT_HEIGHT,
        dpi: Int = DEFAULT_DPI,
        maxSize: Int? = null,
    ): JSONObject = synchronized(lock) {
        if (!VirtualDisplayParsers.isValidDisplayConfig(width, height, dpi, maxSize)) {
            return errorJson("invalid_display_config", "Invalid virtual display dimensions: ${width}x${height}/$dpi")
        }

        // Clean up any previous display before creating a fresh one.
        closeLocked()

        val (version, keepJar) = try {
            ensureVerifiedKeepJar()
        } catch (e: Exception) {
            return errorJson("scrcpy_asset_unavailable", e.message ?: e.toString())
        }

        val scid = "%08x".format(random.nextInt(0x7fffffff - 1) + 1)
        val runJar = File(workDir, "pa-portal-scrcpy-$scid.jar")
        var process: ManagedProcess? = null
        var drainHandle: Closeable? = null

        try {
            keepJar.copyTo(runJar, overwrite = true)
            val args = buildScrcpyArgs(version, scid, width, height, dpi, maxSize)
            process = processRunner.spawn(args, env = mapOf("CLASSPATH" to runJar.absolutePath))

            val deadline = System.currentTimeMillis() + openTimeoutMs
            var displayId: Int? = null
            while (System.currentTimeMillis() < deadline && process.isAlive) {
                if (drainHandle == null) {
                    drainHandle = socketConnector.connectAndDrain(scid)
                } else {
                    displayId = VirtualDisplayParsers.parseNewDisplayId(process.readLogSnapshot())
                    if (displayId != null) break
                }
                sleepMs(80L)
            }

            if (drainHandle == null || displayId == null) {
                cleanupTransient(process, drainHandle, runJar)
                return errorJson("virtual_display_open_failed", "scrcpy-server did not publish a virtual display id")
            }

            val surfaceId = resolveSurfaceIdWithRetry()
            activeSession = ActiveSession(
                process = process,
                drainHandle = drainHandle,
                runJar = runJar,
                scid = scid,
                displayId = displayId,
                surfaceId = surfaceId,
                width = width,
                height = height,
                dpi = dpi,
                maxSize = maxSize,
            )

            JSONObject()
                .put("ok", true)
                .put("displayId", displayId)
                .put("surfaceId", surfaceId ?: JSONObject.NULL)
                .put("width", width)
                .put("height", height)
                .put("dpi", dpi)
                .put("maxSize", maxSize ?: JSONObject.NULL)
        } catch (e: Exception) {
            cleanupTransient(process, drainHandle, runJar)
            errorJson("virtual_display_open_failed", e.message ?: e.toString())
        }
    }

    fun status(): JSONObject = synchronized(lock) {
        val session = activeLiveSessionLocked()
        if (session == null) {
            return JSONObject()
                .put("ok", true)
                .put("active", false)
                .put("displayId", JSONObject.NULL)
                .put("surfaceId", JSONObject.NULL)
                .put("width", JSONObject.NULL)
                .put("height", JSONObject.NULL)
                .put("dpi", JSONObject.NULL)
                .put("maxSize", JSONObject.NULL)
        }
        JSONObject()
            .put("ok", true)
            .put("active", true)
            .put("displayId", session.displayId)
            .put("surfaceId", session.surfaceId ?: JSONObject.NULL)
            .put("width", session.width)
            .put("height", session.height)
            .put("dpi", session.dpi)
            .put("maxSize", session.maxSize ?: JSONObject.NULL)
    }

    fun launchApp(packageName: String?): JSONObject = synchronized(lock) {
        if (!VirtualDisplayParsers.isValidPackageName(packageName)) {
            return errorJson("invalid_package_name", "Invalid packageName")
        }
        val pkg = packageName!!
        val session = activeLiveSessionLocked()
            ?: return errorJson("no_active_virtual_display", "No active virtual display")

        val resolveResult = runCatching {
            processRunner.exec(listOf("cmd", "package", "resolve-activity", "--brief", pkg), timeoutMs = 10_000L)
        }.getOrElse {
            return errorJson("resolve_activity_failed", it.message ?: it.toString())
        }
        if (resolveResult.exitCode != 0) {
            return errorJson("resolve_activity_failed", "Failed to resolve launch activity for $pkg")
        }
        val component = VirtualDisplayParsers.parseResolvedComponent(resolveResult.stdoutText)
            ?: return errorJson("resolve_activity_failed", "No launchable component found for $pkg")

        val startResult = runCatching {
            processRunner.exec(
                listOf("am", "start", "--display", session.displayId.toString(), "-n", component),
                timeoutMs = 15_000L,
            )
        }.getOrElse {
            return errorJson("launch_app_failed", it.message ?: it.toString())
        }
        if (startResult.exitCode != 0 || startResult.stdoutText.contains("Error")) {
            return errorJson("launch_app_failed", startResult.stdoutText.trim().ifEmpty { "am start failed" })
        }

        JSONObject()
            .put("ok", true)
            .put("packageName", pkg)
            .put("component", component)
            .put("displayId", session.displayId)
    }

    fun input(request: JSONObject): JSONObject = synchronized(lock) {
        val session = activeLiveSessionLocked()
            ?: return errorJson("no_active_virtual_display", "No active virtual display")
        if (session.displayId < 1) {
            return errorJson("invalid_display_id", "Virtual displayId must be >= 1")
        }

        val action = request.optString("action", "").trim()
        val args = when (action) {
            "tap" -> {
                val x = VirtualDisplayParsers.strictInt(request, "x")
                val y = VirtualDisplayParsers.strictInt(request, "y")
                if (x == null || y == null ||
                    !VirtualDisplayParsers.isValidCoordinate(x) ||
                    !VirtualDisplayParsers.isValidCoordinate(y)
                ) {
                    return errorJson("invalid_input_params", "tap requires integer coordinates x, y in 0..10000")
                }
                listOf("input", "-d", session.displayId.toString(), "tap", x.toString(), y.toString())
            }
            "swipe" -> {
                val x1 = VirtualDisplayParsers.strictInt(request, "x1")
                val y1 = VirtualDisplayParsers.strictInt(request, "y1")
                val x2 = VirtualDisplayParsers.strictInt(request, "x2")
                val y2 = VirtualDisplayParsers.strictInt(request, "y2")
                val durationMs = if (request.has("durationMs") && !request.isNull("durationMs")) {
                    VirtualDisplayParsers.strictInt(request, "durationMs")
                } else {
                    DEFAULT_SWIPE_DURATION_MS
                }
                if (x1 == null || y1 == null || x2 == null || y2 == null || durationMs == null ||
                    !VirtualDisplayParsers.isValidCoordinate(x1) ||
                    !VirtualDisplayParsers.isValidCoordinate(y1) ||
                    !VirtualDisplayParsers.isValidCoordinate(x2) ||
                    !VirtualDisplayParsers.isValidCoordinate(y2) ||
                    !VirtualDisplayParsers.isValidSwipeDuration(durationMs)
                ) {
                    return errorJson(
                        "invalid_input_params",
                        "swipe requires integer x1,y1,x2,y2 in 0..10000 and durationMs in 1..10000",
                    )
                }
                listOf(
                    "input", "-d", session.displayId.toString(),
                    "swipe",
                    x1.toString(), y1.toString(),
                    x2.toString(), y2.toString(),
                    durationMs.toString(),
                )
            }
            "keyevent" -> {
                val keyCode = VirtualDisplayParsers.strictInt(request, "keyCode")
                if (keyCode == null || !VirtualDisplayParsers.isValidKeyCode(keyCode)) {
                    return errorJson("invalid_input_params", "keyevent requires integer keyCode in 0..1000")
                }
                listOf("input", "-d", session.displayId.toString(), "keyevent", keyCode.toString())
            }
            else -> return errorJson("invalid_action", "Unsupported input action: '$action'")
        }

        val result = runCatching {
            processRunner.exec(args, timeoutMs = 15_000L)
        }.getOrElse {
            return errorJson("input_failed", it.message ?: it.toString())
        }
        if (result.exitCode != 0) {
            return errorJson("input_failed", result.stdoutText.trim().ifEmpty { "input command failed" })
        }

        JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("displayId", session.displayId)
    }

    fun screenshot(): JSONObject = synchronized(lock) {
        val session = activeLiveSessionLocked()
            ?: return errorJson("no_active_virtual_display", "No active virtual display")
        val surfaceId = session.surfaceId ?: resolveSurfaceIdWithRetry().also { session.surfaceId = it }
            ?: return errorJson("surface_id_unavailable", "Unable to resolve SurfaceFlinger display id for scrcpy")

        val result = runCatching {
            processRunner.exec(listOf("screencap", "-p", "-d", surfaceId.toString()), timeoutMs = 15_000L)
        }.getOrElse {
            return errorJson("screenshot_failed", it.message ?: it.toString())
        }
        if (result.exitCode != 0 || !VirtualDisplayParsers.hasPngMagic(result.stdout)) {
            return errorJson("screenshot_failed", "screencap did not return valid PNG data")
        }

        JSONObject()
            .put("ok", true)
            .put("displayId", session.displayId)
            .put("surfaceId", surfaceId)
            .put("byteLength", result.stdout.size)
            .put("pngBase64", Base64.getEncoder().encodeToString(result.stdout))
    }

    fun handover(packageName: String?): JSONObject = synchronized(lock) {
        if (!VirtualDisplayParsers.isValidPackageName(packageName)) {
            return errorJson("invalid_package_name", "Invalid packageName")
        }
        val pkg = packageName!!
        val session = activeLiveSessionLocked()
            ?: return errorJson("no_active_virtual_display", "No active virtual display")

        val before = runCatching {
            processRunner.exec(listOf("am", "stack", "list"), timeoutMs = 10_000L)
        }.getOrElse {
            return errorJson("handover_failed", it.message ?: it.toString())
        }
        if (before.exitCode != 0) {
            return errorJson("handover_failed", "am stack list failed")
        }

        val tasks = VirtualDisplayParsers.parseRootTasks(before.stdoutText, session.displayId, pkg)
        if (tasks.isEmpty()) {
            return errorJson("no_task_on_display", "No root task for $pkg on display ${session.displayId}")
        }

        for (taskId in tasks) {
            val moveResult = runCatching {
                processRunner.exec(listOf("am", "display", "move-stack", taskId.toString(), "0"), timeoutMs = 10_000L)
            }.getOrElse {
                return errorJson("handover_failed", it.message ?: it.toString())
            }
            if (moveResult.exitCode != 0) {
                return errorJson("handover_failed", "Failed to move task $taskId to display 0")
            }
        }

        val verified = runCatching {
            val after = processRunner.exec(listOf("am", "stack", "list"), timeoutMs = 10_000L)
            val mainTasks = VirtualDisplayParsers.parseRootTasks(after.stdoutText, 0, pkg)
            after.exitCode == 0 && tasks.all { it in mainTasks }
        }.getOrDefault(false)

        JSONObject()
            .put("ok", true)
            .put("packageName", pkg)
            .put("fromDisplayId", session.displayId)
            .put("movedTaskIds", JSONArray(tasks))
            .put("verified", verified)
    }

    fun close(): JSONObject = synchronized(lock) {
        val hadSession = closeLocked()
        JSONObject()
            .put("ok", true)
            .put("closed", true)
            .put("wasActive", hadSession)
    }

    private fun closeLocked(): Boolean {
        val session = activeSession ?: return false
        activeSession = null
        cleanupTransient(session.process, session.drainHandle, session.runJar)
        return true
    }

    private fun activeLiveSessionLocked(): ActiveSession? {
        val session = activeSession ?: return null
        if (!session.process.isAlive) {
            closeLocked()
            return null
        }
        return session
    }

    private fun cleanupTransient(process: ManagedProcess?, drainHandle: Closeable?, runJar: File?) {
        runCatching { drainHandle?.close() }
        runCatching { process?.stop(3_000L) }
        runCatching {
            if (runJar != null && runJar.exists()) {
                runJar.delete()
            }
        }
    }

    private fun resolveSurfaceIdWithRetry(): Long? {
        repeat(10) { attempt ->
            val out = runCatching {
                processRunner.exec(listOf("dumpsys", "SurfaceFlinger", "--display-id"), timeoutMs = 5_000L)
            }.getOrNull()
            if (out != null && out.exitCode == 0) {
                val parsed = VirtualDisplayParsers.parseScrcpySurfaceId(out.stdoutText)
                if (parsed != null) return parsed
            }
            if (attempt < 9) sleepMs(100L)
        }
        return null
    }

    internal fun ensureVerifiedKeepJar(): Pair<String, File> {
        val meta = assetProvider.loadMeta()
        workDir.mkdirs()
        val keepJar = File(workDir, "pa-portal-scrcpy-${meta.version}.keep")
        if (keepJar.isFile && sha256Hex(keepJar) == meta.sha256) {
            return meta.version to keepJar
        }
        val tmp = File(workDir, "pa-portal-scrcpy-${meta.version}.tmp")
        try {
            assetProvider.openServerStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            val actualHash = sha256Hex(tmp)
            check(actualHash == meta.sha256) {
                "scrcpy-server SHA-256 mismatch: expected ${meta.sha256}, got $actualHash"
            }
            if (keepJar.exists()) keepJar.delete()
            if (!tmp.renameTo(keepJar)) {
                tmp.copyTo(keepJar, overwrite = true)
                tmp.delete()
            }
            keepJar.setReadable(true, false)
            return meta.version to keepJar
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun errorJson(code: String, message: String): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("error", code)
            .put("message", message)

    companion object {
        const val DEFAULT_WIDTH = 610
        const val DEFAULT_HEIGHT = 1356
        const val DEFAULT_DPI = 240
        private const val DEFAULT_SWIPE_DURATION_MS = 300
        private const val DEFAULT_WORK_DIR = "/data/local/tmp"
        private const val DEFAULT_OPEN_TIMEOUT_MS = 20_000L
        const val ASSET_SERVER_PATH = "assets/pa/scrcpy-server"
        const val ASSET_VERSION_PATH = "assets/pa/scrcpy-version.txt"

        internal fun buildScrcpyArgs(
            version: String,
            scid: String,
            width: Int,
            height: Int,
            dpi: Int,
            maxSize: Int?,
        ): List<String> {
            val args = mutableListOf(
                "app_process",
                "/",
                "com.genymobile.scrcpy.Server",
                version,
                "scid=$scid",
                "log_level=info",
                "video=true",
                "audio=false",
                "control=false",
                "tunnel_forward=true",
                "new_display=${width}x${height}/$dpi",
                "max_fps=1",
                "video_bit_rate=50000",
                "send_device_meta=false",
                "send_frame_meta=false",
                "send_dummy_byte=true",
                "power_on=false",
                "cleanup=true",
                "display_ime_policy=hide",
            )
            if (maxSize != null) {
                args.add("max_size=$maxSize")
            }
            return args
        }

        internal fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16_384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Extracts `assets/pa/scrcpy-server` and `assets/pa/scrcpy-version.txt` directly from the running
 * APK zip (which is already world-readable by `uid 2000` via `CLASSPATH=<apk>`).
 */
class ApkScrcpyAssetProvider(private val apkPath: String?) : LocalVirtualDisplayManager.ScrcpyAssetProvider {
    private fun resolveApkFile(): File {
        val candidate = apkPath?.takeIf { it.isNotBlank() }
            ?: System.getProperty("java.class.path")?.split(File.pathSeparator)?.firstOrNull { it.endsWith(".apk") }
            ?: error("Unable to locate Portal APK path for scrcpy-server asset")
        val file = File(candidate)
        check(file.isFile) { "Portal APK not found at $candidate" }
        return file
    }

    override fun loadMeta(): VirtualDisplayParsers.ScrcpyAssetMeta {
        ZipFile(resolveApkFile()).use { zip ->
            val entry = zip.getEntry(LocalVirtualDisplayManager.ASSET_VERSION_PATH)
                ?: error("Missing ${LocalVirtualDisplayManager.ASSET_VERSION_PATH} in APK")
            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            return VirtualDisplayParsers.parseScrcpyVersionMeta(text)
                ?: error("Invalid ${LocalVirtualDisplayManager.ASSET_VERSION_PATH}")
        }
    }

    override fun openServerStream(): InputStream {
        val zip = ZipFile(resolveApkFile())
        val entry = zip.getEntry(LocalVirtualDisplayManager.ASSET_SERVER_PATH)
        if (entry == null) {
            zip.close()
            error("Missing ${LocalVirtualDisplayManager.ASSET_SERVER_PATH} in APK")
        }
        val raw = zip.getInputStream(entry)
        return object : InputStream() {
            override fun read(): Int = raw.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raw.read(b, off, len)
            override fun close() {
                runCatching { raw.close() }
                runCatching { zip.close() }
            }
        }
    }
}

class SystemProcessRunner : LocalVirtualDisplayManager.ProcessRunner {
    override fun exec(args: List<String>, timeoutMs: Long): LocalVirtualDisplayManager.CommandResult {
        val process = ProcessBuilder(args).start()
        val stdoutBuffer = ByteArrayOutputStream()
        val readerThread = Thread({
            runCatching {
                process.inputStream.use { input ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        stdoutBuffer.write(buf, 0, n)
                    }
                }
            }
        }, "pa-vd-stdout").apply { isDaemon = true; start() }
        val stderrDrainer = Thread({
            runCatching { process.errorStream.use { it.readBytes() } }
        }, "pa-vd-stderr").apply { isDaemon = true; start() }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(1_000L, TimeUnit.MILLISECONDS)
            error("Command timed out: ${args.firstOrNull()}")
        }
        readerThread.join(2_000L)
        stderrDrainer.join(500L)
        return LocalVirtualDisplayManager.CommandResult(process.exitValue(), stdoutBuffer.toByteArray())
    }

    override fun spawn(
        args: List<String>,
        env: Map<String, String>,
    ): LocalVirtualDisplayManager.ManagedProcess {
        val builder = ProcessBuilder(args).redirectErrorStream(true)
        if (env.isNotEmpty()) builder.environment().putAll(env)
        val process = builder.start()
        val logBuffer = StringBuilder()
        val reader = Thread({
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        synchronized(logBuffer) {
                            if (logBuffer.length < 64_000) {
                                logBuffer.append(line).append('\n')
                            }
                        }
                    }
                }
            }
        }, "pa-scrcpy-log").apply { isDaemon = true; start() }

        return object : LocalVirtualDisplayManager.ManagedProcess {
            override val isAlive: Boolean
                get() = process.isAlive

            override fun readLogSnapshot(): String = synchronized(logBuffer) { logBuffer.toString() }

            override fun stop(graceMs: Long) {
                if (process.isAlive) {
                    process.destroy()
                    if (!process.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(1_000L, TimeUnit.MILLISECONDS)
                    }
                }
                reader.interrupt()
            }
        }
    }
}

class AndroidLocalSocketConnector : LocalVirtualDisplayManager.ScrcpySocketConnector {
    override fun connectAndDrain(scid: String): Closeable? {
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress("scrcpy_$scid", LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 3_000
            val input = socket.inputStream
            val dummy = input.read()
            if (dummy < 0) {
                runCatching { socket.close() }
                return null
            }
            socket.soTimeout = 0
            val drainThread = Thread({
                val buf = ByteArray(65_536)
                runCatching {
                    while (!Thread.currentThread().isInterrupted) {
                        val n = input.read(buf)
                        if (n < 0) break
                    }
                }
            }, "pa-scrcpy-drain-$scid").apply {
                isDaemon = true
                start()
            }
            Closeable {
                drainThread.interrupt()
                runCatching { socket.shutdownInput() }
                runCatching { socket.close() }
            }
        } catch (_: Exception) {
            runCatching { socket.close() }
            null
        }
    }
}
