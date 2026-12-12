package com.shuto.happyvalley.niolocalbackend.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.localBackendDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "nio_local_backend_prefs"
)

interface SecretCipher {
    fun encrypt(plainText: String): String
    fun decrypt(cipherText: String): String
}

class AndroidKeystoreCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : SecretCipher {

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
    }

    @Synchronized
    override fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + encrypted.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    @Synchronized
    override fun decrypt(cipherText: String): String {
        if (cipherText.isEmpty()) return ""
        val combined = Base64.getDecoder().decode(cipherText)
        if (combined.size < 2) {
            throw IllegalArgumentException("Encrypted payload too short")
        }
        val ivLength = combined[0].toInt() and 0xFF
        if (ivLength == 0 || combined.size <= 1 + ivLength) {
            throw IllegalArgumentException("Encrypted payload has invalid IV length")
        }
        val iv = combined.copyOfRange(1, 1 + ivLength)
        val encrypted = combined.copyOfRange(1 + ivLength, combined.size)
        val key = keyStore.getKey(keyAlias, null) as? SecretKey
            ?: throw IllegalStateException("AndroidKeyStore key '$keyAlias' not found")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "nio_local_backend_master_key_v1"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

class EncryptedConfigStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher = AndroidKeystoreCipher()
) {
    constructor(context: Context, cipher: SecretCipher = AndroidKeystoreCipher()) : this(
        dataStore = context.applicationContext.localBackendDataStore,
        cipher = cipher
    )

    private object Keys {
        val ENCRYPTED_CONFIG = stringPreferencesKey("encrypted_config_v1")
    }

    val configFlow: Flow<LocalBackendConfig> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs -> runCatching { decodeConfig(prefs) }.getOrElse { LocalBackendConfig() } }

    suspend fun currentConfig(): LocalBackendConfig = configFlow.first()

    suspend fun loadOrInitialize(): LocalBackendConfig {
        val prefs = dataStore.edit { current ->
            if (current[Keys.ENCRYPTED_CONFIG] != null) return@edit
            val apiKey = LocalBackendConfig.generateRandomHexKey(32)
            var controlKey = LocalBackendConfig.generateRandomHexKey(32)
            while (controlKey == apiKey) controlKey = LocalBackendConfig.generateRandomHexKey(32)
            val config = LocalBackendConfig(apiKey = apiKey, controlApiKey = controlKey)
            current[Keys.ENCRYPTED_CONFIG] = encodeConfig(LocalBackendConfig.validate(config).getOrThrow())
        }
        return decodeConfig(prefs)
    }

    private fun encodeConfig(config: LocalBackendConfig): String =
        cipher.encrypt(LocalBackendJson.encodeToString(LocalBackendConfig.serializer(), config))

    suspend fun save(config: LocalBackendConfig): Result<LocalBackendConfig> {
        val validated = LocalBackendConfig.validate(config).getOrElse {
            return Result.failure(it)
        }
        val encrypted = runCatching { encodeConfig(validated) }.getOrElse {
            return Result.failure(it)
        }
        dataStore.edit { prefs ->
            prefs[Keys.ENCRYPTED_CONFIG] = encrypted
        }
        return Result.success(validated)
    }

    suspend fun updateBearerToken(token: String) {
        val normalized = LocalBackendConfig.normalizeBearerToken(token)
        if (normalized.isEmpty() || normalized.length > 4096 || normalized.any { it.isWhitespace() || it.isISOControl() }) {
            throw IllegalArgumentException("Bearer Token 不能为空或包含空白字符")
        }
        dataStore.edit { prefs ->
            val current = decodeConfig(prefs)
            val updated = current.copy(bearerToken = normalized)
            prefs[Keys.ENCRYPTED_CONFIG] = encodeConfig(updated)
        }
    }

    suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.ENCRYPTED_CONFIG)
        }
    }

    private fun decodeConfig(prefs: Preferences): LocalBackendConfig {
        val cipherText = checkNotNull(prefs[Keys.ENCRYPTED_CONFIG]) { "本机配置不存在" }
        return LocalBackendJson.decodeFromString(LocalBackendConfig.serializer(), cipher.decrypt(cipherText))
    }
}
