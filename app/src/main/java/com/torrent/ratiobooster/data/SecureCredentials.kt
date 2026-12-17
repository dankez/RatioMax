package com.torrent.ratiobooster.data

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores tracker credentials encrypted with a non-exportable Android Keystore key. */
internal class SecureCredentials(private val prefs: SharedPreferences) {
    fun get(plainKey: String): String {
        val encrypted = prefs.getString(plainKey + SUFFIX, null)
        if (encrypted != null) return decrypt(encrypted)
        // One-time migration from the old plaintext value.
        val legacy = prefs.getString(plainKey, "") ?: ""
        if (legacy.isNotEmpty()) put(plainKey, legacy)
        return legacy
    }

    fun put(plainKey: String, value: String) {
        val editor = prefs.edit().remove(plainKey)
        if (value.isEmpty()) editor.remove(plainKey + SUFFIX)
        else editor.putString(plainKey + SUFFIX, encrypt(value))
        editor.apply()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String = try {
        val (iv, ciphertext) = value.split(":", limit = 2)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE, secretKey(),
            GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))
        )
        String(cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (_: Exception) {
        ""
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    private companion object {
        const val ALIAS = "ratiomax_tracker_credentials"
        const val SUFFIX = "_encrypted_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
