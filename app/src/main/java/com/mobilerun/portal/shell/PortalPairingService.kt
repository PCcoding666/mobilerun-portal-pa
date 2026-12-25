package com.mobilerun.portal.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.muntashirakon.adb.android.AdbMdns
import java.util.concurrent.Executors

/**
 * Pure-JVM state machine for [PortalPairingService].
 *
 * Prevents the OpenLine re-entry bug where calling begin() while mDNS is already active
 * and [pairingPort] has been discovered would overwrite the "Enter code" notification
 * with the static waiting prompt and never re-emit the code prompt.
 */
internal class PairingSessionState {
    enum class BeginAction {
        START_MDNS_SHOW_WAITING,
        KEEP_MDNS_SHOW_WAITING,
        KEEP_MDNS_SHOW_CODE_PROMPT,
        RESTART_MDNS_SHOW_WAITING,
    }

    @Volatile
    var pairingPort: Int = -1
        private set

    @Volatile
    var mdnsActive: Boolean = false
        private set

    @Synchronized
    fun onBegin(forceRestart: Boolean = false): BeginAction {
        if (forceRestart) {
            pairingPort = -1
            mdnsActive = true
            return BeginAction.RESTART_MDNS_SHOW_WAITING
        }
        if (mdnsActive) {
            return if (pairingPort > 0) {
                BeginAction.KEEP_MDNS_SHOW_CODE_PROMPT
            } else {
                BeginAction.KEEP_MDNS_SHOW_WAITING
            }
        }
        mdnsActive = true
        return BeginAction.START_MDNS_SHOW_WAITING
    }

    @Synchronized
    fun onPortDiscovered(port: Int): Boolean {
        if (port !in 1..65535 || port == pairingPort) return false
        pairingPort = port
        return true
    }

    @Synchronized
    fun onStopped() {
        pairingPort = -1
        mdnsActive = false
    }
}

/**
 * Foreground service that discovers the Android Wireless Debugging TLS pairing port over mDNS
 * and collects the 6-digit pairing code through an inline notification reply so the user never
 * has to leave the system pairing dialog.
 *
 * Includes HyperOS-specific fixes:
 * 1. Re-entering begin() while a pairing port is already discovered preserves and re-posts the
 *    "Enter code" action notification instead of reverting to a static status notice.
 * 2. Bilingual prompt explicitly instructs Xiaomi/HyperOS users to expand the notification with
 *    a two-finger pull-down (or switch to native notification style / use the manual port+code
 *    fallback in Portal Settings).
 */
