package com.pocketcloud.shared

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin ECDSA P-256 self-signed X.509 v3 certificate generator & TLS pinning helper.
 * Zero external dependencies — works identically on JVM 17/21 and Android 8–15 (API 26+).
 */
object TlsCertManager {

    data class TlsIdentity(
        val privateKeyDer: ByteArray,
        val certificateDer: ByteArray,
        val certificate: X509Certificate,
        val sha256Fingerprint: String
    )

    data class ClientTlsConfig(
        val sslSocketFactory: SSLSocketFactory,
        val trustManager: X509TrustManager,
        val hostnameVerifier: HostnameVerifier
    )

    private val secureRandom = SecureRandom()

    fun generateIdentity(commonName: String = "PocketCloud Server"): TlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp: KeyPair = kpg.generateKeyPair()

        val certDer = buildSelfSignedX509V3(kp, commonName.ifBlank { "PocketCloud Server" })
        val cert = parseCertificate(certDer)
        return TlsIdentity(
            privateKeyDer = kp.private.encoded,
            certificateDer = certDer,
            certificate = cert,
            sha256Fingerprint = sha256Hex(certDer)
        )
    }

    fun loadIdentity(privateKeyDer: ByteArray, certificateDer: ByteArray): TlsIdentity {
        val cert = parseCertificate(certificateDer)
        // Validate key parses cleanly
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateKeyDer))
        return TlsIdentity(
            privateKeyDer = privateKeyDer,
            certificateDer = certificateDer,
            certificate = cert,
            sha256Fingerprint = sha256Hex(certificateDer)
        )
    }

    fun parseCertificate(der: ByteArray): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    fun sha256Hex(cert: X509Certificate): String = sha256Hex(cert.encoded)

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun formatShortFingerprint(hex: String): String {
        val clean = normalizeFingerprint(hex)
        if (clean.length < 16) return clean.uppercase(Locale.US)
        return clean.take(16).uppercase(Locale.US).chunked(4).joinToString(":")
    }

    fun normalizeFingerprint(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.trim().replace(":", "").replace("-", "").replace(" ", "").lowercase(Locale.US)
    }

    fun createServerSslContext(identity: TlsIdentity): SSLContext {
        val privateKey: PrivateKey = KeyFactory.getInstance("EC")
            .generatePrivate(PKCS8EncodedKeySpec(identity.privateKeyDer))

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("pocketcloud", privateKey, CharArray(0), arrayOf(identity.certificate))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, CharArray(0))
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, secureRandom)
        }
    }

    /**
     * Builds an SSLSocketFactory + X509TrustManager for connecting to PocketCloud servers:
     * - For public CA HTTPS hosts (like custom Relay HTTPS), falls back to the system default TrustManager.
     * - If expectedSha256 is non-blank (QR code, E2EE Cloud ID welcome, or saved TOFU pin), enforces
     *   strict SHA-256 certificate pinning (rejects any MITM certificate immediately!).
     * - If allowTofuForPrivateIp is true and expectedSha256 is blank (first-time LAN discovery / manual LAN IP),
     *   accepts the self-signed cert and reports its SHA-256 fingerprint via onObservedFingerprint for pinning.
     */
    fun createClientTlsConfig(
        expectedSha256: String = "",
        allowTofuForPrivateHost: Boolean = false,
        onObservedFingerprint: (String) -> Unit = {}
    ): ClientTlsConfig {
        val normalizedExpected = normalizeFingerprint(expectedSha256)
        val systemTrustManager = defaultSystemTrustManager()

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                systemTrustManager.checkClientTrusted(chain, authType)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Empty server certificate chain")
                }
                val leaf = chain[0]
                val actualFp = sha256Hex(leaf)
                onObservedFingerprint(actualFp)

                if (normalizedExpected.isNotEmpty()) {
                    if (!CloudCrypto.constantTimeEquals(actualFp, normalizedExpected)) {
                        throw CertificateException(
                            "ใบรับรองความปลอดภัย (TLS Fingerprint) ไม่ตรงกับเครื่อง Server เดิม! อาจมีการดักสัญญาณ (MITM) หรือเครื่อง Server รีเซ็ตใบรับรอง"
                        )
                    }
                    return
                }

                // Try standard system CA validation first (for public HTTPS relays)
                try {
                    systemTrustManager.checkServerTrusted(chain, authType)
                    return
                } catch (caErr: CertificateException) {
                    if (allowTofuForPrivateHost) {
                        // Verify self-signature integrity of leaf cert before accepting TOFU
                        try {
                            leaf.verify(leaf.publicKey)
                            return
                        } catch (_: Exception) {
                            throw CertificateException("ใบรับรอง TLS ไม่ถูกต้อง", caErr)
                        }
                    }
                    throw caErr
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = systemTrustManager.acceptedIssuers
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), secureRandom)
        }

        val defaultVerifier = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
        val hostnameVerifier = HostnameVerifier { hostname, session ->
            // When pinned to an exact server cert or using private LAN IP with TOFU self-signed cert,
            // identity is bound to the cert SHA-256 fingerprint rather than DNS hostname.
            if (normalizedExpected.isNotEmpty()) {
                val peerCert = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                peerCert != null && CloudCrypto.constantTimeEquals(sha256Hex(peerCert), normalizedExpected)
            } else if (allowTofuForPrivateHost && isPrivateOrLocalHost(hostname)) {
                true
            } else {
                defaultVerifier.verify(hostname, session)
            }
        }

        return ClientTlsConfig(
            sslSocketFactory = sslContext.socketFactory,
            trustManager = trustManager,
            hostnameVerifier = hostnameVerifier
        )
    }

    fun isPrivateOrLocalHost(host: String): Boolean {
        val clean = host.trim().lowercase(Locale.US)
        if (clean == "localhost" || clean == "127.0.0.1" || clean == "::1") return true
        val ipInt = LanSubnetUtils.parseIpv4ToInt(clean) ?: return clean.endsWith(".local")
        val b0 = (ipInt ushr 24) and 0xFF
        val b1 = (ipInt ushr 16) and 0xFF
        return b0 == 10 ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 100 && b1 in 64..127) || // Tailscale / CGNAT private overlay
            (b0 == 169 && b1 == 254)
    }

    private fun defaultSystemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    // ---- Pure-Kotlin ASN.1 DER X.509 v3 Certificate Encoder (ECDSA P-256 + SHA256withECDSA) ----

    private fun buildSelfSignedX509V3(kp: KeyPair, commonName: String): ByteArray {
        val ecdsaSha256AlgId = derSequence(derOid(intArrayOf(1, 2, 840, 10045, 4, 3, 2)))

        // Version [0] EXPLICIT INTEGER (2 = v3)
        val version = derExplicit(0, derInteger(BigInteger.valueOf(2)))

        // Positive 128-bit random serial number
        val serialBytes = ByteArray(16).apply { secureRandom.nextBytes(this); this[0] = (this[0].toInt() and 0x7F).toByte() }
        val serial = derInteger(BigInteger(1, serialBytes).max(BigInteger.ONE))

        // Issuer & Subject: CN=<commonName>, O=PocketCloud
        val dn = derSequence(
            derSet(derSequence(derOid(intArrayOf(2, 5, 4, 3)), derUtf8String(commonName))),
            derSet(derSequence(derOid(intArrayOf(2, 5, 4, 10)), derUtf8String("PocketCloud")))
        )

        // Validity: 1 day ago to 10 years ahead (avoids minor phone clock skew!)
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 3600L * 1000L)
        val notAfter = Date(nowMs + 3650L * 24L * 3600L * 1000L)
        val validity = derSequence(derGeneralizedTime(notBefore), derGeneralizedTime(notAfter))

        // SubjectPublicKeyInfo (already valid DER from Java KeyPair)
        val spki = kp.public.encoded

        // Extensions [3] EXPLICIT SEQUENCE { BasicConstraints, KeyUsage, ExtendedKeyUsage }
        val basicConstraintsExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 19)),
            derBoolean(true),
            derOctetString(derSequence(derBoolean(true)))
        )
        // KeyUsage: digitalSignature (bit 0) + keyCertSign (bit 5) => 0x84, unused bits = 2
        val keyUsageBits = byteArrayOf(0x02, 0x84.toByte())
        val keyUsageExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 15)),
            derBoolean(true),
            derOctetString(derTag(0x03, keyUsageBits))
        )
        // ExtendedKeyUsage: id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
        val ekuExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 37)),
            derOctetString(derSequence(derOid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1))))
        )
        val extensions = derExplicit(3, derSequence(basicConstraintsExt, keyUsageExt, ekuExt))

        val tbsCertificate = derSequence(
            version,
            serial,
            ecdsaSha256AlgId,
            dn,
            validity,
            dn,
            spki,
            extensions
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(kp.private, secureRandom)
        signer.update(tbsCertificate)
        val sigBytes = signer.sign()

        val sigBitString = derBitString(sigBytes)
        return derSequence(tbsCertificate, ecdsaSha256AlgId, sigBitString)
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 128) {
            out.write(len)
        } else {
            val bytes = mutableListOf<Byte>()
            var rem = len
            while (rem > 0) {
                bytes.add((rem and 0xFF).toByte())
                rem = rem ushr 8
            }
            out.write(0x80 or bytes.size)
            for (i in bytes.size - 1 downTo 0) {
                out.write(bytes[i].toInt() and 0xFF)
            }
        }
    }

    private fun derSequence(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (item in items) out.write(item)
        return derTag(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (item in items) out.write(item)
        return derTag(0x31, out.toByteArray())
    }

    private fun derExplicit(tagNumber: Int, inner: ByteArray): ByteArray =
        derTag(0xA0 or tagNumber, inner)

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBoolean(value: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)

    private fun derBitString(bytes: ByteArray): ByteArray {
        val padded = ByteArray(bytes.size + 1)
        padded[0] = 0x00 // 0 unused bits
        System.arraycopy(bytes, 0, padded, 1, bytes.size)
        return derTag(0x03, padded)
    }

    private fun derUtf8String(text: String): ByteArray = derTag(0x0C, text.toByteArray(StandardCharsets.UTF_8))

    private fun derGeneralizedTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
    }

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = IntArray(5)
            var count = 0
            do {
                stack[count++] = v and 0x7F
                v = v ushr 7
            } while (v > 0)
            for (j in count - 1 downTo 0) {
                val b = if (j > 0) stack[j] or 0x80 else stack[j]
                out.write(b)
            }
        }
        return derTag(0x06, out.toByteArray())
    }
}
