package io.github.hypercar.webcast

import java.math.BigInteger
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.security.auth.x500.X500Principal
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.x509.X509V3CertificateGenerator

internal class BrowserAccess(
    val host: String,
    val port: Int,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    val authority = "$host:$port"
    private val random = SecureRandom()
    val pin = (10000000 + random.nextInt(90000000)).toString()
    private val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
    private var failures = 0
    private var blockedUntil: Long? = null

    @Synchronized fun authenticate(candidate: String): String? {
        val time = now()
        if (blockedUntil?.let { time < it } == true) return null
        if (!WebCastJson.pinEquals(pin, candidate)) {
            if (++failures >= 5) {
                blockedUntil = time + 30_000
                failures = 0
            }
            return null
        }
        failures = 0
        return token
    }

    fun accepts(origin: String?, protocol: String?): Boolean =
        origin == "https://$authority" && WebCastJson.pinEquals("cast.$token", protocol.orEmpty())

    companion object {
        fun addresses(): List<String> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && it.name.startsWithLanPrefix() }
            .flatMap { it.inetAddresses.toList().filterIsInstance<Inet4Address>() }
            .filter { it.isSiteLocalAddress }.map { it.hostAddress!! }.distinct()

        private fun String.startsWithLanPrefix() =
            listOf("wlan", "swlan", "wifi", "ap", "softap", "eth", "br_").any { startsWith(it) }
    }
}

/** Per-run identity. No provider changes or application-wide trust configuration. */
internal class BrowserTls(val factory: SSLServerSocketFactory, val fingerprint: String) {
    companion object {
        @Suppress("DEPRECATION")
        fun create(host: String): BrowserTls {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Principal("CN=HyperCar")
            val time = System.currentTimeMillis()
            val cert = X509V3CertificateGenerator().apply {
                setSerialNumber(BigInteger(128, SecureRandom()).add(BigInteger.ONE))
                setIssuerDN(name)
                setSubjectDN(name)
                setNotBefore(Date(time - 300_000L))
                setNotAfter(Date(time + 86_400_000L))
                setPublicKey(pair.public)
                setSignatureAlgorithm("SHA256withRSA")
                addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.iPAddress, host)))
            }.generate(pair.private)
            val password = CharArray(0)
            val store = KeyStore.getInstance("PKCS12").apply {
                load(null)
                setKeyEntry("cast", pair.private, password, arrayOf(cert))
            }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
            val context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            val sha = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }
            return BrowserTls(context.serverSocketFactory, sha)
        }
    }
}
