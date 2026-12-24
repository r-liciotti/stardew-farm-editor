package com.rliciotti.stardewfarmeditor

import android.content.Context
import android.os.Build
import android.sun.misc.BASE64Encoder
import android.sun.security.provider.X509Factory
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.TimeUnit

class AdbConnectionManager private constructor(context: Context) : AbsAdbConnectionManager() {

    private var mPrivateKey: PrivateKey
    private var mCertificate: Certificate

    init {
        api = Build.VERSION.SDK_INT
        setTimeout(8, TimeUnit.SECONDS)
        val appCtx = context.applicationContext
        val existingKey = readPrivateKey(appCtx)
        val existingCert = readCertificate(appCtx)
        if (existingKey != null && existingCert != null) {
            mPrivateKey = existingKey
            mCertificate = existingCert
        } else {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom())
            val kp = kpg.generateKeyPair()
            val publicKey = kp.public
            mPrivateKey = kp.private

            val subject = "CN=StardewFarmEditor"
            val algorithmName = "SHA512withRSA"
            val now = Date()
            val tenYears = Date(System.currentTimeMillis() + 10L * 365 * 24 * 60 * 60 * 1000)

            val extensions = CertificateExtensions().apply {
                set(
                    "SubjectKeyIdentifier",
                    SubjectKeyIdentifierExtension(KeyIdentifier(publicKey).identifier)
                )
                set("PrivateKeyUsage", PrivateKeyUsageExtension(now, tenYears))
            }
            val x500Name = X500Name(subject)
            val info = X509CertInfo().apply {
                set("version", CertificateVersion(2))
                set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
                set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algorithmName)))
                set("subject", CertificateSubjectName(x500Name))
                set("key", CertificateX509Key(publicKey))
                set("validity", CertificateValidity(now, tenYears))
                set("issuer", CertificateIssuerName(x500Name))
                set("extensions", extensions)
            }
            val cert = X509CertImpl(info)
            cert.sign(mPrivateKey, algorithmName)
            mCertificate = cert

            writePrivateKey(appCtx, mPrivateKey)
            writeCertificate(appCtx, mCertificate)
        }
    }

    override fun getPrivateKey(): PrivateKey = mPrivateKey

    override fun getCertificate(): Certificate = mCertificate

    override fun getDeviceName(): String = "StardewFarmEditor"

    companion object {
        @Volatile
        private var instance: AdbConnectionManager? = null

        @Synchronized
        fun getInstance(context: Context): AdbConnectionManager {
            return instance ?: AdbConnectionManager(context.applicationContext).also {
                instance = it
            }
        }

        private fun readCertificate(context: Context): Certificate? {
            val file = File(context.filesDir, "adb_cert.pem")
            if (!file.exists()) return null
            return try {
                FileInputStream(file).use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it)
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun writeCertificate(context: Context, cert: Certificate) {
            val file = File(context.filesDir, "adb_cert.pem")
            val encoder = BASE64Encoder()
            FileOutputStream(file).use { os ->
                os.write(X509Factory.BEGIN_CERT.toByteArray(StandardCharsets.UTF_8))
                os.write('\n'.code)
                encoder.encode(cert.encoded, os)
                os.write('\n'.code)
                os.write(X509Factory.END_CERT.toByteArray(StandardCharsets.UTF_8))
            }
        }

        private fun readPrivateKey(context: Context): PrivateKey? {
            val file = File(context.filesDir, "adb_private.key")
            if (!file.exists()) return null
            return try {
                val bytes = file.readBytes()
                val kf = KeyFactory.getInstance("RSA")
                kf.generatePrivate(PKCS8EncodedKeySpec(bytes))
            } catch (_: Exception) {
                null
            }
        }

        private fun writePrivateKey(context: Context, key: PrivateKey) {
            val file = File(context.filesDir, "adb_private.key")
            file.writeBytes(key.encoded)
        }
    }
}
