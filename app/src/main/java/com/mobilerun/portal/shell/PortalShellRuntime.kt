package com.mobilerun.portal.shell

import android.annotation.TargetApi
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.os.Process

/**
 * Installs a synthetic `com.android.shell` (`uid 2000`) Application/Context inside `app_process`.
 * Required for system services (such as M3 call-audio APIs) that check package/UID attribution.
 */
internal object PortalShellRuntime {
    private const val SHELL_PACKAGE = "com.android.shell"

    fun install(): Context {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val atClass = Class.forName("android.app.ActivityThread")
        var thread = atClass.getMethod("currentActivityThread").invoke(null)
        if (thread == null) {
            thread = atClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            atClass.field("sCurrentActivityThread").set(null, thread)
            atClass.field("mSystemThread").setBoolean(thread, true)
        }
        val systemContext = atClass.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        val shellContext = ShellContext(systemContext)

        if (atClass.getMethod("currentApplication").invoke(null) == null) {
            if (atClass.field("mBoundApplication").get(thread) == null) {
                val bindClass = Class.forName("android.app.ActivityThread\$AppBindData")
                val bind = bindClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                bindClass.field("appInfo").set(
                    bind,
                    ApplicationInfo().apply { packageName = SHELL_PACKAGE },
                )
                atClass.field("mBoundApplication").set(thread, bind)
            }
            val app = Application()
            ContextWrapper::class.java.field("mBase").set(app, shellContext)
            atClass.field("mInitialApplication").set(thread, app)
        }
        return shellContext
    }

    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }

    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PACKAGE

        override fun getOpPackageName(): String = SHELL_PACKAGE

        @TargetApi(Build.VERSION_CODES.S)
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.SHELL_UID).setPackageName(SHELL_PACKAGE).build()

        override fun getApplicationContext(): Context = this
    }
}
