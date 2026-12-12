package com.shuto.happyvalley.niolocalbackend.storage

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shuto.happyvalley.niolocalbackend.config.Brand
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.UUID

class ConfigValidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val validApiKey = "0123456789abcdef".repeat(4)
    private val validControlKey = "fedcba9876543210".repeat(4)
    private val sampleCertPem = "-----BEGIN CERTIFICATE-----\nTESTCERT\n-----END CERTIFICATE-----"
    private val sampleKeyPem = "-----BEGIN PRIVATE KEY-----\nTESTKEY\n-----END PRIVATE KEY-----"
    private val sampleCaPem = "-----BEGIN CERTIFICATE-----\nTESTCA\n-----END CERTIFICATE-----"

    private class FakeSecretCipher : SecretCipher {
        var encryptCalls: Int = 0
        var decryptCalls: Int = 0

        override fun encrypt(plainText: String): String {
            encryptCalls++
            val encoded = Base64.getEncoder().encodeToString(plainText.toByteArray(Charsets.UTF_8))
            return "ENC_V1:$encoded"
        }

        override fun decrypt(cipherText: String): String {
            decryptCalls++
            require(cipherText.startsWith("ENC_V1:")) { "Corrupted ciphertext" }
            val raw = cipherText.removePrefix("ENC_V1:")
            return String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
        }
    }

    private suspend fun withTempStore(
        cipher: SecretCipher = FakeSecretCipher(),
        file: File = File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb"),
        block: suspend (EncryptedConfigStore, DataStore<Preferences>) -> Unit
    ) {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val dataStore = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() },
            scope = scope
        )
        try {
            block(EncryptedConfigStore(dataStore, cipher), dataStore)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun encryptedConfigStoreRoundTripAndClear() = runTest {
        val cipher = FakeSecretCipher()
        withTempStore(cipher) { store, dataStore ->
            val initial = store.currentConfig()
            assertEquals("", initial.apiKey)
            assertFalse(initial.isVehicleConfigured)

            val input = LocalBackendConfig(
                brand = "onvo",
                listenPort = 18080,
                apiKey = "  $validApiKey  ",
                controlApiKey = validControlKey,
                bearerToken = "Bearer test_bearer_token_123",
                vehicleId = "veh_123",
                deviceId = "0123456789abcdef0123456789abcdef",
                appId = "10002",
                appVersion = "2.10.0",
                modelType = "L90",
                signingSalt = "salt_value_abc",
                controlPin = "123456\n",
                clientCertPem = sampleCertPem,
                clientKeyPem = sampleKeyPem,
                serverCaPem = sampleCaPem
            )

            val savedResult = store.save(input)
            assertTrue(savedResult.isSuccess)
            assertEquals(1, cipher.encryptCalls)

            val rawPrefs = dataStore.data.first()
            val storedCipherText = rawPrefs[stringPreferencesKey("encrypted_config_v1")].orEmpty()
            assertTrue(storedCipherText.startsWith("ENC_V1:"))
            assertFalse(storedCipherText.contains("test_bearer_token_123"))

            val loaded = store.currentConfig()
            assertEquals(Brand.ONVO, loaded.resolvedBrand)
            assertEquals(18080, loaded.listenPort)
            assertEquals(validApiKey, loaded.apiKey)
            assertEquals(validControlKey, loaded.controlApiKey)
            assertEquals("test_bearer_token_123", loaded.bearerToken)
            assertEquals("123456", loaded.controlPin)
            assertEquals(sampleCertPem, loaded.clientCertPem)
            assertTrue(loaded.isVehicleConfigured)
            assertTrue(loaded.isControlConfigured)
            assertTrue(loaded.isPinConfigured)
            assertTrue(cipher.decryptCalls >= 1)

            store.clear()
            val afterClear = store.currentConfig()
            assertEquals("", afterClear.apiKey)
            assertEquals("", afterClear.bearerToken)
            assertFalse(afterClear.isVehicleConfigured)
        }
    }

    @Test
    fun updateBearerTokenPreservesExistingFields() = runTest {
        withTempStore { store, _ ->
            val base = LocalBackendConfig(
                brand = "onvo",
                listenPort = 8080,
                apiKey = validApiKey,
                controlApiKey = validControlKey,
                bearerToken = "old_token",
                vehicleId = "veh_001",
                deviceId = "abcdef0123456789abcdef0123456789",
                appId = "10002",
                signingSalt = "test_salt",
                controlPin = "654321",
                clientCertPem = sampleCertPem,
                clientKeyPem = sampleKeyPem,
                serverCaPem = sampleCaPem
            )
            assertTrue(store.save(base).isSuccess)

            store.updateBearerToken("  Bearer fresh_token_xyz  ")
            val updated = store.configFlow.first()
            assertEquals("fresh_token_xyz", updated.bearerToken)
            assertEquals(validApiKey, updated.apiKey)
            assertEquals(validControlKey, updated.controlApiKey)
            assertEquals("veh_001", updated.vehicleId)
            assertEquals("654321", updated.controlPin)
            assertEquals(sampleCertPem, updated.clientCertPem)
        }
    }

    @Test
    fun loginSurvivesReopeningTheSameStore() = runTest {
        val file = File(tempFolder.root, "restart.preferences_pb")
        val base = LocalBackendConfig(brand = "nio", apiKey = validApiKey, vehicleId = "veh_001",
            deviceId = "abcdef0123456789abcdef0123456789", appId = "10002")
        withTempStore(file = file) { store, _ ->
            store.save(base).getOrThrow()
            store.updateBearerToken("Bearer fresh_token")
        }
        withTempStore(file = file) { store, _ ->
            val expected = LocalBackendConfig.validate(base).getOrThrow().copy(bearerToken = "fresh_token")
            assertEquals(expected, store.currentConfig())
            assertTrue(store.currentConfig().isVehicleConfigured)
        }
    }

    @Test
    fun lateLoginCannotRestoreClearedConfig() = runTest {
        withTempStore { store, dataStore ->
            store.save(LocalBackendConfig(apiKey = validApiKey)).getOrThrow()
            store.clear()
            assertTrue(runCatching { store.updateBearerToken("late_token") }.isFailure)
            assertTrue(dataStore.data.first().asMap().isEmpty())
        }
    }

    @Test
    fun unreadableConfigIsNotReplacedByLogin() = runTest {
        withTempStore { store, dataStore ->
            val key = stringPreferencesKey("encrypted_config_v1")
            dataStore.edit { it[key] = "unreadable" }
            assertTrue(runCatching { store.updateBearerToken("late_token") }.isFailure)
            assertEquals("unreadable", dataStore.data.first()[key])
        }
    }

    @Test
    fun emptyLoginTokenCannotEraseStoredToken() = runTest {
        withTempStore { store, _ ->
            store.save(LocalBackendConfig(brand = "nio", apiKey = validApiKey, bearerToken = "old_token")).getOrThrow()
            assertTrue(runCatching { store.updateBearerToken("  ") }.isFailure)
            assertEquals("old_token", store.currentConfig().bearerToken)
        }
    }

    @Test
    fun startupInitializesOnceAndPreservesUnreadableConfig() = runTest {
        withTempStore { store, dataStore ->
            val first = store.loadOrInitialize()
            assertTrue(first.apiKey.isNotBlank())
            assertTrue(first.controlApiKey.isNotBlank() && first.controlApiKey != first.apiKey)
            assertEquals(first, store.loadOrInitialize())
            val key = stringPreferencesKey("encrypted_config_v1")
            dataStore.edit { it[key] = "unreadable" }
            assertTrue(runCatching { store.loadOrInitialize() }.isFailure)
            assertEquals("unreadable", dataStore.data.first()[key])
        }
    }

    @Test
    fun corruptedCiphertextFallsBackSafely() = runTest {
        withTempStore { store, dataStore ->
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("encrypted_config_v1")] = "NOT_VALID_CIPHERTEXT"
            }
            val recovered = store.currentConfig()
            assertEquals(LocalBackendConfig(), recovered)
        }
    }

    @Test
    fun configValidationRejectsInvalidInputsAndAcceptsValidDefaults() {
        val badPort = LocalBackendConfig.validate(
            LocalBackendConfig(apiKey = validApiKey, listenPort = 80)
        )
        assertTrue(badPort.isFailure)

        val sameKeys = LocalBackendConfig.validate(
            LocalBackendConfig(apiKey = validApiKey, controlApiKey = validApiKey)
        )
        assertTrue(sameKeys.isFailure)

        val shortKey = LocalBackendConfig.validate(
            LocalBackendConfig(apiKey = "too_short")
        )
        assertTrue(shortKey.isFailure)

        val onvoMissingSalt = LocalBackendConfig.validate(
            LocalBackendConfig(
                brand = "onvo",
                apiKey = validApiKey,
                bearerToken = "tok_1",
                vehicleId = "veh_1",
                appId = "10002",
                signingSalt = ""
            )
        )
        assertTrue(onvoMissingSalt.isFailure)

        val badPem = LocalBackendConfig.validate(
            LocalBackendConfig(
                brand = "nio",
                apiKey = validApiKey,
                clientCertPem = "not a pem"
            )
        )
        assertTrue(badPem.isFailure)

        val badLeafSha = LocalBackendConfig.validate(
            LocalBackendConfig(
                brand = "nio",
                apiKey = validApiKey,
                controlLeafSha256Override = "xyz"
            )
        )
        assertTrue(badLeafSha.isFailure)

        val validNio = LocalBackendConfig.validate(
            LocalBackendConfig(
                brand = "nio",
                apiKey = validApiKey,
                appVersion = "",
                modelType = "",
                controlPin = "112233\r\n"
            )
        )
        assertTrue(validNio.isSuccess)
        val nioCfg = validNio.getOrThrow()
        assertEquals("10002", nioCfg.appId)
        assertEquals("6.9.0", nioCfg.appVersion)
        assertEquals("ET5T", nioCfg.modelType)
        assertEquals("112233", nioCfg.controlPin)

        val importedNioDefaults = LocalBackendConfig.parseImportJson(
            """{"brand":"nio","apiKey":"$validApiKey"}"""
        )
        assertTrue(importedNioDefaults.isSuccess)
        val importedNio = importedNioDefaults.getOrThrow()
        assertEquals("10002", importedNio.appId)
        assertEquals("6.9.0", importedNio.appVersion)
        assertEquals("ET5T", importedNio.modelType)
    }

    @Test
    fun parseImportJsonSupportsSnakeCaseAndAutoGeneratesKeys() {
        val json = """
            {
              "NIO_BRAND": "onvo",
              "listen_port": 9090,
              "NIO_BEARER_TOKEN": "Bearer imported_tok",
              "NIO_VEHICLE_ID": "veh_999",
              "NIO_DEVICE_ID": "00112233445566778899aabbccddeeff",
              "NIO_APP_ID": "10003",
              "NIO_SIGNING_SALT": "imported_salt",
              "pin": "246810",
              "client_cert_pem": "-----BEGIN CERTIFICATE-----\nTESTCERT\n-----END CERTIFICATE-----",
              "client_key_pem": "-----BEGIN PRIVATE KEY-----\nTESTKEY\n-----END PRIVATE KEY-----",
              "server_ca_pem": "-----BEGIN CERTIFICATE-----\nTESTCA\n-----END CERTIFICATE-----"
            }
        """.trimIndent()

        val parsed = LocalBackendConfig.parseImportJson(json)
        assertTrue(parsed.isSuccess)
        val cfg = parsed.getOrThrow()
        assertEquals("onvo", cfg.brand)
        assertEquals(9090, cfg.listenPort)
        assertEquals(64, cfg.apiKey.length)
        assertEquals(64, cfg.controlApiKey.length)
        assertTrue(cfg.apiKey != cfg.controlApiKey)
        assertEquals("imported_tok", cfg.bearerToken)
        assertEquals("246810", cfg.controlPin)
        assertTrue(cfg.isControlConfigured)
        assertTrue(cfg.isPinConfigured)
    }
}
