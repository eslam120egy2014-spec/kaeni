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
 * private SharedPreferences using an AES-256-GCM key held in the
 * Android Keystore (TEE/StrongBox when the device provides it; the
 * exact security level is device-dependent and never assumed here).
 *
 * Failure contract (changed after the 0.12.2 data review):
 *  - [encrypt] NEVER falls back to plaintext. It throws
 *    [IllegalStateException] so the caller fails explicitly and the
 *    previously stored value stays untouched.
 *  - Reading distinguishes three states via [readSecret]: no secret
 *    stored, a readable secret, or a stored ciphertext that cannot
 *    be decrypted right now ([SecretRead.Undecryptable]). Callers
 *    must never write over an undecryptable value with an empty one;
 *    only an explicit new non-blank secret may replace it.
 *  - Decryption only ever uses an EXISTING key. It never creates a
 *    fresh key (a fresh key cannot decrypt old ciphertext and would
 *    mask the real problem: the original key is missing).
 */
object SecurePrefs {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "kaeni_secrets_aes_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENCRYPTED_PREFIX = "enc:v1:"
    private const val GCM_TAG_BITS = 128

    /** Serializes key lookup/creation so two threads racing the first
     *  use cannot generate two keys under the same alias (the second
     *  would replace the first and orphan anything encrypted with it). */
    private val keyLock = Any()

    /** Result of reading a stored secret. */
    sealed interface SecretRead {
        /** Nothing (or an empty value) is stored under the key. */
        data object Absent : SecretRead

        /** A readable secret value. */
        data class Value(val value: String) : SecretRead

        /**
         * Ciphertext exists but cannot be decrypted now (missing or
         * rotated Keystore key, corrupted bytes, wrong stored type).
         * The stored bytes must be preserved, never overwritten with
         * an empty value.
         */
        data object Undecryptable : SecretRead
    }

    private fun loadKeyStore(): KeyStore? = try {
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
    } catch (_: Exception) {
        null
    }

    /** Existing key only — used by decryption. Never creates a key. */
    private fun getExistingKey(): SecretKey? = synchronized(keyLock) {
        try {
            val ks = loadKeyStore() ?: return@synchronized null
            (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        } catch (_: Exception) {
            null
        }
    }

    /** Existing key, or creates it once — used by encryption only. */
    private fun getOrCreateKey(): SecretKey? = synchronized(keyLock) {
        try {
            val ks = loadKeyStore() ?: return@synchronized null
            val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return@synchronized existing.secretKey

            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER
            )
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

    /**
     * Encrypts [plain]. Returns "" for empty input.
     *
     * @throws IllegalStateException if encryption is unavailable.
     * The plaintext is never returned as a silent fallback.
     */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val key = getOrCreateKey()
            ?: throw IllegalStateException(
                "Secure storage unavailable: could not load or create the Keystore key"
            )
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
        } catch (e: Exception) {
            throw IllegalStateException("Secure storage unavailable: encryption failed", e)
        }
    }

    /**
     * Legacy convenience: decrypts, returning "" when undecryptable.
     * Prefer [readSecret] anywhere the result might be written back,
     * because "" here cannot tell "absent" from "undecryptable".
     * Plaintext (pre-encryption) values pass through unchanged.
     */
    fun decrypt(stored: String): String = when (val read = decryptStored(stored)) {
        is SecretRead.Value -> read.value
        else -> ""
    }