class PortalPairingService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val sessionState = PairingSessionState()
    private var mdns: AdbMdns? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_CODE)
                    ?.toString()
                    ?.trim()
                if (!code.isNullOrEmpty()) {
                    pairWith(code)
                }
            }
            ACTION_STOP -> stopSelf()
            else -> begin(forceRestart = intent?.getBooleanExtra(EXTRA_FORCE_RESTART, false) == true)
        }
        return START_NOT_STICKY
    }

    private fun begin(forceRestart: Boolean) {
        createChannel()
        val action = sessionState.onBegin(forceRestart)
        val notification = when (action) {
            PairingSessionState.BeginAction.KEEP_MDNS_SHOW_CODE_PROMPT ->
                codePrompt(sessionState.pairingPort)
            else -> waitingStatus()
        }
        startForegroundCompat(notification)

        when (action) {
            PairingSessionState.BeginAction.KEEP_MDNS_SHOW_CODE_PROMPT,
            PairingSessionState.BeginAction.KEEP_MDNS_SHOW_WAITING -> return
            PairingSessionState.BeginAction.RESTART_MDNS_SHOW_WAITING -> {
                runCatching { mdns?.stop() }
                mdns = null
                startMdns()
            }
            PairingSessionState.BeginAction.START_MDNS_SHOW_WAITING -> {
                if (mdns == null) startMdns()
            }
        }
    }

    private fun startMdns() {
        mdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { _, port ->
            if (!sessionState.onPortDiscovered(port)) return@AdbMdns
            notify(codePrompt(port))
        }.also(AdbMdns::start)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun pairWith(code: String) {
        val port = sessionState.pairingPort
        if (port <= 0) {
            notify(status("尚未发现无线调试配对端口，请保持系统「使用配对码配对设备」弹窗打开。"))
            return
        }
        notify(status("正在配对无线调试 (127.0.0.1:$port)…"))
        worker.execute {
            val message = try {
                PortalShellLauncher.pair(this, port, code)
                notify(status("配对成功，正在启动 uid 2000 底座服务…"))
                when (val result = PortalShellLauncher.ensureRunning(this)) {
                    PortalShellLauncher.Result.Running ->
                        "PA Shell (uid 2000) 已就绪，可关闭系统设置。"
                    PortalShellLauncher.Result.PairingRequired ->
                        "配对未被系统接受，请重新获取配对码再试。"
                    PortalShellLauncher.Result.NeedsWifi ->
                        "配对已保存，请连接 Wi-Fi 后启动底座服务。"
                    is PortalShellLauncher.Result.Failed ->
                        "配对成功，但启动底座失败：${result.reason}"
                }
            } catch (e: Exception) {
                "配对失败：${e.message ?: e}。请核对 6 位配对码或在 Portal 设置页使用手动配对。"
            }
            sendBroadcast(
                Intent(ACTION_SHELL_STATE_CHANGED).setPackage(packageName),
            )
            notify(status(message, done = true))
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }

    override fun onTimeout(startId: Int) {
        notify(status("配对已超时，请返回 Portal 重新点击「无线调试配对」或使用手动配对。", done = true))
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { mdns?.stop() }
        mdns = null
        sessionState.onStopped()
        worker.shutdown()
        super.onDestroy()
    }

    private fun waitingStatus(): Notification =
        status(
            "请打开「设置 → 开发者选项 → 无线调试 → 使用配对码配对设备」。" +
                "Open Settings > Developer options > Wireless debugging > Pair device with pairing code. " +
                HYPEROS_HINT,
        )

    private fun codePrompt(port: Int): Notification {
        val input = RemoteInput.Builder(KEY_CODE)
            .setLabel("输入 6 位配对码 / 6-digit pairing code")
            .build()
        val reply = PendingIntent.getService(
            this,
            1,
            Intent(this, PortalPairingService::class.java).setAction(ACTION_CODE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val action = Notification.Action.Builder(null, "Enter code", reply)
            .addRemoteInput(input)
            .build()
        val text = "已发现配对端口 $port，点击「Enter code」输入 6 位配对码。" +
            "Pairing service found on port $port. Tap \"Enter code\" and enter the 6-digit code. " +
            HYPEROS_HINT
        return builder(title = "PA 无线调试配对 (端口 $port)", text = text)
            .setOngoing(true)
            .addAction(action)
            .build()
    }

    private fun status(text: String, done: Boolean = false): Notification =
        builder(title = "PA 免电脑虚拟屏配对", text = text)
            .setOngoing(!done)
            .setAutoCancel(done)
            .build()

    private fun builder(title: String, text: String) = Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setOnlyAlertOnce(false)

    private fun notify(notification: Notification) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "PA Shell 无线调试配对", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    companion object {
        private const val CHANNEL_ID = "pa_shell_pairing"
        private const val NOTIFICATION_ID = 7101
        private const val KEY_CODE = "code"
        private const val ACTION_CODE = "com.mobilerun.portal.action.PA_PAIRING_CODE"
        private const val ACTION_STOP = "com.mobilerun.portal.action.PA_PAIRING_STOP"
        private const val EXTRA_FORCE_RESTART = "force_restart"
        const val ACTION_SHELL_STATE_CHANGED = "com.mobilerun.portal.action.PA_SHELL_STATE_CHANGED"

        internal const val HYPEROS_HINT =
            "若未看到 Enter code 按钮，小米/HyperOS 请用双指下拉该通知展开（或在系统设置切换原生通知样式，也可返回 App 手动输入端口+配对码）。"

        fun start(context: Context, forceRestart: Boolean = false) {
            val intent = Intent(context, PortalPairingService::class.java)
                .putExtra(EXTRA_FORCE_RESTART, forceRestart)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, PortalPairingService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
