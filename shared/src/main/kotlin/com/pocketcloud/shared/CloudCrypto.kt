package com.pocketcloud.shared

import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CloudCrypto {
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 120_000
    private val secureRandom = SecureRandom()

    fun generateCloudCode(length: Int = 6): String {
        return buildString(length) {
            repeat(length) {
                append(CODE_ALPHABET[secureRandom.nextInt(CODE_ALPHABET.length)])
            }
        }
    }

    /**
     * Generates a cryptographically strong numeric PIN (default 8 digits = 90M combinations)
     * using SecureRandom instead of non-cryptographic kotlin.random.Random.
     */
    fun generateStrongPin(digits: Int = 8): String {
        val len = digits.coerceIn(6, 16)
        return buildString(len) {
            // First digit 1..9 so it doesn't look confusing with leading zero
            append('1' + secureRandom.nextInt(9))
            repeat(len - 1) {
                append('0' + secureRandom.nextInt(10))
            }
        }
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun normalizeCloudCode(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("cloud://")
            .removePrefix("CLOUD://")
            .replace("-", "")
            .replace(" ", "")
            .uppercase()
        return cleaned
    }

    fun isLikelyCloudCode(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.startsWith("cloud://", ignoreCase = true)) {
            val code = normalizeCloudCode(trimmed)
            return code.length in 5..16 && code.all { it.isLetterOrDigit() }
        }
        if (trimmed.contains("://") || trimmed.contains('.') || trimmed.contains(':') || trimmed.contains('/')) {
            return false
        }
        val code = normalizeCloudCode(trimmed)
        return code.length in 5..12 && code.all { it.isLetterOrDigit() }
    }

    fun formatCloudCodeDisplay(code: String): String {
        val clean = normalizeCloudCode(code)
        return if (clean.length == 6) "${clean.substring(0, 3)}-${clean.substring(3)}" else clean
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun roomTopicHash(cloudCode: String): String {
        val clean = normalizeCloudCode(cloudCode)
        return sha256Hex("pocketcloud-room-v1:$clean").take(32)
    }

    fun wanTopicHash(publicIpv4: String): String {
        return sha256Hex("pocketcloud-wan-v1:${publicIpv4.trim()}").take(24)
    }

    fun deriveKey(cloudCode: String, pin: String): SecretKey {
        val cleanCode = normalizeCloudCode(cloudCode)
        val salt = "pocketcloud-e2ee-v2:$cleanCode".toByteArray(StandardCharsets.UTF_8)
        val effectivePass = pin.trim().ifEmpty { "NOPIN" }.toCharArray()
        val spec = PBEKeySpec(effectivePass, salt, PBKDF2_ITERATIONS, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val encoded = factory.generateSecret(spec).encoded
        return SecretKeySpec(encoded, "AES")
    }

    /**
     * Generates an ephemeral ECDH (secp256r1 / P-256) keypair for Perfect Forward Secrecy (PFS)
     * in each Cloud Tunnel session.
     */
    fun generateEcdhKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return kpg.generateKeyPair()
    }

    /**
     * Derives a unique per-session AES-256 key combining ephemeral ECDH shared secret +
     * PIN-derived authKey + sessionId via HKDF-SHA256 (RFC 5869).
     */
    fun deriveEcdhSessionKey(
        ownPrivateKey: PrivateKey,
        peerPublicKeyDer: ByteArray,
        authKey: SecretKey,
        sessionId: String
    ): SecretKey {
        val peerPublic = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublicKeyDer))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(ownPrivateKey)
        agreement.doPhase(peerPublic, true)
        val sharedSecret = agreement.generateSecret()

        // HKDF-Extract: PRK = HMAC-SHA256(salt = authKey, IKM = sharedSecret)
        val prk = hmacSha256(authKey.encoded, sharedSecret)
        // HKDF-Expand: OKM(32) = HMAC-SHA256(PRK, info || 0x01)
        val info = "pocketcloud-pfs-v1:$sessionId".toByteArray(StandardCharsets.UTF_8)
        val expandInput = ByteArray(info.size + 1)
        System.arraycopy(info, 0, expandInput, 0, info.size)
        expandInput[info.size] = 0x01
        val okm = hmacSha256(prk, expandInput)
        return SecretKeySpec(okm, "AES")
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun encryptAesGcm(key: SecretKey, plaintext: ByteArray, aad: ByteArray? = null): ByteArray {
        val iv = ByteArray(GCM_IV_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val encrypted = cipher.doFinal(plaintext)
        val out = ByteArray(GCM_IV_BYTES + encrypted.size)
        System.arraycopy(iv, 0, out, 0, GCM_IV_BYTES)
        System.arraycopy(encrypted, 0, out, GCM_IV_BYTES, encrypted.size)
        return out
    }

    fun decryptAesGcm(key: SecretKey, packet: ByteArray, aad: ByteArray? = null): ByteArray {
        require(packet.size > GCM_IV_BYTES + 16) { "Ciphertext too short" }
        val iv = packet.copyOfRange(0, GCM_IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(packet, GCM_IV_BYTES, packet.size - GCM_IV_BYTES)
    }

    fun toBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun fromBase64(b64: String): ByteArray = Base64.getDecoder().decode(b64)
}
