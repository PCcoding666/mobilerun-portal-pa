package com.mobilerun.portal.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Automatically restores the `uid 2000` shell server after device reboot or APK update
 * (provided wireless debugging was previously paired and WRITE_SECURE_SETTINGS was granted).
 */
class PortalShellBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return
        if (!PortalShellLauncher.isPaired(context)) return

        val pending = goAsync()
        Thread({
            try {
                val result = PortalShellLauncher.ensureRunning(context)
                Log.i(TAG, "$action -> $result")
            } catch (e: Exception) {
                Log.w(TAG, "$action failed to restore PA shell", e)
            } finally {
                pending.finish()
            }
        }, "pa-shell-boot").start()
    }

    companion object {
        private const val TAG = "PortalShellBootReceiver"
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
