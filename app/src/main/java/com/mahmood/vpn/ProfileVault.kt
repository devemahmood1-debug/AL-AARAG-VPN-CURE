package com.mahmood.vpn

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted multi-profile store. Names and WireGuard secrets are kept inside
 * one AES-GCM authenticated envelope; Android Keystore holds the non-exportable key.
 */
internal object ProfileVault {
    data class Profile(val id: String, val name: String, val configText: String)

    private const val PREFS = "mahmood_vpn_profiles_v1"
    private const val KEY_ALIAS = "mahmood.vpn.profiles.aes256gcm.v1"
    private const val MAX_PROFILES = 20
    private const val MAX_PROFILE_BYTES = 256 * 1024
    private const val MAX_TOTAL_BYTES = 2 * 1024 * 1024
    private const val TAG_BITS = 128
    private val aad = "MAHMOOD-VPN-PROFILE-VAULT-V1".toByteArray(Charsets.UTF_8)

    @Synchronized
    @Throws(Exception::class)
    fun list(context: Context): List<Profile> = readAll(context)

    @Synchronized
    @Throws(Exception::class)
    fun save(context: Context, name: String, configText: String, id: String? = null): Profile {
        val normalizedName = name.trim().take(40)
        if (normalizedName.isEmpty()) throw IOException("Profile name is empty")
        val bytes = configText.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_PROFILE_BYTES) {
            throw IOException("Profile is empty or exceeds 256 KiB")
        }
        val profiles = readAll(context).toMutableList()
        val profileId = id ?: UUID.randomUUID().toString()
        val profile = Profile(profileId, normalizedName, configText)
        val index = profiles.indexOfFirst { it.id == profileId }
        if (index >= 0) profiles[index] = profile else {
            if (profiles.size >= MAX_PROFILES) throw IOException("Maximum of 20 profiles reached")
            profiles.add(profile)
        }
        writeAll(context, profiles)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("active_profile_id", profileId).commit()
            .also { if (!it) throw IOException("Unable to persist active profile") }
        return profile
    }

    @Synchronized
    @Throws(Exception::class)
    fun saveMany(context: Context, entries: List<Pair<String, String>>): List<Profile> {
        if (entries.isEmpty() || entries.size > MAX_PROFILES) throw IOException("Invalid import batch size")
        val existing = readAll(context)
        if (existing.size + entries.size > MAX_PROFILES) throw IOException("Import exceeds 20 profiles")
        val names = HashSet<String>()
        val additions = entries.map { (rawName, configText) ->
            val name = rawName.trim().take(40)
            val bytes = configText.toByteArray(Charsets.UTF_8)
            if (name.isEmpty() || bytes.isEmpty() || bytes.size > MAX_PROFILE_BYTES) {
                throw IOException("Invalid profile name or configuration size")
            }
            if (!names.add(name.lowercase(java.util.Locale.ROOT))) throw IOException("Duplicate names in import batch")
            Profile(UUID.randomUUID().toString(), name, configText)
        }
        val combined = existing + additions
        val total = combined.sumOf { it.configText.toByteArray(Charsets.UTF_8).size }
        if (total > MAX_TOTAL_BYTES) throw IOException("Profile vault exceeds 2 MiB")
        writeAll(context, combined)
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("active_profile_id", additions.first().id).commit()) {
            throw IOException("Unable to persist active profile after batch import")
        }
        return additions
    }

    /**
     * Replaces the complete vault only after the caller has fully authenticated and
     * validated every imported profile. The encrypted envelope is committed first;
     * active-profile metadata is then committed separately, with safe first-profile
     * fallback if that metadata write fails.
     */
    @Synchronized
    @Throws(Exception::class)
    fun replaceAll(context: Context, profiles: List<Profile>, activeId: String?) {
        if (profiles.size > MAX_PROFILES) throw IOException("Maximum of 20 profiles reached")
        val ids = HashSet<String>()
        profiles.forEach { profile ->
            if (profile.id.isBlank() || !ids.add(profile.id) || profile.name.isBlank() ||
                profile.name.length > 40 || profile.configText.isBlank() ||
                profile.configText.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_BYTES) {
                throw IOException("Invalid imported profile")
            }
        }
        val total = profiles.sumOf { it.configText.toByteArray(Charsets.UTF_8).size }
        if (total > MAX_TOTAL_BYTES) throw IOException("Profile vault exceeds 2 MiB")
        val selected = activeId?.takeIf { id -> profiles.any { it.id == id } } ?: profiles.firstOrNull()?.id
        writeAll(context, profiles)
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("active_profile_id", selected).commit()) {
            throw IOException("Encrypted profiles were saved but active profile metadata could not be updated")
        }
    }

    @Synchronized
    @Throws(Exception::class)
    fun setActive(context: Context, id: String) {
        if (readAll(context).none { it.id == id }) throw IOException("Unknown profile")
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("active_profile_id", id).commit()) {
            throw IOException("Unable to persist active profile")
        }
    }

    @Synchronized
    @Throws(Exception::class)
    fun activeId(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("active_profile_id", null)

    @Synchronized
    @Throws(Exception::class)
    fun delete(context: Context, id: String) {
        val profiles = readAll(context).filterNot { it.id == id }
        writeAll(context, profiles)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val nextActive = profiles.firstOrNull()?.id
        if (!prefs.edit().putString("active_profile_id", nextActive).commit()) {
            throw IOException("Unable to persist active profile after deletion")
        }
    }

    @Synchronized
    @Throws(Exception::class)
    private fun readAll(context: Context): List<Profile> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ivText = prefs.getString("iv", null) ?: return emptyList()
        val ciphertextText = prefs.getString("ciphertext", null)
            ?: throw IOException("Incomplete profile vault envelope")
        if (prefs.getInt("version", 0) != 1) throw IOException("Unsupported profile vault version")
        val iv = Base64.decode(ivText, Base64.NO_WRAP)
        val ciphertext = Base64.decode(ciphertextText, Base64.NO_WRAP)
        if (iv.size != 12 || ciphertext.size !in 17..(MAX_TOTAL_BYTES + 16)) {
            throw IOException("Invalid profile vault envelope")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(ciphertext)
        if (plain.size > MAX_TOTAL_BYTES) throw IOException("Profile vault exceeds size limit")
        val array = JSONArray(plain.toString(Charsets.UTF_8))
        if (array.length() > MAX_PROFILES) throw IOException("Profile count exceeds limit")
        val seen = HashSet<String>()
        val result = ArrayList<Profile>(array.length())
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val id = item.getString("id")
            val name = item.getString("name")
            val config = item.getString("config")
            if (id.isBlank() || !seen.add(id) || name.isBlank() ||
                config.isBlank() || config.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_BYTES) {
                throw IOException("Invalid stored profile")
            }
            result.add(Profile(id, name.take(40), config))
        }
        return result
    }

    @Synchronized
    @Throws(Exception::class)
    private fun writeAll(context: Context, profiles: List<Profile>) {
        if (profiles.size > MAX_PROFILES) throw IOException("Maximum of 20 profiles reached")
        val array = JSONArray()
        var totalBytes = 0
        profiles.forEach { profile ->
            totalBytes += profile.configText.toByteArray(Charsets.UTF_8).size
            if (totalBytes > MAX_TOTAL_BYTES) throw IOException("Profile vault exceeds 2 MiB")
            array.put(JSONObject().put("id", profile.id).put("name", profile.name).put("config", profile.configText))
        }
        val plain = array.toString().toByteArray(Charsets.UTF_8)
        if (plain.size > MAX_TOTAL_BYTES) throw IOException("Profile vault exceeds 2 MiB")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plain)
        val iv = cipher.iv ?: throw IOException("Missing GCM nonce")
        val committed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("version", 1)
            .putString("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .commit()
        if (!committed) throw IOException("Unable to persist encrypted profile vault")
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }
}
