package com.shuto.happyvalley.niolocalbackend.crypto

import com.shuto.happyvalley.niolocalbackend.config.BrandProfile
import com.shuto.happyvalley.niolocalbackend.config.SignHashType
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.bouncycastle.asn1.edec.EdECObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

object NioCrypto {
    private val bcProvider = BouncyCastleProvider()
    private val secureRandom = SecureRandom()

    private val providerInit: Unit by lazy {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(bcProvider)
        }
    }

    private val PIN_SALTS = arrayOf(
        "2976ae25f6b04f719f351e2fd890fa50",
        "ed8abe8d1fc3456a8a1e366151c2a6b7",
        "6b10b3f89d1c4bfa8199ff3f74aa2887",
        "a76d51834a4f4609a38d1a0f5e3d6465",
        "e6be849e07c64511a17b777743021af3",
        "3edb5e23e8b34f848af4888feb169e9b",
        "c527b8e5816346c6a586e7ea9db27fa5",
        "bb719cd4f60d4567a19103187e855b30",
        "85c9ff17d6cf46bbbea8e8671d25a944",
        "9341dc8b84bb422598a890273a28fe09"
    )

    fun ensureBouncyCastleProvider() {
        providerInit
    }

    fun md5Hex(material: String): String = digestHex("MD5", material.toByteArray(Charsets.UTF_8))

    fun sha256Hex(material: String): String = digestHex("SHA-256", material.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String = digestHex("SHA-256", bytes)

    fun digestHex(hashType: SignHashType, material: String): String = when (hashType) {
        SignHashType.MD5 -> md5Hex(material)
        SignHashType.SHA256 -> sha256Hex(material)
    }

    private fun digestHex(algorithm: String, data: ByteArray): String {
        val digest = MessageDigest.getInstance(algorithm).digest(data)
        return toLowerHex(digest)
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }

    /** RFC 3986 percent-encoding matching `vehicle_control.rs::quote`. */
    fun quoteRfc3986(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val ch = b.toInt() and 0xFF
            val isUnreserved = (ch in 'A'.code..'Z'.code) ||
                (ch in 'a'.code..'z'.code) ||
                (ch in '0'.code..'9'.code) ||
                ch == '-'.code || ch == '_'.code || ch == '.'.code || ch == '~'.code
            if (isUnreserved) {
                sb.append(ch.toChar())
            } else {
                sb.append('%')
                sb.append("0123456789ABCDEF"[ch ushr 4])
                sb.append("0123456789ABCDEF"[ch and 0x0F])
            }
        }
        return sb.toString()
    }

    /** WHATWG `application/x-www-form-urlencoded` matching Rust `url::form_urlencoded`. */
    fun formUrlEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val ch = b.toInt() and 0xFF
            val isKeep = (ch in 'A'.code..'Z'.code) ||
                (ch in 'a'.code..'z'.code) ||
                (ch in '0'.code..'9'.code) ||
                ch == '*'.code || ch == '-'.code || ch == '.'.code || ch == '_'.code
            when {
                isKeep -> sb.append(ch.toChar())
                ch == ' '.code -> sb.append('+')
                else -> {
                    sb.append('%')
                    sb.append("0123456789ABCDEF"[ch ushr 4])
                    sb.append("0123456789ABCDEF"[ch and 0x0F])
                }
            }
        }
        return sb.toString()
    }

    /**
     * Signs GET vehicle/station requests matching `vehicle.rs`, `provider.rs`, and `station_search.rs`.
     * Strips any stale `sign` and `timestamp` parameters, injects `timestamp` (and `hash_type=sha256` on SHA-256 brands),
     * sorts decoded `(key, value)` pairs, and appends `sign`.
     */
    fun signVehicleOrStationGet(
        origin: String,
        path: String,
        queryPairs: List<Pair<String, String>>,
        bearerToken: String,
        timestampSeconds: Long,
        brand: BrandProfile
    ): HttpUrl {
        require(path.startsWith("/") && !path.contains('?') && !path.contains('#')) {
            "Invalid API path: $path"
        }
        val effectivePairs = queryPairs
            .filterNot { (k, _) -> k.equals("sign", ignoreCase = true) || k.equals("timestamp", ignoreCase = true) }
            .toMutableList()
        effectivePairs.add("timestamp" to timestampSeconds.toString())
        brand.signHashType.queryParam()?.let { (key, value) ->
            if (effectivePairs.none { (k, _) -> k.equals(key, ignoreCase = true) }) {
                effectivePairs.add(key to value)
            }
        }

        val canonical = effectivePairs
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<Pair<String, String>>>(
                    { it.value.first },
                    { it.value.second },
                    { it.index }
                )
            )
            .joinToString("&") { "${it.value.first}=${it.value.second}" }

        val material = "GET$path?$canonical${brand.signingSalt}Bearer $bearerToken"
        val sign = digestHex(brand.signHashType, material)

        val builder = "${origin.trimEnd('/')}$path".toHttpUrl().newBuilder()
        for ((k, v) in effectivePairs) {
            builder.addQueryParameter(k, v)
        }
        builder.addQueryParameter("sign", sign)
        return builder.build()
    }

    fun signVehicleOrStationGet(
        rawUrl: String,
        bearerToken: String,
        timestampSeconds: Long,
        brand: BrandProfile
    ): HttpUrl {
        val parsed = rawUrl.toHttpUrl()
        val origin = buildString {
            append(parsed.scheme).append("://").append(parsed.host)
            val isDefaultPort = (parsed.scheme == "https" && parsed.port == 443) ||
                (parsed.scheme == "http" && parsed.port == 80)
            if (!isDefaultPort) {
                append(':').append(parsed.port)
            }
        }
        val existingPairs = (0 until parsed.querySize).map { idx ->
            parsed.queryParameterName(idx) to (parsed.queryParameterValue(idx) ?: "")
        }
        return signVehicleOrStationGet(
            origin = origin,
            path = parsed.encodedPath,
            queryPairs = existingPairs,
            bearerToken = bearerToken,
            timestampSeconds = timestampSeconds,
            brand = brand
        )
    }

    /**
     * Signs POST `around/recall` nearby station lookup matching `nearby_stations.rs`.
     */
    fun signNearbyPost(
        brand: BrandProfile,
        queryPairs: List<Pair<String, String>>,
        jsonBody: String,
        bearerToken: String
    ): HttpUrl {
        val effectiveQuery = queryPairs.toMutableList()
        brand.signHashType.queryParam()?.let { (key, value) ->
            if (effectiveQuery.none { (k, _) -> k.equals(key, ignoreCase = true) }) {
                effectiveQuery.add(key to value)
            }
        }
        val canonical = effectiveQuery
            .map { (k, v) -> "${formUrlEncode(k)}=${formUrlEncode(v)}" }
            .toMutableList()
        canonical.add("jsonBody=$jsonBody")
        canonical.sort()

        val material = "POST${brand.nearbyAroundPath}?${canonical.joinToString("&")}${brand.signingSalt}Bearer $bearerToken"
        val sign = digestHex(brand.signHashType, material)

        val builder = "${brand.appOrigin.trimEnd('/')}${brand.nearbyAroundPath}".toHttpUrl().newBuilder()
        for ((k, v) in effectiveQuery) {
            builder.addQueryParameter(k, v)
        }
        builder.addQueryParameter("sign", sign)
        return builder.build()
    }

    /**
     * Signs vehicle-control / issuer requests matching `vehicle_control.rs::signed_url_with_token`.
     */
    fun signControlRequest(
        origin: String,
        method: String,
        path: String,
        brand: BrandProfile,
        appId: String,
        region: String,
        language: String,
        appVersion: String,
        deviceId: String,
        bearerToken: String,
        timestampSeconds: Long,
        extraQuery: List<Pair<String, String>> = emptyList(),
        form: List<Pair<String, String>>? = null
    ): HttpUrl {
        require(path.startsWith("/") && !path.contains('?') && !path.contains('#')) {
            "Invalid control path: $path"
        }
        val pairs = mutableListOf(
            "app_id" to appId,
            "region" to region,
            "lang" to language,
            "app_ver" to appVersion,
            "timestamp" to timestampSeconds.toString(),
            "device_id" to deviceId
        )
        pairs.addAll(extraQuery)
        brand.signHashType.queryParam()?.let { (key, value) ->
            if (pairs.none { (k, _) -> k.equals(key, ignoreCase = true) }) {
                pairs.add(key to value)
            }
        }

        val canonical = pairs
            .map { (k, v) -> "${quoteRfc3986(k)}=${quoteRfc3986(v)}" }
            .toMutableList()
        if (form != null) {
            form.filter { (k, _) -> k.isNotEmpty() }
                .forEach { (k, v) -> canonical.add("$k=$v") }
        }
        canonical.sort()

        val material = "${method.uppercase()}$path?${canonical.joinToString("&")}${brand.signingSalt}Bearer $bearerToken"
        val sign = digestHex(brand.signHashType, material)

        val builder = "${origin.trimEnd('/')}$path".toHttpUrl().newBuilder()
        for ((k, v) in pairs) {
            builder.addQueryParameter(k, v)
        }
        builder.addQueryParameter("sign", sign)
        return builder.build()
    }

    /**
     * Signs SMS/Login POST requests matching `nio_login.rs::signed_url_with` (no `Bearer` suffix).
     */
    fun signLoginPost(
        origin: String,
        path: String,
        brand: BrandProfile,
        queryPairs: List<Pair<String, String>>,
        form: List<Pair<String, String>>
    ): HttpUrl {
        require(path.startsWith("/") && !path.contains('?') && !path.contains('#')) {
            "Invalid login path: $path"
        }
        val effectiveQuery = queryPairs.toMutableList()
        brand.loginHashType.queryParam()?.let { (key, value) ->
            if (effectiveQuery.none { (k, _) -> k.equals(key, ignoreCase = true) }) {
                effectiveQuery.add(key to value)
            }
        }
        val canonical = effectiveQuery
            .map { (k, v) -> "${formUrlEncode(k)}=${formUrlEncode(v)}" }
            .toMutableList()
        form.forEach { (k, v) -> canonical.add("$k=$v") }
        canonical.sort()

        val material = "POST$path?${canonical.joinToString("&")}${brand.signingSalt}"
        val sign = digestHex(brand.loginHashType, material)

        val builder = "${origin.trimEnd('/')}$path".toHttpUrl().newBuilder()
        for ((k, v) in effectiveQuery) {
            builder.addQueryParameter(k, v)
        }
        builder.addQueryParameter("sign", sign)
        return builder.build()
    }

    fun decryptResponseAes128Cbc(
        ciphertextBase64: String,
        key: ByteArray,
        iv: ByteArray
    ): ByteArray {
        val raw = Base64.getDecoder().decode(ciphertextBase64.replace(Regex("\\s"), ""))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(raw)
    }

    fun decryptResponseAes128Cbc(
        ciphertextBase64: String,
        key: String,
        iv: String
    ): ByteArray = decryptResponseAes128Cbc(
        ciphertextBase64 = ciphertextBase64,
        key = key.toByteArray(Charsets.UTF_8),
        iv = iv.toByteArray(Charsets.UTF_8)
    )

    fun encryptMobileAes256Cbc(
        mobile: String,
        key: ByteArray,
        iv: ByteArray
    ): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(mobile.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(encrypted)
    }

    fun encryptMobileAes256Cbc(
        mobile: String,
        key: String,
        iv: String
    ): String = encryptMobileAes256Cbc(
        mobile = mobile,
        key = key.toByteArray(Charsets.UTF_8),
        iv = iv.toByteArray(Charsets.UTF_8)
    )

    fun sha3_256(data: ByteArray): ByteArray {
        val digest = SHA3Digest(256)
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    fun mgf1Sha256(seed: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        val sha256 = SHA256Digest()
        val hashBuf = ByteArray(32)
        val counterBytes = ByteArray(4)
        var offset = 0
        var counter = 0
        while (offset < length) {
            counterBytes[0] = (counter ushr 24).toByte()
            counterBytes[1] = (counter ushr 16).toByte()
            counterBytes[2] = (counter ushr 8).toByte()
            counterBytes[3] = counter.toByte()
            sha256.reset()
            sha256.update(seed, 0, seed.size)
            sha256.update(counterBytes, 0, 4)
            sha256.doFinal(hashBuf, 0)
            val toCopy = minOf(32, length - offset)
            System.arraycopy(hashBuf, 0, out, offset, toCopy)
            offset += toCopy
            counter++
        }
        return out
    }

    /**
     * Encrypts vehicle PIN using NIO/ONVO protocol:
     * `hex(SHA3-256(pin + PIN_SALTS[firstCharCode % 10]))` -> RSAES-OAEP(SHA3-256 label hash, MGF1-SHA256) ->
     * textbook RSA `modPow` -> URL-safe Base64 WITH `=` padding.
     */
    fun encryptPin(pin: String, publicKeyText: String): String {
        ensureBouncyCastleProvider()
        require(pin.isNotEmpty()) { "PIN is empty" }
        val firstCode = pin.codePointAt(0)
        val salt = PIN_SALTS[firstCode % PIN_SALTS.size]
        val saltedDigest = sha3_256("$pin$salt".toByteArray(Charsets.UTF_8))
        val messageBytes = toLowerHex(saltedDigest).toByteArray(Charsets.US_ASCII)

        val rsaKey = parseRsaPublicKey(publicKeyText)
        val keySize = (rsaKey.modulus.bitLength() + 7) / 8
        require(keySize >= 128) { "Invalid RSA public key size: $keySize" }

        val hashSize = 32
        require(messageBytes.size <= keySize - 2 * hashSize - 2) {
            "PIN payload exceeds RSA OAEP capacity"
        }

        val blockLen = keySize - hashSize - 1
        val block = ByteArray(blockLen)
        val lHash = sha3_256(ByteArray(0))
        System.arraycopy(lHash, 0, block, 0, hashSize)
        val separatorIdx = keySize - messageBytes.size - hashSize - 2
        block[separatorIdx] = 0x01
        System.arraycopy(messageBytes, 0, block, separatorIdx + 1, messageBytes.size)

        val seed = ByteArray(hashSize)
        secureRandom.nextBytes(seed)

        val dbMask = mgf1Sha256(seed, blockLen)
        for (i in block.indices) {
            block[i] = (block[i].toInt() xor dbMask[i].toInt()).toByte()
        }

        val seedMask = mgf1Sha256(block, hashSize)
        for (i in seed.indices) {
            seed[i] = (seed[i].toInt() xor seedMask[i].toInt()).toByte()
        }

        val encoded = ByteArray(keySize)
        encoded[0] = 0x00
        System.arraycopy(seed, 0, encoded, 1, hashSize)
        System.arraycopy(block, 0, encoded, 1 + hashSize, blockLen)

        val encodedInt = BigInteger(1, encoded)
        require(encodedInt < rsaKey.modulus) { "OAEP representative >= RSA modulus" }

        val encryptedInt = encodedInt.modPow(rsaKey.publicExponent, rsaKey.modulus)
        val rawCipher = encryptedInt.toByteArray()
        val paddedCipher = bigIntToFixedBytes(rawCipher, keySize)
        return Base64.getUrlEncoder().encodeToString(paddedCipher)
    }

    private fun bigIntToFixedBytes(raw: ByteArray, targetSize: Int): ByteArray {
        val stripped = if (raw.size > 1 && raw[0] == 0.toByte()) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
        require(stripped.size <= targetSize) {
            "RSA ciphertext exceeds modulus byte length (${stripped.size} > $targetSize)"
        }
        if (stripped.size == targetSize) return stripped
        val out = ByteArray(targetSize)
        System.arraycopy(stripped, 0, out, targetSize - stripped.size, stripped.size)
        return out
    }

    private fun parseRsaPublicKey(publicKeyText: String): RSAPublicKey {
        val trimmed = publicKeyText.trim()
        require(trimmed.isNotEmpty()) { "RSA public key is empty" }
        if (trimmed.contains("BEGIN")) {
            PEMParser(StringReader(trimmed)).use { parser ->
                while (true) {
                    val obj = parser.readObject() ?: break
                    when (obj) {
                        is SubjectPublicKeyInfo -> {
                            val pub = KeyFactory.getInstance("RSA")
                                .generatePublic(X509EncodedKeySpec(obj.encoded))
                            return pub as? RSAPublicKey
                                ?: throw IllegalArgumentException("Public key is not RSA")
                        }
                        is PEMKeyPair -> {
                            val pub = KeyFactory.getInstance("RSA")
                                .generatePublic(X509EncodedKeySpec(obj.publicKeyInfo.encoded))
                            return pub as? RSAPublicKey
                                ?: throw IllegalArgumentException("Public key is not RSA")
                        }
                    }
                }
            }
            throw IllegalArgumentException("No RSA public key found in PEM")
        }

        var compact = trimmed.replace(Regex("\\s"), "")
            .replace('-', '+')
            .replace('_', '/')
        while (compact.length % 4 != 0) {
            compact += "="
        }
        val der = Base64.getDecoder().decode(compact)
        val spec = X509EncodedKeySpec(der)
        val pub = KeyFactory.getInstance("RSA").generatePublic(spec)
        return pub as? RSAPublicKey ?: throw IllegalArgumentException("Public key is not RSA")
    }

    object PinnedIcarTls {
        fun parseCertificates(pemText: String): List<X509Certificate> {
            val certFactory = CertificateFactory.getInstance("X.509")
            val certs = mutableListOf<X509Certificate>()
            PEMParser(StringReader(pemText.trim())).use { parser ->
                while (true) {
                    val obj = parser.readObject() ?: break
                    if (obj is X509CertificateHolder) {
                        val cert = certFactory.generateCertificate(ByteArrayInputStream(obj.encoded))
                        certs.add(cert as X509Certificate)
                    }
                }
            }
            require(certs.isNotEmpty()) { "PEM bundle contains no X.509 certificates" }
            return certs
        }

        fun parsePrivateKey(pemText: String): PrivateKey {
            PEMParser(StringReader(pemText.trim())).use { parser ->
                while (true) {
                    val obj = parser.readObject() ?: break
                    val keyInfo = when (obj) {
                        is PrivateKeyInfo -> obj
                        is PEMKeyPair -> obj.privateKeyInfo
                        else -> null
                    } ?: continue

                    val standardAlgorithm = when (keyInfo.privateKeyAlgorithm.algorithm) {
                        X9ObjectIdentifiers.id_ecPublicKey -> "EC"
                        PKCSObjectIdentifiers.rsaEncryption -> "RSA"
                        EdECObjectIdentifiers.id_Ed25519 -> "Ed25519"
                        else -> null
                    }
                    if (standardAlgorithm != null) {
                        val jcaKey = runCatching {
                            KeyFactory.getInstance(standardAlgorithm)
                                .generatePrivate(PKCS8EncodedKeySpec(keyInfo.encoded))
                        }.getOrNull()
                        if (jcaKey != null) {
                            return jcaKey
                        }
                    }
                    return JcaPEMKeyConverter().getPrivateKey(keyInfo)
                }
            }
            throw IllegalArgumentException("PEM does not contain a supported private key")
        }

        fun buildClient(
            clientCertPem: String,
            clientKeyPem: String,
            serverCaPem: String,
            expectedHost: String,
            expectedLeafSha256: String,
            userAgent: String
        ): OkHttpClient {
            ensureBouncyCastleProvider()
            val normalizedPin = expectedLeafSha256.trim().lowercase()
            require(normalizedPin.length == 64 && normalizedPin.all { it in '0'..'9' || it in 'a'..'f' }) {
                "Invalid control leaf SHA-256 fingerprint"
            }

            val clientCerts = parseCertificates(clientCertPem)
            val privateKey = parsePrivateKey(clientKeyPem)
            val caCerts = parseCertificates(serverCaPem)

            val identityStore = KeyStore.getInstance("PKCS12").apply {
                load(null, charArrayOf())
                setKeyEntry("client", privateKey, charArrayOf(), clientCerts.toTypedArray())
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(identityStore, charArrayOf())
            }

            val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                caCerts.forEachIndexed { idx, cert ->
                    setCertificateEntry("ca-$idx", cert)
                }
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trustStore)
            }
            val delegateTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IllegalStateException("No X509TrustManager initialized")

            val pinningTrustManager = object : X509ExtendedTrustManager() {
                private fun verifyLeafAndChain(chain: Array<X509Certificate>, authType: String) {
                    if (chain.isEmpty()) {
                        throw CertificateException("Server presented an empty certificate chain")
                    }
                    val actualLeafSha256 = sha256Hex(chain[0].encoded)
                    if (!actualLeafSha256.equals(normalizedPin, ignoreCase = true)) {
                        throw CertificateException("Server leaf SHA-256 mismatch")
                    }
                    delegateTm.checkServerTrusted(chain, authType)
                }

                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    delegateTm.checkClientTrusted(chain, authType)
                }

                override fun checkClientTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                    socket: Socket
                ) {
                    delegateTm.checkClientTrusted(chain, authType)
                }

                override fun checkClientTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                    engine: SSLEngine
                ) {
                    delegateTm.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    verifyLeafAndChain(chain, authType)
                }

                override fun checkServerTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                    socket: Socket
                ) {
                    verifyLeafAndChain(chain, authType)
                }

                override fun checkServerTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                    engine: SSLEngine
                ) {
                    verifyLeafAndChain(chain, authType)
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = delegateTm.acceptedIssuers
            }

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, arrayOf(pinningTrustManager), secureRandom)
            }

            val hostnameVerifier = HostnameVerifier { hostname, session ->
                if (!hostname.equals(expectedHost, ignoreCase = true)) {
                    return@HostnameVerifier false
                }
                val peerLeaf = runCatching { session.peerCertificates.firstOrNull() }.getOrNull()
                    ?: return@HostnameVerifier false
                sha256Hex(peerLeaf.encoded).equals(normalizedPin, ignoreCase = true)
            }

            return OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .sslSocketFactory(sslContext.socketFactory, pinningTrustManager)
                .hostnameVerifier(hostnameVerifier)
                .addInterceptor { chain ->
                    val req = chain.request().newBuilder()
                        .header("User-Agent", userAgent)
                        .build()
                    chain.proceed(req)
                }
                .build()
        }
    }
}
