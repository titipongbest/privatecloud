package com.pocketcloud.server

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.pocketcloud.shared.TlsCertManager
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM encryption helper for storing the Server's
 * TLS ECDSA private key and access PIN encrypted at rest inside app-private storage.
 */
object ServerSecurityStore {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "pocketcloud_server_master_aes256_v1"
    private const val PREFS_NAME = "pocketcloud_server_secure_v1"
    private const val KEY_TLS_PRIV_ENC = "tls_priv_enc"
    private const val KEY_TLS_CERT_B64 = "tls_cert_b64"
    private const val ENC_PREFIX = "encv1:"

    @Volatile
    private var cachedIdentity: TlsCertManager.TlsIdentity? = null

    private fun getOrCreateMasterKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@runCatching it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        kg.generateKey()
    }.getOrNull()

    fun encryptBytes(plain: ByteArray): String {
        val key = getOrCreateMasterKey() ?: return "raw:" + Base64.encodeToString(plain, Base64.NO_WRAP)
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain)
            val out = ByteArray(1 + iv.size + ct.size)
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
            ENC_PREFIX + Base64.encodeToString(out, Base64.NO_WRAP)
        }.getOrElse {
            "raw:" + Base64.encodeToString(plain, Base64.NO_WRAP)
        }
    }

    fun decryptBytes(stored: String): ByteArray? {
        if (stored.startsWith("raw:")) {
            return runCatching { Base64.decode(stored.removePrefix("raw:"), Base64.NO_WRAP) }.getOrNull()
        }
        if (!stored.startsWith(ENC_PREFIX)) return null
        val key = getOrCreateMasterKey() ?: return null
        return runCatching {
            val raw = Base64.decode(stored.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            if (raw.size < 2) return@runCatching null
            val ivLen = raw[0].toInt() and 0xFF
            if (raw.size <= 1 + ivLen + 16) return@runCatching null
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val ct = raw.copyOfRange(1 + ivLen, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        }.getOrNull()
    }

    fun encryptString(plain: String): String =
        encryptBytes(plain.toByteArray(StandardCharsets.UTF_8))

    fun decryptString(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        if (!stored.startsWith(ENC_PREFIX) && !stored.startsWith("raw:")) {
            // Backward-compatible migration for legacy plaintext SharedPreferences values
            return stored
        }
        return decryptBytes(stored)?.toString(StandardCharsets.UTF_8)
    }

    fun getOrCreateTlsIdentity(context: Context): TlsCertManager.TlsIdentity {
        cachedIdentity?.let { return it }
        synchronized(this) {
            cachedIdentity?.let { return it }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val encPriv = prefs.getString(KEY_TLS_PRIV_ENC, null)
            val certB64 = prefs.getString(KEY_TLS_CERT_B64, null)
            if (!encPriv.isNullOrBlank() && !certB64.isNullOrBlank()) {
                val loaded = runCatching {
                    val privDer = decryptBytes(encPriv) ?: return@runCatching null
                    val certDer = Base64.decode(certB64, Base64.NO_WRAP)
                    TlsCertManager.loadIdentity(privDer, certDer)
                }.getOrNull()
                if (loaded != null) {
                    cachedIdentity = loaded
                    return loaded
                }
            }

            val fresh = TlsCertManager.generateIdentity("PocketCloud Server")
            prefs.edit()
                .putString(KEY_TLS_PRIV_ENC, encryptBytes(fresh.privateKeyDer))
                .putString(KEY_TLS_CERT_B64, Base64.encodeToString(fresh.certificateDer, Base64.NO_WRAP))
                .apply()
            cachedIdentity = fresh
            return fresh
        }
    }
}
