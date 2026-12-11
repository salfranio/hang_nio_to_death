package com.shuto.happyvalley.niolocalbackend.crypto

import com.shuto.happyvalley.niolocalbackend.config.BrandProfile
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class NioCryptoTest {

    @Test
    fun nioMd5SigningMatchesVehicleAndProviderVectors() {
        val nio = BrandProfile.nio()
        val vehicleUrl = NioCrypto.signVehicleOrStationGet(
            rawUrl = "https://icar.nio.com/example?field=special&field=connection&region=cn",
            bearerToken = "test-token",
            timestampSeconds = 1_700_000_000L,
            brand = nio
        )
        assertNull(vehicleUrl.queryParameter("hash_type"))
        assertEquals("3e94fd040a5542f97f713fdba331960c", vehicleUrl.queryParameter("sign"))

        val stationUrl = NioCrypto.signVehicleOrStationGet(
            rawUrl = "https://app.nio.com/nio/app/bff/map/resources/v1/swap/detail?z=2&sign=old&a=1&timestamp=0",
            bearerToken = "token",
            timestampSeconds = 1_700_000_000L,
            brand = nio
        )
        assertEquals("1700000000", stationUrl.queryParameter("timestamp"))
        assertEquals("3601421c22cb77292759bcda60ba3653", stationUrl.queryParameter("sign"))
    }

    @Test
    fun nioSmsAndControlSigningMatchRustVectors() {
        val nio = BrandProfile.nio()
        val device = "a".repeat(32)
        val smsUrl = NioCrypto.signLoginPost(
            origin = nio.appOrigin,
            path = nio.smsPath,
            brand = nio,
            queryPairs = listOf(
                "app_id" to "10002",
                "region" to "cn",
                "lang" to "zh-CN",
                "app_ver" to "6.9.0",
                "timestamp" to "1700000000",
                "device_id" to device
            ),
            form = listOf(
                "classifier" to "login",
                "client_id" to device,
                "country_code" to "86",
                "device_id" to device,
                "mobile" to "IPPex/GQGfxQsJle8zdUaQ==",
                "nonce" to "A".repeat(32),
                "terminal" to """{"model":"iPad","name":"iPad"}"""
            )
        )
        assertEquals("962bf54bd43c41ebc93bb6fbcbbcb93c", smsUrl.queryParameter("sign"))

        val controlUrl = NioCrypto.signControlRequest(
            origin = nio.controlOrigin,
            method = "POST",
            path = "/api/1/vehicle/v/command/turn_on_air_conditioner",
            brand = nio,
            appId = "10002",
            region = "cn",
            language = "zh-CN",
            appVersion = "6.9.0",
            deviceId = "d",
            bearerToken = "test-token",
            timestampSeconds = 1_700_000_000L,
            extraQuery = emptyList(),
            form = listOf(
                "device_id" to "d",
                "operation_confirmed" to "false",
                "temperature" to "24"
            )
        )
        assertEquals("da0c05ce8d5ac29562559ab44d98df60", controlUrl.queryParameter("sign"))
    }

    @Test
    fun onvoSha256SigningMatchesExpectedMaterialAndAddsHashType() {
        val onvo = BrandProfile.onvo("onvo-test-salt")

        val getUrl = NioCrypto.signVehicleOrStationGet(
            rawUrl = "https://icar.onvo.cn/example?field=special&field=connection&region=cn",
            bearerToken = "test-token",
            timestampSeconds = 1_700_000_000L,
            brand = onvo
        )
        assertEquals("sha256", getUrl.queryParameter("hash_type"))
        val getSign = getUrl.queryParameter("sign")!!
        assertEquals(64, getSign.length)
        assertTrue(getSign.all { it in '0'..'9' || it in 'a'..'f' })

        val controlUrl = NioCrypto.signControlRequest(
            origin = onvo.controlOrigin,
            method = "POST",
            path = "/api/1/vehicle/onvo-veh-1/command/turn_on_air_conditioner",
            brand = onvo,
            appId = "101549",
            region = "cn",
            language = "zh-CN",
            appVersion = "2.10.0",
            deviceId = "onvo-dev-1",
            bearerToken = "onvo-test-token",
            timestampSeconds = 1_700_000_000L,
            extraQuery = emptyList(),
            form = listOf(
                "device_id" to "onvo-dev-1",
                "operation_confirmed" to "false",
                "temperature" to "22",
                "recirculation" to "1"
            )
        )
        assertEquals("sha256", controlUrl.queryParameter("hash_type"))
        val canonical = listOf(
            "app_id=101549",
            "app_ver=2.10.0",
            "device_id=onvo-dev-1",
            "device_id=onvo-dev-1",
            "hash_type=sha256",
            "lang=zh-CN",
            "operation_confirmed=false",
            "recirculation=1",
            "region=cn",
            "temperature=22",
            "timestamp=1700000000"
        ).joinToString("&")
        val expectedMaterial =
            "POST/api/1/vehicle/onvo-veh-1/command/turn_on_air_conditioner?${canonical}onvo-test-saltBearer onvo-test-token"
        assertEquals(NioCrypto.sha256Hex(expectedMaterial), controlUrl.queryParameter("sign"))

        val loginUrl = NioCrypto.signLoginPost(
            origin = onvo.appOrigin,
            path = onvo.smsPath,
            brand = onvo,
            queryPairs = listOf("timestamp" to "1700000000"),
            form = listOf("device_id" to "a".repeat(32))
        )
        assertEquals("sha256", loginUrl.queryParameter("hash_type"))
        assertEquals(64, loginUrl.queryParameter("sign")!!.length)

        val nearbyUrl = NioCrypto.signNearbyPost(
            brand = onvo,
            queryPairs = listOf("timestamp" to "1700000000"),
            jsonBody = """{"latitude":31.2,"longitude":121.4}""",
            bearerToken = "onvo-test-token"
        )
        assertEquals("sha256", nearbyUrl.queryParameter("hash_type"))
        assertEquals(64, nearbyUrl.queryParameter("sign")!!.length)
    }

    @Test
    fun stationSearchSignsDecodedChineseValueAndPercentEncodesWireQuery() {
        val onvo = BrandProfile.onvo("onvo-salt")
        val url = NioCrypto.signVehicleOrStationGet(
            origin = onvo.appOrigin,
            path = onvo.stationSearchPath,
            queryPairs = listOf("keywords" to "红星美凯龙"),
            bearerToken = "tok",
            timestampSeconds = 1_700_000_000L,
            brand = onvo
        )
        assertTrue(url.toString().contains("keywords=%E7%BA%A2%E6%98%9F"))
        val expectedMaterial =
            "GET${onvo.stationSearchPath}?hash_type=sha256&keywords=红星美凯龙&timestamp=1700000000onvo-saltBearer tok"
        assertEquals(NioCrypto.sha256Hex(expectedMaterial), url.queryParameter("sign"))
    }

    @Test
    fun mobileAes256AndResponseAes128DecryptMatchVectors() {
        val nio = BrandProfile.nio()
        val encryptedMobile = NioCrypto.encryptMobileAes256Cbc(
            mobile = "13800138000",
            key = nio.mobileAesKeyBytes(),
            iv = nio.mobileAesIvBytes()
        )
        assertEquals("IPPex/GQGfxQsJle8zdUaQ==", encryptedMobile)

        val onvo = BrandProfile.onvo("salt")
        for (profile in listOf(nio, onvo)) {
            val plaintext = """{"name":"station","battery":{"battery_list":[]}}""".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(profile.responseAesKeyBytes(), "AES"),
                IvParameterSpec(profile.responseAesIvBytes())
            )
            val encoded = Base64.getEncoder().encodeToString(cipher.doFinal(plaintext))
            val decrypted = NioCrypto.decryptResponseAes128Cbc(
                ciphertextBase64 = encoded,
                key = profile.responseAesKeyBytes(),
                iv = profile.responseAesIvBytes()
            )
            assertArrayEquals(plaintext, decrypted)
        }
    }

    @Test
    fun encryptPinRoundTripVerifiesOaepSha3256AndMgf1Sha256WithUrlSafePadding() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val pubDerB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val pubPem = "-----BEGIN PUBLIC KEY-----\n$pubDerB64\n-----END PUBLIC KEY-----\n"

        val cipherPem = NioCrypto.encryptPin("123456", pubPem)
        val cipherRaw = NioCrypto.encryptPin("123456", pubDerB64)
        // Random OAEP seed produces distinct ciphertexts and URL-safe Base64 WITH '=' padding.
        assertNotEquals(cipherPem, cipherRaw)
        assertTrue(cipherPem.endsWith("="))
        assertFalse(cipherPem.contains('+'))
        assertFalse(cipherPem.contains('/'))

        val encryptedBytes = Base64.getUrlDecoder().decode(cipherPem)
        assertEquals(256, encryptedBytes.size)

        val rsaPriv = kp.private as java.security.interfaces.RSAPrivateKey
        val decryptedInt = BigInteger(1, encryptedBytes).modPow(rsaPriv.privateExponent, rsaPriv.modulus)
        val rawDecrypted = decryptedInt.toByteArray()
        val stripped = if (rawDecrypted.size > 1 && rawDecrypted[0] == 0.toByte()) {
            rawDecrypted.copyOfRange(1, rawDecrypted.size)
        } else {
            rawDecrypted
        }
        val encoded = ByteArray(256)
        System.arraycopy(stripped, 0, encoded, 256 - stripped.size, stripped.size)

        assertEquals(0.toByte(), encoded[0])
        val seed = encoded.copyOfRange(1, 33)
        val block = encoded.copyOfRange(33, 256)

        val seedMask = NioCrypto.mgf1Sha256(block, 32)
        for (i in seed.indices) {
            seed[i] = (seed[i].toInt() xor seedMask[i].toInt()).toByte()
        }
        val blockMask = NioCrypto.mgf1Sha256(seed, block.size)
        for (i in block.indices) {
            block[i] = (block[i].toInt() xor blockMask[i].toInt()).toByte()
        }

        val expectedEmptySha3 = NioCrypto.sha3_256(ByteArray(0))
        assertArrayEquals(expectedEmptySha3, block.copyOfRange(0, 32))

        val sepIdx = (32 until block.size).first { block[it] != 0.toByte() }
        assertEquals(0x01.toByte(), block[sepIdx])
        val recoveredMsg = String(block.copyOfRange(sepIdx + 1, block.size), Charsets.US_ASCII)

        // '1' -> code 49 -> 49 % 10 == 9 -> salt "9341dc8b84bb422598a890273a28fe09"
        val expectedDigestHex = NioCrypto.sha3_256(
            "1234569341dc8b84bb422598a890273a28fe09".toByteArray(Charsets.UTF_8)
        ).joinToString("") { "%02x".format(it) }
        assertEquals(expectedDigestHex, recoveredMsg)
    }

    @Test
    fun pinnedIcarTlsValidatesMtlsAndLeafPinWithoutSan() {
        NioCrypto.ensureBouncyCastleProvider()
        val bc = BouncyCastleProvider()
        val now = Instant.now()
        val notBefore = Date.from(now.minusSeconds(3600))
        val notAfter = Date.from(now.plusSeconds(86400))

        // Generate CA keypair + self-signed CA cert
        val ecGen = KeyPairGenerator.getInstance("EC", bc)
        ecGen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val caKp = ecGen.generateKeyPair()
        val caSubject = X500Name("CN=Test NIO CA")
        val caBuilder = JcaX509v3CertificateBuilder(
            caSubject,
            BigInteger.valueOf(1),
            notBefore,
            notAfter,
            caSubject,
            caKp.public
        )
        caBuilder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        val caCert = JcaX509CertificateConverter().setProvider(bc)
            .getCertificate(caBuilder.build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(bc).build(caKp.private)))

        // Generate server leaf cert WITHOUT SAN (like icar.nio.com:4430)
        val serverKp = ecGen.generateKeyPair()
        val serverBuilder = JcaX509v3CertificateBuilder(
            caSubject,
            BigInteger.valueOf(2),
            notBefore,
            notAfter,
            X500Name("CN=localhost"),
            serverKp.public
        )
        val serverCert = JcaX509CertificateConverter().setProvider(bc)
            .getCertificate(serverBuilder.build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(bc).build(caKp.private)))

        // Generate client mTLS cert
        val clientKp = ecGen.generateKeyPair()
        val clientBuilder = JcaX509v3CertificateBuilder(
            caSubject,
            BigInteger.valueOf(3),
            notBefore,
            notAfter,
            X500Name("CN=device-client"),
            clientKp.public
        )
        val clientCert = JcaX509CertificateConverter().setProvider(bc)
            .getCertificate(clientBuilder.build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(bc).build(caKp.private)))

        val serverCaPem = toPem(caCert)
        val clientCertPem = toPem(clientCert)
        val clientKeyPem = toPem(clientKp.private)
        val leafPin = NioCrypto.sha256Hex(serverCert.encoded)

        val serverKeyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, charArrayOf())
            setKeyEntry("server", serverKp.private, charArrayOf(), arrayOf(serverCert, caCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverKeyStore, charArrayOf())
        }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val serverSslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, tmf.trustManagers, SecureRandom())
        }

        val server = MockWebServer()
        server.useHttps(serverSslContext.socketFactory, false)
        server.requireClientAuth()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"result_code":"success"}"""))
        server.start()
        try {
            val client = NioCrypto.PinnedIcarTls.buildClient(
                clientCertPem = clientCertPem,
                clientKeyPem = clientKeyPem,
                serverCaPem = serverCaPem,
                expectedHost = server.hostName,
                expectedLeafSha256 = leafPin,
                userAgent = "Onvo/2.10.0"
            )
            client.newCall(Request.Builder().url(server.url("/ping")).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("Onvo/2.10.0", server.takeRequest().getHeader("User-Agent"))
            }

            // Wrong leaf pin must fail closed.
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"result_code":"success"}"""))
            val wrongPinClient = NioCrypto.PinnedIcarTls.buildClient(
                clientCertPem = clientCertPem,
                clientKeyPem = clientKeyPem,
                serverCaPem = serverCaPem,
                expectedHost = server.hostName,
                expectedLeafSha256 = "0".repeat(64),
                userAgent = "Onvo/2.10.0"
            )
            var failed = false
            try {
                wrongPinClient.newCall(Request.Builder().url(server.url("/ping")).get().build()).execute().close()
            } catch (_: javax.net.ssl.SSLException) {
                failed = true
            }
            assertTrue("Expected TLS pin failure", failed)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pinnedIcarTlsParsesEcKeyAndCertWithMatchingStandardEcAlgorithm() {
        NioCrypto.ensureBouncyCastleProvider()
        val bc = BouncyCastleProvider()
        val now = Instant.now()
        val notBefore = Date.from(now.minusSeconds(3600))
        val notAfter = Date.from(now.plusSeconds(86400))

        val ecGen = KeyPairGenerator.getInstance("EC", bc)
        ecGen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val caKp = ecGen.generateKeyPair()
        val clientKp = ecGen.generateKeyPair()

        val caSubject = X500Name("CN=Test Root CA")
        val caBuilder = JcaX509v3CertificateBuilder(
            caSubject,
            BigInteger.valueOf(10),
            notBefore,
            notAfter,
            caSubject,
            caKp.public
        )
        caBuilder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        val caCert = JcaX509CertificateConverter().setProvider(bc)
            .getCertificate(caBuilder.build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(bc).build(caKp.private)))

        val clientBuilder = JcaX509v3CertificateBuilder(
            caSubject,
            BigInteger.valueOf(11),
            notBefore,
            notAfter,
            X500Name("CN=Mobile"),
            clientKp.public
        )
        val clientCert = JcaX509CertificateConverter().setProvider(bc)
            .getCertificate(clientBuilder.build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(bc).build(caKp.private)))

        val fullchainPem = toPem(clientCert) + toPem(caCert)
        val pkcs8KeyPem = toPem(clientKp.private)
        val pkInfo = org.bouncycastle.asn1.pkcs.PrivateKeyInfo.getInstance(clientKp.private.encoded)
        val sec1Bytes = pkInfo.parsePrivateKey().toASN1Primitive().encoded
        val sec1Writer = StringWriter()
        JcaPEMWriter(sec1Writer).use {
            it.writeObject(org.bouncycastle.util.io.pem.PemObject("EC PRIVATE KEY", sec1Bytes))
        }
        val sec1KeyPem = sec1Writer.toString()
        assertTrue(sec1KeyPem.contains("BEGIN EC PRIVATE KEY"))

        val parsedCerts = NioCrypto.PinnedIcarTls.parseCertificates(fullchainPem)
        assertEquals(2, parsedCerts.size)
        assertEquals("EC", parsedCerts[0].publicKey.algorithm)

        for (keyPem in listOf(pkcs8KeyPem, sec1KeyPem)) {
            val parsedKey = NioCrypto.PinnedIcarTls.parsePrivateKey(keyPem)
            // Must use standard JCA "EC" rather than BouncyCastle's "ECDSA" so Android KeyStore.setKeyEntry matches cert[0].publicKey.algorithm.
            assertEquals("EC", parsedKey.algorithm)
            assertEquals(parsedCerts[0].publicKey.algorithm, parsedKey.algorithm)

            val ks = KeyStore.getInstance("PKCS12").apply {
                load(null, charArrayOf())
                setKeyEntry("client", parsedKey, charArrayOf(), parsedCerts.toTypedArray())
            }
            assertTrue(ks.containsAlias("client"))
        }

        val client = NioCrypto.PinnedIcarTls.buildClient(
            clientCertPem = fullchainPem,
            clientKeyPem = pkcs8KeyPem,
            serverCaPem = toPem(caCert),
            expectedHost = "icar.onvo.cn",
            expectedLeafSha256 = "a".repeat(64),
            userAgent = "Onvo/2.10.0"
        )
        assertNotEquals(null, client.sslSocketFactory)
    }

    private fun toPem(obj: Any): String {
        val sw = StringWriter()
        JcaPEMWriter(sw).use { writer ->
            if (obj is PrivateKey) {
                writer.writeObject(org.bouncycastle.openssl.jcajce.JcaPKCS8Generator(obj, null))
            } else {
                writer.writeObject(obj)
            }
        }
        return sw.toString()
    }
}
