package com.freefall.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.freefall.android.BuildConfig
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.security.SecretRedactor
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android KeyStore (AES-256-GCM) vault for API keys and remote brain tokens.
 * Keys are never written to plain files or logs, and every stored key is automatically
 * registered with SecretRedactor.
 */
class SecretKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        // Optional debug convenience: seed OpenRouter key from local.properties once if vault is empty
        val buildDefault = BuildConfig.DEFAULT_OPENROUTER_API_KEY.trim()
        if (buildDefault.isNotEmpty() && getSecret("api_key_${ProviderType.OPENROUTER.id}").isNullOrBlank()) {
            saveSecret("api_key_${ProviderType.OPENROUTER.id}", buildDefault)
        }
        syncAllToRedactor()
    }

    fun saveApiKey(provider: ProviderType, rawKey: String) {
        saveSecret("api_key_${provider.id}", rawKey)
    }

    fun getApiKey(provider: ProviderType): String? {
        val stored = getSecret("api_key_${provider.id}")
        if (!stored.isNullOrBlank()) return stored
        if (provider == ProviderType.OPENROUTER) {
            return BuildConfig.DEFAULT_OPENROUTER_API_KEY.trim().ifEmpty { null }
        }
        return null
    }

    fun hasApiKey(provider: ProviderType): Boolean =
        !getApiKey(provider).isNullOrBlank()

    fun saveDashScopeApiKey(rawKey: String) {
        saveSecret("api_key_dashscope", rawKey)
    }

    fun getDashScopeApiKey(): String? =
        getSecret("api_key_dashscope")

    fun saveRemoteBrainToken(token: String) {
        saveSecret("remote_brain_token", token)
    }

    fun getRemoteBrainToken(): String? =
        getSecret("remote_brain_token")

    fun saveSecret(slot: String, rawValue: String) {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(slot).apply()
            syncAllToRedactor()
            return
        }
        val encrypted = encrypt(trimmed)
        prefs.edit().putString(slot, encrypted).apply()
        SecretRedactor.registerSecret(trimmed)
    }

    fun getSecret(slot: String): String? {
        val blob = prefs.getString(slot, null) ?: return null
        return runCatching { decrypt(blob) }.getOrNull()
    }

    fun syncAllToRedactor() {
        SecretRedactor.clearRegisteredSecrets()
        for (provider in ProviderType.entries) {
            getApiKey(provider)?.let { SecretRedactor.registerSecret(it) }
        }
        getDashScopeApiKey()?.let { SecretRedactor.registerSecret(it) }
        getRemoteBrainToken()?.let { SecretRedactor.registerSecret(it) }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val combined = Base64.decode(blob, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private const val PREFS_NAME = "freefall_vault_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "freefall_aes_gcm_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
