package com.shuto.happyvalley.niolocalbackend.config

import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.security.SecureRandom

@Serializable
data class LocalBackendConfig(
    val brand: String = "onvo",
    val listenPort: Int = 8080,
    val apiKey: String = "",
    val controlApiKey: String = "",
    val bearerToken: String = "",
    val vehicleId: String = "",
    val deviceId: String = "",
    val appId: String = "",
    val appVersion: String = "2.10.0",
    val region: String = "cn",
    val language: String = "zh-CN",
    val accountId: String = "",
    val modelType: String = "L90",
    val signingSalt: String = "",
    val controlPin: String = "",
    val clientCertPem: String = "",
    val clientKeyPem: String = "",
    val serverCaPem: String = "",
    val controlLeafSha256Override: String = ""
) {
    val resolvedBrand: Brand
        get() = Brand.parse(brand) ?: Brand.ONVO

    val effectiveAppId: String
        get() = appId.trim().ifEmpty {
            if (resolvedBrand == Brand.NIO) "10002" else ""
        }

    val effectiveAppVersion: String
        get() = appVersion.trim().ifEmpty { toBrandProfile().defaultAppVersion }

    val effectiveModelType: String
        get() = modelType.trim().ifEmpty { toBrandProfile().defaultModelType }

    val normalizedBearerToken: String
        get() = normalizeBearerToken(bearerToken)

    val isLoginConfigured: Boolean
        get() {
            val dev = deviceId.trim()
            val saltOk = resolvedBrand == Brand.NIO || signingSalt.trim().isNotEmpty()
            return dev.length == 32 && dev.all { it.isHexDigit() } && effectiveAppId.isNotEmpty() && saltOk
        }

    val isVehicleConfigured: Boolean
        get() {
            val saltOk = resolvedBrand == Brand.NIO || signingSalt.trim().isNotEmpty()
            return normalizedBearerToken.isNotEmpty() &&
                vehicleId.trim().isNotEmpty() &&
                deviceId.trim().isNotEmpty() &&
                effectiveAppId.isNotEmpty() &&
                saltOk
        }

    val isControlConfigured: Boolean
        get() = isVehicleConfigured &&
            controlApiKey.trim().length >= 32 &&
            controlApiKey.trim() != apiKey.trim() &&
            clientCertPem.trim().isNotEmpty() &&
            clientKeyPem.trim().isNotEmpty() &&
            serverCaPem.trim().isNotEmpty()

    val isPinConfigured: Boolean
        get() = controlPin.trim().isNotEmpty()

    fun toBrandProfile(): BrandProfile {
        val leafOverride = controlLeafSha256Override.trim().ifEmpty { null }
        return BrandProfile.forBrand(
            brand = resolvedBrand,
            signingSalt = signingSalt.trim(),
            controlLeafSha256Override = leafOverride
        )
    }

    companion object {
        private const val MAX_PEM_BYTES = 1024 * 1024
        private val secureRandom = SecureRandom()

        fun generateRandomHexKey(bytes: Int = 32): String {
            require(bytes > 0) { "bytes must be positive" }
            val buf = ByteArray(bytes)
            secureRandom.nextBytes(buf)
            return buf.joinToString(separator = "") { "%02x".format(it) }
        }

        fun normalizeBearerToken(raw: String): String {
            val trimmed = raw.trim()
            val stripped = when {
                trimmed.startsWith("Bearer ", ignoreCase = true) -> trimmed.substring(7)
                else -> trimmed
            }
            return stripped.trim()
        }

        fun validate(config: LocalBackendConfig): Result<LocalBackendConfig> {
            val parsedBrand = Brand.parse(config.brand)
                ?: return Result.failure(IllegalArgumentException("不支持的品牌类型，仅支持 onvo 或 nio"))

            if (config.listenPort !in 1024..65535) {
                return Result.failure(IllegalArgumentException("监听端口必须在 1024 到 65535 之间"))
            }

            val apiKey = config.apiKey.trim()
            validateSecretKey(apiKey, "API Key", allowEmpty = false)
                .getOrElse { return Result.failure(it) }

            val controlApiKey = config.controlApiKey.trim()
            validateSecretKey(controlApiKey, "车控 Key", allowEmpty = true)
                .getOrElse { return Result.failure(it) }

            if (controlApiKey.isNotEmpty() && controlApiKey == apiKey) {
                return Result.failure(IllegalArgumentException("车控 Key 不能与普通 API Key 相同"))
            }

            val bearerToken = normalizeBearerToken(config.bearerToken)
            if (bearerToken.isNotEmpty()) {
                if (bearerToken.length > 4096 || bearerToken.any { it.isWhitespace() || it.isISOControl() }) {
                    return Result.failure(IllegalArgumentException("Bearer Token 格式无效（不能包含空格或换行）"))
                }
            }

            val vehicleId = config.vehicleId.trim()
            if (vehicleId.isNotEmpty() && !isValidIdentifier(vehicleId)) {
                return Result.failure(IllegalArgumentException("Vehicle ID 仅支持 ASCII 字母、数字、'-' 或 '_'（最多 128 字符）"))
            }

            val deviceId = config.deviceId.trim()
            if (deviceId.isNotEmpty() && !isValidIdentifier(deviceId)) {
                return Result.failure(IllegalArgumentException("Device ID 仅支持 ASCII 字母、数字、'-' 或 '_'（最多 128 字符）"))
            }

            val appId = config.appId.trim().ifEmpty {
                if (parsedBrand == Brand.NIO) "10002" else ""
            }
            if (appId.length > 128 || appId.any { it.isWhitespace() || it.isISOControl() }) {
                return Result.failure(IllegalArgumentException("App ID 格式无效"))
            }

            val signingSalt = config.signingSalt.trim()
            if (signingSalt.isNotEmpty() && (signingSalt.length > 256 || signingSalt.any { it.isWhitespace() || it.isISOControl() })) {
                return Result.failure(IllegalArgumentException("Signing Salt 不能包含空白或控制字符（最多 256 字符）"))
            }

            if (parsedBrand == Brand.ONVO && (bearerToken.isNotEmpty() || vehicleId.isNotEmpty())) {
                if (appId.isEmpty()) {
                    return Result.failure(IllegalArgumentException("ONVO 品牌配置车辆时必须填写 App ID"))
                }
                if (signingSalt.isEmpty()) {
                    return Result.failure(IllegalArgumentException("ONVO 品牌配置车辆时必须填写 Signing Salt"))
                }
            }

            val appVersion = config.appVersion.trim().ifEmpty {
                BrandProfile.forBrand(parsedBrand).defaultAppVersion
            }
            if (appVersion.length > 64 || appVersion.any { it.isWhitespace() || it.isISOControl() }) {
                return Result.failure(IllegalArgumentException("App Version 格式无效"))
            }

            val region = config.region.trim().ifEmpty { "cn" }
            val language = config.language.trim().ifEmpty { "zh-CN" }
            val accountId = config.accountId.trim()
            val modelType = config.modelType.trim().ifEmpty {
                if (parsedBrand == Brand.NIO) "ET5T" else "L90"
            }

            val controlPin = config.controlPin.filterNot { it == '\r' || it == '\n' }.trim()
            if (controlPin.isNotEmpty() && (controlPin.length > 256 || controlPin.any { it.isISOControl() })) {
                return Result.failure(IllegalArgumentException("车控 PIN 包含无效控制字符"))
            }

            val leafOverride = config.controlLeafSha256Override.trim().lowercase()
            if (leafOverride.isNotEmpty() && (leafOverride.length != 64 || !leafOverride.all { it.isHexDigit() })) {
                return Result.failure(IllegalArgumentException("Leaf SHA-256 指纹必须为 64 位十六进制字符"))
            }

            val clientCertPem = normalizePem(config.clientCertPem)
            val clientKeyPem = normalizePem(config.clientKeyPem)
            val serverCaPem = normalizePem(config.serverCaPem)
            validateOptionalPem(clientCertPem, "客户端证书 PEM")?.let { return Result.failure(it) }
            validateOptionalPem(clientKeyPem, "客户端私钥 PEM")?.let { return Result.failure(it) }
            validateOptionalPem(serverCaPem, "服务端 CA PEM")?.let { return Result.failure(it) }

            return Result.success(
                config.copy(
                    brand = parsedBrand.asWire(),
                    apiKey = apiKey,
                    controlApiKey = controlApiKey,
                    bearerToken = bearerToken,
                    vehicleId = vehicleId,
                    deviceId = deviceId,
                    appId = appId,
                    appVersion = appVersion,
                    region = region,
                    language = language,
                    accountId = accountId,
                    modelType = modelType,
                    signingSalt = signingSalt,
                    controlPin = controlPin,
                    clientCertPem = clientCertPem,
                    clientKeyPem = clientKeyPem,
                    serverCaPem = serverCaPem,
                    controlLeafSha256Override = leafOverride
                )
            )
        }

        fun parseImportJson(rawJson: String): Result<LocalBackendConfig> {
            val rootElement = runCatching { LocalBackendJson.parseToJsonElement(rawJson) }
                .getOrElse { return Result.failure(IllegalArgumentException("导入配置不是有效的 JSON")) }
            val rootObj = rootElement as? JsonObject
                ?: return Result.failure(IllegalArgumentException("导入配置顶层必须是 JSON 对象"))
            val extraObj = rootObj["extra"] as? JsonObject

            fun str(vararg keys: String): String? {
                for (obj in listOfNotNull(rootObj, extraObj)) {
                    for (key in keys) {
                        val direct = obj[key] as? JsonPrimitive
                        if (direct != null) {
                            return direct.contentOrNull
                        }
                    }
                    // Case-insensitive fallback
                    val lowerKeys = keys.map { it.lowercase() }.toSet()
                    for ((k, v) in obj) {
                        if (k.lowercase() in lowerKeys && v is JsonPrimitive) {
                            return v.contentOrNull
                        }
                    }
                }
                return null
            }

            fun intVal(vararg keys: String): Int? {
                for (obj in listOfNotNull(rootObj, extraObj)) {
                    for (key in keys) {
                        val p = obj[key] as? JsonPrimitive ?: continue
                        p.intOrNull?.let { return it }
                        p.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
                    }
                }
                return null
            }

            val rawBrand = str("brand", "NIO_BRAND", "nio_brand")?.trim().orEmpty()
            val brand = if (rawBrand.isEmpty()) {
                "onvo"
            } else {
                Brand.parse(rawBrand)?.asWire()
                    ?: return Result.failure(IllegalArgumentException("不支持的品牌类型: $rawBrand"))
            }

            val listenPort = intVal("listenPort", "listen_port", "PORT", "port") ?: 8080

            val importedApiKey = str("apiKey", "api_key", "API_KEY")?.trim().orEmpty()
            val apiKey = importedApiKey.ifEmpty { generateRandomHexKey(32) }

            val importedControlKey = str(
                "controlApiKey",
                "control_api_key",
                "NIO_CONTROL_API_KEY",
                "controlKey",
                "control_key"
            )?.trim().orEmpty()
            var controlApiKey = importedControlKey.ifEmpty { generateRandomHexKey(32) }
            if (controlApiKey == apiKey) {
                controlApiKey = generateRandomHexKey(32)
            }

            val parsedBrandEnum = Brand.parse(brand) ?: Brand.ONVO
            val defaultVersion = BrandProfile.forBrand(parsedBrandEnum).defaultAppVersion
            val defaultModel = if (parsedBrandEnum == Brand.NIO) "ET5T" else "L90"

            val candidate = LocalBackendConfig(
                brand = brand,
                listenPort = listenPort,
                apiKey = apiKey,
                controlApiKey = controlApiKey,
                bearerToken = str("bearerToken", "bearer_token", "NIO_BEARER_TOKEN", "nio_bearer_token").orEmpty(),
                vehicleId = str("vehicleId", "vehicle_id", "NIO_VEHICLE_ID", "nio_vehicle_id").orEmpty(),
                deviceId = str("deviceId", "device_id", "NIO_DEVICE_ID", "nio_device_id").orEmpty(),
                appId = str("appId", "app_id", "NIO_APP_ID", "nio_app_id").orEmpty(),
                appVersion = str("appVersion", "app_version", "NIO_APP_VERSION", "nio_app_version")
                    ?.trim()?.ifEmpty { defaultVersion } ?: defaultVersion,
                region = str("region", "NIO_REGION", "nio_region")?.trim()?.ifEmpty { "cn" } ?: "cn",
                language = str("language", "NIO_LANGUAGE", "nio_language")?.trim()?.ifEmpty { "zh-CN" } ?: "zh-CN",
                accountId = str("accountId", "account_id", "NIO_ACCOUNT_ID", "nio_account_id").orEmpty(),
                modelType = str(
                    "modelType",
                    "model_type",
                    "NIO_SWAP_MODEL_TYPE",
                    "nio_swap_model_type"
                )?.trim()?.ifEmpty { defaultModel } ?: defaultModel,
                signingSalt = str("signingSalt", "signing_salt", "NIO_SIGNING_SALT", "nio_signing_salt").orEmpty(),
                controlPin = str("controlPin", "control_pin", "PIN", "pin", "NIO_CONTROL_PIN").orEmpty(),
                clientCertPem = str(
                    "clientCertPem",
                    "client_cert_pem",
                    "NIO_CONTROL_TLS_CERT_PEM",
                    "tls_cert_pem",
                    "tls_fullchain_pem"
                ).orEmpty(),
                clientKeyPem = str(
                    "clientKeyPem",
                    "client_key_pem",
                    "NIO_CONTROL_TLS_KEY_PEM",
                    "tls_key_pem"
                ).orEmpty(),
                serverCaPem = str(
                    "serverCaPem",
                    "server_ca_pem",
                    "NIO_CONTROL_CA_PEM",
                    "ca_pem",
                    "trust_chain_pem"
                ).orEmpty(),
                controlLeafSha256Override = str(
                    "controlLeafSha256Override",
                    "control_leaf_sha256_override",
                    "control_leaf_sha256",
                    "NIO_CONTROL_LEAF_SHA256"
                ).orEmpty()
            )
            return validate(candidate)
        }

        private fun validateSecretKey(raw: String, label: String, allowEmpty: Boolean): Result<String> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return if (allowEmpty) {
                    Result.success("")
                } else {
                    Result.failure(IllegalArgumentException("$label 长度应为 32–512 字符"))
                }
            }
            if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
                return Result.failure(IllegalArgumentException("$label 不能包含空格、换行或控制字符"))
            }
            if (trimmed.any { it !in '\u0021'..'\u007e' }) {
                return Result.failure(IllegalArgumentException("$label 仅支持可见英文、数字或符号"))
            }
            if (trimmed.length !in 32..512) {
                return Result.failure(IllegalArgumentException("$label 长度应为 32–512 字符"))
            }
            return Result.success(trimmed)
        }

        private fun isValidIdentifier(value: String): Boolean =
            value.length <= 128 && value.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
            }

        private fun normalizePem(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val unescaped = if (!trimmed.contains('\n') && trimmed.contains("\\n")) {
                trimmed.replace("\\r\\n", "\n").replace("\\n", "\n")
            } else {
                trimmed
            }
            return unescaped.replace("\r\n", "\n").trim()
        }

        private fun validateOptionalPem(pem: String, label: String): IllegalArgumentException? {
            if (pem.isEmpty()) return null
            if (pem.toByteArray(Charsets.UTF_8).size > MAX_PEM_BYTES) {
                return IllegalArgumentException("$label 超过 1 MiB 限制")
            }
            if (!pem.contains("-----BEGIN ")) {
                return IllegalArgumentException("$label 不是有效的 PEM 内容")
            }
            return null
        }

        private fun Char.isHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}
