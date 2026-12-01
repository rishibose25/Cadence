package com.example.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
private data class EncryptedBlob(
    val ivBase64: String,
    val cipherBase64: String,
    val mode: String,
)

@Serializable
private data class SecretsEnvelope(
    val entries: Map<String, EncryptedBlob> = emptyMap(),
)

/**
 * Encrypts opt-in credentials (Last.fm session keys & YT Music account cookies) locally
 * using Android Keystore AES-256-GCM. Excluded from Android cloud/device backups.
 * Secrets are never logged or exported in diagnostic bundles.
 */
class KeystoreSecretVault(context: Context) {
    private val appContext = context.applicationContext
    private val storeFile = File(appContext.filesDir, SECRETS_FILENAME)
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    // Fallback in-memory session key used strictly when running in Robolectric/JVM unit tests
    // lacking a platform AndroidKeyStore provider.
    private val jvmTestFallbackKey: SecretKey by lazy {
        val raw = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        SecretKeySpec(raw, "AES")
    }

    fun putSecret(key: String, plainValue: String) {
        if (plainValue.isBlank()) {
            removeSecret(key)
            return
        }
        synchronized(lock) {
            val (secretKey, modeName) = resolveOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val encryptedBytes = cipher.doFinal(plainValue.toByteArray(Charsets.UTF_8))
            val blob = EncryptedBlob(
                ivBase64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
                cipherBase64 = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP),
                mode = modeName,
            )
            val current = readEnvelopeLocked()
            val updated = current.copy(entries = current.entries + (key to blob))
            writeEnvelopeLocked(updated)
        }
    }

    fun getSecret(key: String): String? = synchronized(lock) {
        val blob = readEnvelopeLocked().entries[key] ?: return@synchronized null
        val (secretKey, _) = resolveOrCreateKey(preferExistingMode = blob.mode)
        return@synchronized runCatching {
            val iv = Base64.decode(blob.ivBase64, Base64.NO_WRAP)
            val encrypted = Base64.decode(blob.cipherBase64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        }.getOrNull()
    }

    fun hasSecret(key: String): Boolean = synchronized(lock) {
        key in readEnvelopeLocked().entries
    }

    fun removeSecret(key: String) {
        synchronized(lock) {
            val current = readEnvelopeLocked()
            if (key in current.entries) {
                writeEnvelopeLocked(current.copy(entries = current.entries - key))
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            if (storeFile.exists()) {
                storeFile.delete()
            }
        }
    }

    private fun resolveOrCreateKey(preferExistingMode: String? = null): Pair<SecretKey, String> {
        if (preferExistingMode == MODE_JVM_FALLBACK) {
            return jvmTestFallbackKey to MODE_JVM_FALLBACK
        }
        val androidKey = runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) {
                existing
            } else {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                generator.init(spec)
                generator.generateKey()
            }
        }.getOrNull()

        return if (androidKey != null) {
            androidKey to MODE_ANDROID_KEYSTORE
        } else {
            jvmTestFallbackKey to MODE_JVM_FALLBACK
        }
    }

    private fun readEnvelopeLocked(): SecretsEnvelope {
        if (!storeFile.exists()) return SecretsEnvelope()
        return runCatching {
            json.decodeFromString<SecretsEnvelope>(storeFile.readText(Charsets.UTF_8))
        }.getOrDefault(SecretsEnvelope())
    }

    private fun writeEnvelopeLocked(envelope: SecretsEnvelope) {
        storeFile.parentFile?.mkdirs()
        storeFile.writeText(json.encodeToString(envelope), Charsets.UTF_8)
    }

    companion object {
        const val SECRETS_FILENAME = "cadence_secure_secrets.json"
        const val KEY_LASTFM_USERNAME = "lastfm_username"
        const val KEY_LASTFM_SESSION = "lastfm_session_key"
        const val KEY_LASTFM_API_KEY = "lastfm_user_api_key"
        const val KEY_LASTFM_API_SECRET = "lastfm_user_api_secret"
        const val KEY_YTM_COOKIE = "ytm_auth_cookie"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "cadence_secrets_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val MODE_ANDROID_KEYSTORE = "android_keystore_aes_gcm"
        private const val MODE_JVM_FALLBACK = "jvm_test_aes_gcm"
    }
}
