package com.kaeni.assistant.data

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive strings (API keys, Home Assistant token) inside
 * private SharedPreferences using an AES-256-GCM key held inside the
 * Android Keystore hardware-backed vault when available.
 *
 * Zero external dependencies and seamlessly migrates existing plaintext
 * values the first time they are read.
 */
object SecurePrefs {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "kaeni_secrets_aes_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENCRYPTED_PREFIX = "enc:v1:"
    private const val GCM_TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            generator.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val key = getOrCreateKey() ?: return plain
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(1 + iv.size + cipherBytes.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
            ENCRYPTED_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            plain
        }
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(ENCRYPTED_PREFIX)) return stored
        val key = getOrCreateKey() ?: return ""
        return try {
            val combined = Base64.decode(stored.removePrefix(ENCRYPTED_PREFIX), Base64.NO_WRAP)
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen !in 12..16 || combined.size <= 1 + ivLen) return ""
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Reads a secret string and transparently migrates legacy plaintext
     * entries into encrypted form so old installs are protected on upgrade.
     */
    fun getSecret(prefs: SharedPreferences, key: String): String {
        val raw = prefs.getString(key, "").orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.startsWith(ENCRYPTED_PREFIX)) {
            return decrypt(raw)
        }
        // Legacy plaintext entry — re-save encrypted immediately.
        val enc = encrypt(raw)
        if (enc != raw) {
            prefs.edit().putString(key, enc).apply()
        }
        return raw
    }

    fun putSecret(editor: SharedPreferences.Editor, key: String, value: String): SharedPreferences.Editor {
        val trimmed = value.trim()
        return editor.putString(key, if (trimmed.isEmpty()) "" else encrypt(trimmed))
    }
}
