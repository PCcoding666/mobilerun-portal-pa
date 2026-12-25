package com.mobilerun.portal.shell

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Persistent RSA keypair + self-signed X.509 certificate used by [PortalAdbManager]
 * to authenticate against the device's local wireless ADB daemon (`adbd`).
 */
class AdbKeyStore(private val storageDir: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, DIR_NAME))

    private val keyFile = File(storageDir, KEY_FILE_NAME)
    private val certFile = File(storageDir, CERT_FILE_NAME)

    val privateKey: PrivateKey
    val certificate: Certificate

    init {
        storageDir.mkdirs()
        if (!keyFile.exists() || !certFile.exists()) {
            generateAndPersist()
        }
        privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        certificate = certFile.inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
    }

    private fun generateAndPersist() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val subject = X500Name("CN=$CERT_COMMON_NAME")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now),
            Date(now - TimeUnit.DAYS.toMillis(1)),
            Date(now + TimeUnit.DAYS.toMillis(365L * 30)),
            subject,
            pair.public,
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
        val cert = JcaX509CertificateConverter().getCertificate(holder)
        keyFile.writeBytes(pair.private.encoded)
        certFile.writeBytes(cert.encoded)
    }

    companion object {
        private const val DIR_NAME = "pa_adb"
        private const val KEY_FILE_NAME = "adbkey.pk8"
        private const val CERT_FILE_NAME = "adbkey.crt"
        private const val CERT_COMMON_NAME = "mobilerun-portal-pa"
    }
}
