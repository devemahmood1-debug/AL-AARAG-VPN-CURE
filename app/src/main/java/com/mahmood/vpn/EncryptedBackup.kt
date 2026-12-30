package com.mahmood.vpn

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Portable AES-256-GCM backup encrypted with a user-supplied passphrase. */
internal object EncryptedBackup {
    data class Payload(val profiles: List<ProfileVault.Profile>, val activeProfileId: String?)
    private val MAGIC = "MVPNBK01".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 600_000
    private const val MAX_BACKUP_BYTES = 3 * 1024 * 1024
    private const val MAX_PROFILES = 20
    private const val MAX_CONFIG_BYTES = 256 * 1024
    private const val MAX_TOTAL_BYTES = 2 * 1024 * 1024

    fun encrypt(profiles: List<ProfileVault.Profile>, activeId: String?, passphrase: CharArray): ByteArray {
        validateProfiles(profiles)
        if (passphrase.size < 12) throw IOException("Backup passphrase must contain at least 12 characters")
        if (profiles.isNotEmpty() && activeId != null && profiles.none { it.id == activeId }) {
            throw IOException("Active profile does not exist in backup")
        }
        val root = JSONObject().put("format", 1).put("activeProfileId", activeId ?: JSONObject.NULL)
        val array = JSONArray()
        profiles.forEach { p -> array.put(JSONObject().put("id", p.id).put("name", p.name).put("config", p.configText)) }
        root.put("profiles", array)
        val plain = root.toString().toByteArray(Charsets.UTF_8)
        if (plain.size > MAX_TOTAL_BYTES + 64 * 1024) throw IOException("Backup payload is too large")
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val key = deriveKey(passphrase, salt)
        val ciphertext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(MAGIC)
            cipher.doFinal(plain)
        } finally {
            key.fill(0)
            plain.fill(0)
        }
        val output = MAGIC + salt + nonce + ciphertext
        if (output.size > MAX_BACKUP_BYTES) throw IOException("Encrypted backup exceeds size limit")
        return output
    }

    fun decrypt(envelope: ByteArray, passphrase: CharArray): Payload {
        if (passphrase.size < 12) throw IOException("Invalid backup passphrase length")
        if (envelope.size !in (MAGIC.size + SALT_BYTES + NONCE_BYTES + 17)..MAX_BACKUP_BYTES) {
            throw IOException("Invalid backup file size")
        }
        if (!envelope.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw IOException("Unsupported backup format")
        var offset = MAGIC.size
        val salt = envelope.copyOfRange(offset, offset + SALT_BYTES); offset += SALT_BYTES
        val nonce = envelope.copyOfRange(offset, offset + NONCE_BYTES); offset += NONCE_BYTES
        val ciphertext = envelope.copyOfRange(offset, envelope.size)
        val key = deriveKey(passphrase, salt)
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(MAGIC)
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            throw IOException("Wrong passphrase or damaged backup")
        } finally {
            key.fill(0)
        }
        try {
            if (plain.size > MAX_TOTAL_BYTES + 64 * 1024) throw IOException("Backup payload exceeds size limit")
            val root = JSONObject(plain.toString(Charsets.UTF_8))
            if (root.optInt("format", -1) != 1) throw IOException("Unsupported backup version")
            val array = root.getJSONArray("profiles")
            if (array.length() > MAX_PROFILES) throw IOException("Backup contains too many profiles")
            val profiles = ArrayList<ProfileVault.Profile>(array.length())
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                profiles.add(ProfileVault.Profile(item.getString("id"), item.getString("name"), item.getString("config")))
            }
            validateProfiles(profiles)
            val active = if (root.isNull("activeProfileId")) null else root.getString("activeProfileId")
            if (active != null && profiles.none { it.id == active }) throw IOException("Backup active profile reference is invalid")
            return Payload(profiles, active ?: profiles.firstOrNull()?.id)
        } finally {
            plain.fill(0)
        }
    }

    private fun validateProfiles(profiles: List<ProfileVault.Profile>) {
        if (profiles.size > MAX_PROFILES) throw IOException("Maximum of 20 profiles allowed")
        val ids = HashSet<String>()
        var total = 0
        profiles.forEach { p ->
            if (p.id.isBlank() || !ids.add(p.id) || p.name.isBlank() || p.name.length > 40) {
                throw IOException("Invalid profile metadata in backup")
            }
            val bytes = p.configText.toByteArray(Charsets.UTF_8).size
            if (bytes !in 1..MAX_CONFIG_BYTES) throw IOException("Invalid profile configuration size")
            total += bytes
            if (total > MAX_TOTAL_BYTES) throw IOException("Backup profiles exceed 2 MiB")
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
}
