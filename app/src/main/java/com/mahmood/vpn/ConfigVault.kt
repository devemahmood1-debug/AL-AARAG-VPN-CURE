package com.mahmood.vpn

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM encrypted WireGuard profile storage.
 * The non-exportable encryption key is generated and held by Android Keystore.
 */
internal object ConfigVault {
    private const val KEY_ALIAS = "mahmood.vpn.config.aes256gcm.v1"
    private const val PREFERENCES = "mahmood_vpn_encrypted_profile_v1"
    private const val MAX_PLAINTEXT_BYTES = 256 * 1024
    private const val TAG_BITS = 128
    private val aad = "MAHMOOD-VPN-CONFIG-VAULT-V1".toByteArray(Charsets.UTF_8)

    @Synchronized
    @Throws(Exception::class)
    fun save(context: Context, configText: String) {
        val plaintext = configText.toByteArray(Charsets.UTF_8)
        if (plaintext.isEmpty() || plaintext.size > MAX_PLAINTEXT_BYTES) {
            throw IOException("Configuration is empty or exceeds 256 KiB")
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val ciphertext = try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(aad)
            cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        val iv = cipher.iv ?: throw IOException("Missing GCM nonce")

        val committed = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putInt("version", 1)
            .putString("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .commit()
        if (!committed) throw IOException("Unable to persist encrypted profile")
    }

    @Synchronized
    @Throws(Exception::class)
    fun load(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val ivText = prefs.getString("iv", null) ?: return null
        val ciphertextText = prefs.getString("ciphertext", null) ?: return null
        if (prefs.getInt("version", 0) != 1) throw IOException("Unsupported vault version")

        val iv = Base64.decode(ivText, Base64.NO_WRAP)
        val ciphertext = Base64.decode(ciphertextText, Base64.NO_WRAP)
        if (iv.size != 12 || ciphertext.size !in 17..(MAX_PLAINTEXT_BYTES + 16)) {
            throw IOException("Invalid encrypted profile envelope")
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
        val plaintext = cipher.doFinal(ciphertext)
        try {
            if (plaintext.size > MAX_PLAINTEXT_BYTES) throw IOException("Profile exceeds size limit")
            return plaintext.toString(Charsets.UTF_8)
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun clear(context: Context, deleteKey: Boolean = false) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
        if (deleteKey) {
            val store = KeyStore.getInstance("AndroidKeyStore")
            store.load(null)
            if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
