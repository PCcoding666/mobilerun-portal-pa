package com.mobilerun.portal.shell

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.mobilerun.portal.BuildConfig
import io.github.muntashirakon.adb.AdbPairingRequiredException
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Bootstraps [PortalShellServerMain] as `uid 2000` through the phone's own Wireless Debugging
 * daemon (`adbd`), without requiring a PC, root, or external Shizuku app.
 *
 * Uses `nohup env CLASSPATH=... app_process ... </dev/null >/dev/null 2>&1 &` instead of bare
 * `setsid` so Android 16 / HyperOS Toybox reparents the server cleanly to PID 1.
 */
object PortalShellLauncher {
    private const val TAG = "PortalShellLauncher"
    const val PROCESS_NAME = "portal_pa_shell"
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val LOOPBACK_TIMEOUT_MS = 4_000L
    private const val TCP_PORT = 5555
    private const val PREFS_NAME = "pa_shell_server"
    private const val KEY_PAIRED = "paired"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private val MAIN_CLASS_REGEX = Regex("^[A-Za-z0-9_.\$]+$")
    private val PAIRING_CODE_REGEX = Regex("^\\d{6}$")

    sealed interface Result {
        data object Running : Result
        data object PairingRequired : Result
        data object NeedsWifi : Result
        data class Failed(val reason: String) : Result
    }

    fun isPaired(context: Context): Boolean = prefs(context).getBoolean(KEY_PAIRED, false)

    fun validatePairingInputs(port: Int, code: String): String {
        require(port in 1..65535) { "配对端口无效（需在 1-65535 之间）" }
        val trimmed = code.trim()
        require(PAIRING_CODE_REGEX.matches(trimmed)) { "配对码必须为 6 位数字" }
        return trimmed
    }

    /** One-time pairing with the port + 6-digit code from Wireless Debugging. */
    fun pair(context: Context, port: Int, code: String) {
        val cleanCode = validatePairingInputs(port, code)
        prepare()
        val paired = PortalAdbManager.get(context).pair("127.0.0.1", port, cleanCode)
        check(paired) { "配对被系统拒绝，请核对端口与 6 位配对码" }
        prefs(context).edit().putBoolean(KEY_PAIRED, true).apply()
    }

    @Synchronized
    fun ensureRunning(context: Context): Result =
        launch(context).also {
            if (it != Result.Running) Log.w(TAG, "PA shell server not running: $it")
        }

    /**
     * Builds the Android 16 / HyperOS PTY-safe launch command for `libadb`'s `shell:` stream.
     *
     * Uses `trap '' HUP` + `setsid -d` (with `nohup` fallback) to detach `portal_pa_shell`
     * into a new session reparented to PID 1, then waits up to 3s for the server socket to
     * bind before letting the shell exit so `adbd` never kills the child on PTY teardown.
     */
    internal fun buildLaunchCommand(
        apkPath: String,
        mainClass: String,
        port: Int,
        token: String,
        version: Long,
        processName: String = PROCESS_NAME,
    ): String {
        require(apkPath.isNotBlank()) { "apkPath must not be blank" }
        require(MAIN_CLASS_REGEX.matches(mainClass)) { "invalid mainClass: $mainClass" }
        require(port in 1..65535) { "invalid port: $port" }
        require(token.isNotBlank()) { "token must not be blank" }
        require(processName.matches(Regex("^[A-Za-z0-9_.-]+$"))) { "invalid processName: $processName" }

        val quotedApk = shellSingleQuote(apkPath)
        val quotedToken = shellSingleQuote(token)
        val portHex = "%04X".format(port)
        val appProc = "env CLASSPATH=$quotedApk app_process /system/bin " +
            "--nice-name=$processName $mainClass $port $quotedToken $version " +
            "</dev/null >/dev/null 2>&1"
        return "trap '' HUP; pkill -f '^$processName'; sleep 0.3; " +
            "(trap '' HUP; if setsid -d true 2>/dev/null; then setsid -d $appProc & else nohup $appProc & fi); " +
            "i=0; while [ \"\$i\" -lt 30 ]; do " +
            "if grep -qi ':$portHex .* 0A ' /proc/net/tcp /proc/net/tcp6 2>/dev/null; then break; fi; " +
            "sleep 0.1; i=\$((i+1)); done"
    }

