package com.mobileftp.util

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import javax.security.auth.x500.X500Principal

/** Creates and persists an app-private self-signed certificate for explicit FTPS. */
object FtpsIdentityStore {
    private const val STORE_FILE = "ftps-identity.p12"
    private const val STORE_PASSWORD = "mobileftp-internal-keystore"
    private const val ALIAS = "mobileftp-server"

    @Synchronized
    fun ensure(context: Context): File {
        val file = File(context.filesDir, STORE_FILE)
        if (file.exists()) return file

        val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
        keyPairGenerator.initialize(2048, SecureRandom())
        val keyPair = keyPairGenerator.generateKeyPair()
        val now = System.currentTimeMillis()
        val subject = X500Name("CN=MobileFTP Android")
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger(159, SecureRandom()).abs().add(BigInteger.ONE),
            Date(now - 60_000L),
            Date(now + 10L * 365 * 24 * 60 * 60 * 1000),
            subject,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certificate = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        certificate.checkValidity(Date())
        certificate.verify(keyPair.public)

        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, STORE_PASSWORD.toCharArray())
        keyStore.setKeyEntry(ALIAS, keyPair.private, STORE_PASSWORD.toCharArray(), arrayOf(certificate))
        file.outputStream().use { keyStore.store(it, STORE_PASSWORD.toCharArray()) }
        return file
    }

    @Synchronized
    fun sha256Fingerprint(context: Context): String {
        val file = ensure(context)
        val keyStore = KeyStore.getInstance("PKCS12")
        file.inputStream().use { keyStore.load(it, STORE_PASSWORD.toCharArray()) }
        val certificate = keyStore.getCertificate(ALIAS)
        return MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString(":") { byte -> "%02X".format(byte) }
    }

    fun password(): String = STORE_PASSWORD
}