    private fun decryptStored(stored: String): SecretRead {
        if (stored.isEmpty()) return SecretRead.Absent
        if (!stored.startsWith(ENCRYPTED_PREFIX)) return SecretRead.Value(stored)
        // Existing key only: creating one here could never decrypt
        // this ciphertext and would hide that the original is gone.
        val key = getExistingKey() ?: return SecretRead.Undecryptable
        return try {
            val combined = Base64.decode(
                stored.removePrefix(ENCRYPTED_PREFIX), Base64.NO_WRAP
            )
            if (combined.isEmpty()) return SecretRead.Undecryptable
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen !in 12..16 || combined.size <= 1 + ivLen) {
                return SecretRead.Undecryptable
            }
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            SecretRead.Value(String(cipher.doFinal(cipherBytes), Charsets.UTF_8))
        } catch (_: Exception) {
            SecretRead.Undecryptable
        }
    }

    /**
     * Reads a secret with its three-state result, transparently
     * migrating a legacy plaintext entry to encrypted form. If the
     * migration encryption fails, the existing plaintext entry is
     * left exactly as it was (never lost, never claimed protected)
     * and the value is still returned so the app keeps working.
     */
    fun readSecret(prefs: SharedPreferences, key: String): SecretRead {
        val raw = when (val stored = prefs.all[key]) {
            null -> return SecretRead.Absent
            is String -> stored
            // Wrong stored type (corruption / format change): treat
            // as undecryptable so nothing overwrites it blindly.
            else -> return SecretRead.Undecryptable
        }
        if (raw.isEmpty()) return SecretRead.Absent
        if (raw.startsWith(ENCRYPTED_PREFIX)) return decryptStored(raw)
        // Legacy plaintext entry — re-save encrypted immediately,
        // confirmed with commit() so a process death cannot leave
        // the migration half-claimed.
        try {
            val enc = encrypt(raw)
            if (enc != raw) {
                prefs.edit().putString(key, enc).commit()
            }
        } catch (_: IllegalStateException) {
            // Keep the pre-existing plaintext untouched and retry the
            // migration on a later read; do not lose the secret.
        }
        return SecretRead.Value(raw)
    }

    /**
     * Legacy convenience returning "" for both absent and
     * undecryptable. Only use where the result is never written
     * back over the stored value.
     */
    fun getSecret(prefs: SharedPreferences, key: String): String =
        (readSecret(prefs, key) as? SecretRead.Value)?.value ?: ""

    /** True when ciphertext exists but cannot be decrypted now. */
    fun isUndecryptable(prefs: SharedPreferences, key: String): Boolean =
        readSecret(prefs, key) is SecretRead.Undecryptable

    /**
     * Stages an encrypted secret into [editor]. Encryption happens
     * before the editor is touched, so on failure the editor (and
     * the previously stored value) stay unchanged.
     *
     * @throws IllegalStateException if encryption is unavailable;
     * the secret is never staged as plaintext.
     */
    fun putSecret(
        editor: SharedPreferences.Editor,
        key: String,
        value: String
    ): SharedPreferences.Editor {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return editor.putString(key, "")
        val encrypted = encrypt(trimmed)
        return editor.putString(key, encrypted)
    }
}

/**
 * Raw-backup guard for the JSON list stores.
 *
 * A corrupt JSON value used to read as an empty list, and the first
 * later mutation overwrote the original bytes forever. Now, before
 * any such overwrite can happen, the exact raw string is copied to
 * a `<key>_corrupt_backup_<timestamp>` entry in the same prefs file
 * (deduplicated by content, confirmed with commit()). Explicit
 * user-requested clear-all operations remove these backups too, so
 * "erase" still means erase.
 */
internal object RawPrefsBackup {

    private const val BACKUP_INFIX = "_corrupt_backup_"

    /**
     * The stored string for [key], or null when absent. A value of
     * the wrong type is backed up (as its string form) and reported
     * as null-with-backup so callers read empty without destroying
     * the original on their next save.
     */
    fun rawString(prefs: SharedPreferences, key: String): String? =
        when (val stored = prefs.all[key]) {
            null -> null
            is String -> stored
            else -> {
                backupRaw(prefs, key, stored.toString())
                null
            }
        }

    /** Preserves [raw] verbatim unless an identical backup exists. */
    fun backupRaw(prefs: SharedPreferences, key: String, raw: String) {
        if (raw.isBlank()) return
        val prefix = key + BACKUP_INFIX
        val alreadyKept = prefs.all.entries.any { (k, v) ->
            k.startsWith(prefix) && v == raw
        }
        if (alreadyKept) return
        prefs.edit()
            .putString(prefix + System.currentTimeMillis(), raw)
            .commit()
    }

    /** Removes every backup for [key] (explicit erase only). */
    fun removeBackups(editor: SharedPreferences.Editor, prefs: SharedPreferences, key: String) {
        val prefix = key + BACKUP_INFIX
        for (k in prefs.all.keys) {
            if (k.startsWith(prefix)) editor.remove(k)
        }
    }
}