    internal fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    private fun launch(context: Context): Result {
        val client = PortalShellClient(context)
        if (client.isRunning()) return Result.Running
        if (!isPaired(context)) return Result.PairingRequired

        val adb = PortalAdbManager.get(context)
        return try {
            prepare()
            if (!adb.isConnected && !connectLoopback(adb)) {
                if (!isOnWifi(context)) return Result.NeedsWifi
                enableWirelessDebugging(context)
                if (!adb.autoConnect(context, CONNECT_TIMEOUT_MS)) {
                    return Result.Failed("无法连接本机无线调试（请确认已连接 Wi-Fi 且开启无线调试）")
                }
                switchToTcpMode(context, adb)
            }
            grantSelfPermissions(adb)
            client.exit()
            val command = buildLaunchCommand(
                apkPath = context.applicationInfo.sourceDir,
                mainClass = PortalShellServerMain::class.java.name,
                port = client.port,
                token = client.token,
                version = client.version,
            )
            shell(adb, command)
            repeat(30) {
                if (client.isRunning()) return Result.Running
                Thread.sleep(200)
            }
            Result.Failed("uid 2000 底座服务未在超时内就绪")
        } catch (e: AdbPairingRequiredException) {
            prefs(context).edit().putBoolean(KEY_PAIRED, false).apply()
            Result.PairingRequired
        } catch (e: Exception) {
            Log.e(TAG, "PA shell launch failed", e)
            runCatching { adb.disconnect() }
            Result.Failed(e.message ?: e.toString())
        }
    }

    private fun connectLoopback(adb: PortalAdbManager): Boolean =
        runCatching {
            adb.setTimeout(LOOPBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            adb.connect("127.0.0.1", TCP_PORT)
        }.onFailure { Log.i(TAG, "no adbd on 127.0.0.1:$TCP_PORT (${it.message})") }
            .getOrDefault(false)
            .also { adb.setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS) }

    private fun switchToTcpMode(context: Context, adb: PortalAdbManager) {
        runCatching { shell(adb, "", service = "tcpip:$TCP_PORT") }
            .onFailure { Log.w(TAG, "tcpip request failed", it) }
        runCatching { adb.disconnect() }
        repeat(10) {
            Thread.sleep(700)
            if (connectLoopback(adb)) {
                Log.i(TAG, "adbd switched to loopback TCP mode on $TCP_PORT")
                return
            }
        }
        Log.w(TAG, "adbd TCP mode unavailable; staying on Wireless Debugging TLS")
        enableWirelessDebugging(context)
        check(adb.isConnected || adb.autoConnect(context, CONNECT_TIMEOUT_MS)) {
            "无线调试连接中断"
        }
    }

    private fun isOnWifi(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun grantSelfPermissions(adb: PortalAdbManager) {
        shell(adb, "pm grant --user 0 ${BuildConfig.APPLICATION_ID} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
    }

    private fun enableWirelessDebugging(context: Context) {
        val granted = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return
        runCatching {
            if (Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) != 1) {
                Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, 1)
                Thread.sleep(1_500)
            }
        }.onFailure { Log.w(TAG, "could not re-enable wireless debugging", it) }
    }

    private fun shell(adb: PortalAdbManager, command: String, service: String = "shell:$command"): String {
        val output = StringBuilder()
        val stream = adb.openStream(service)
        try {
            val buffer = ByteArray(4096)
            val input = stream.openInputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.append(String(buffer, 0, n))
            }
        } catch (e: IOException) {
            if (!stream.isClosed && e.message?.contains("closed", ignoreCase = true) != true) throw e
        } finally {
            runCatching { stream.close() }
        }
        if (output.isNotBlank()) Log.i(TAG, "shell output: ${output.trim()}")
        return output.toString()
    }

    private fun prepare() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("L")
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
