package io.github.ahmadrun.perch

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

/** This phone's own key. It is made in Android's key store and never leaves it. */
object Identity {
    private const val NAME = "perch"
    private val store: KeyStore by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (!containsAlias(NAME)) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                initialize(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=perch")).setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotAfter(Date(4102444800000)).build())
                generateKeyPair()
            }
        }
    }
    val fingerprint: String by lazy { fingerprint(store.getCertificate(NAME).encoded) }

    fun fingerprint(cert: ByteArray) = MessageDigest.getInstance("SHA-256").digest(cert).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }

    private fun tag(secret: String, name: String, laptop: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")); doFinal("perch1|$name|$fingerprint|$laptop".toByteArray())
    }
    /** Shows the laptop that this phone read the QR code. */
    fun proof(secret: String, laptop: String) = tag(secret, "proof", laptop).hex()
    /** The six digits shown on both screens. */
    fun number(secret: String, laptop: String): String {
        val first = java.nio.ByteBuffer.wrap(tag(secret, "number", laptop)).int.toLong() and 0xffffffffL
        return "%06d".format(java.util.Locale.ROOT, first % 1_000_000)
    }

    /** A TLS 1.3 server that lets in only laptops whose certificate [allowed] accepts. */
    fun server(allowed: (String) -> Boolean): SSLServerSocketFactory {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, null) }.keyManagers
        val trust = object : X509ExtendedTrustManager() {
            private fun check(chain: Array<out X509Certificate>?) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("no certificate")
                if (!allowed(fingerprint(cert.encoded))) throw CertificateException("not a paired laptop")
            }
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = check(c)
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = check(c)
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = check(c)
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) = throw CertificateException()
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = throw CertificateException()
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = throw CertificateException()
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        return SSLContext.getInstance("TLSv1.3").apply { init(keys, arrayOf(trust), SecureRandom()) }.serverSocketFactory
    }
}
