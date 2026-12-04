package com.pocketcloud.shared

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CloudCrypto {
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private val secureRandom = SecureRandom()

    fun generateCloudCode(length: Int = 6): String {
        return buildString(length) {
            repeat(length) {
                append(CODE_ALPHABET[secureRandom.nextInt(CODE_ALPHABET.length)])
            }
        }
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
        val salt = "pocketcloud-e2ee-v1:$cleanCode".toByteArray(StandardCharsets.UTF_8)
        val effectivePass = pin.trim().ifEmpty { "NOPIN" }.toCharArray()
        val spec = PBEKeySpec(effectivePass, salt, 10_000, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val encoded = factory.generateSecret(spec).encoded
        return SecretKeySpec(encoded, "AES")
    }

    fun encryptAesGcm(key: SecretKey, plaintext: ByteArray): ByteArray {
        val iv = ByteArray(GCM_IV_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val encrypted = cipher.doFinal(plaintext)
        val out = ByteArray(GCM_IV_BYTES + encrypted.size)
        System.arraycopy(iv, 0, out, 0, GCM_IV_BYTES)
        System.arraycopy(encrypted, 0, out, GCM_IV_BYTES, encrypted.size)
        return out
    }

    fun decryptAesGcm(key: SecretKey, packet: ByteArray): ByteArray {
        require(packet.size > GCM_IV_BYTES + 16) { "Ciphertext too short" }
        val iv = packet.copyOfRange(0, GCM_IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(packet, GCM_IV_BYTES, packet.size - GCM_IV_BYTES)
    }

    fun toBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun fromBase64(b64: String): ByteArray = Base64.getDecoder().decode(b64)
}
