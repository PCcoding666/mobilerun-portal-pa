package com.mobilerun.portal.shell

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate

/**
 * Local wireless-ADB connection manager backed by [AdbKeyStore].
 * The phone remembers this key after one-time wireless debugging pairing.
 */
class PortalAdbManager private constructor(context: Context) : AbsAdbConnectionManager() {
    private val keyStore = AdbKeyStore(context.applicationContext)

    init {
        api = Build.VERSION.SDK_INT
    }

    override fun getPrivateKey(): PrivateKey = keyStore.privateKey

    override fun getCertificate(): Certificate = keyStore.certificate

    override fun getDeviceName(): String = DEVICE_NAME

    companion object {
        private const val DEVICE_NAME = "mobilerun-portal-pa"

        @Volatile
        private var instance: PortalAdbManager? = null

        fun get(context: Context): PortalAdbManager =
            instance ?: synchronized(this) {
                instance ?: PortalAdbManager(context.applicationContext).also { instance = it }
            }
    }
}
