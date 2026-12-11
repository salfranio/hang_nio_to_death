package com.shuto.happyvalley.niolocalbackend.config

import java.net.URI

enum class Brand {
    NIO,
    ONVO;

    fun asWire(): String = when (this) {
        NIO -> "nio"
        ONVO -> "onvo"
    }

    companion object {
        fun parse(raw: String): Brand? = when (raw.trim().lowercase()) {
            "nio" -> NIO
            "onvo", "alps" -> ONVO
            else -> null
        }
    }
}

enum class SignHashType {
    MD5,
    SHA256;

    fun queryParam(): Pair<String, String>? = when (this) {
        MD5 -> null
        SHA256 -> "hash_type" to "sha256"
    }

    companion object {
        fun parse(raw: String): SignHashType? = when (raw.trim().lowercase()) {
            "md5" -> MD5
            "sha256" -> SHA256
            else -> null
        }
    }
}

/**
 * Multi-brand protocol profile matching `backend/src/brand.rs` (including PR #31 ONVO vehicle-control constants).
 */
data class BrandProfile(
    val brand: Brand,
    val appOrigin: String,
    val statusOrigin: String,
    val controlOrigin: String,
    val controlLeafSha256: String,
    val pinEncryptionOriginOverride: String? = null,
    val pinEncryptionPath: String,
    val switchCarsOriginOverride: String? = null,
    val switchCarsPath: String,
    val gatewayOrigin: String,
    val signingSalt: String,
    val signHashType: SignHashType,
    val loginHashType: SignHashType,
    val mobileAesKey: String,
    val mobileAesIv: String,
    val responseAesKey: String,
    val responseAesIv: String,
    val smsPath: String,
    val loginPath: String,
    val widgetInfoPath: String,
    val stationPathPrefix: String,
    val nearbyAroundPath: String,
    val stationSearchPath: String,
    val couponPath: String,
    val checkinPath: String,
    val orderDetailPathPrefix: String,
    val defaultAppId: String?,
    val defaultAppVersion: String,
    val defaultModelType: String
) {
    fun pinEncryptionOrigin(): String = pinEncryptionOriginOverride ?: when (brand) {
        Brand.NIO -> appOrigin
        Brand.ONVO -> controlOrigin
    }

    fun switchCarsOrigin(): String = switchCarsOriginOverride ?: when (brand) {
        Brand.NIO -> appOrigin
        Brand.ONVO -> statusOrigin
    }

    fun switchCarsUrl(): String = "${switchCarsOrigin()}$switchCarsPath"

    fun widgetInfoUrl(): String = "$appOrigin$widgetInfoPath"

    fun appHost(): String? = runCatching { URI(appOrigin).host?.lowercase() }.getOrNull()

    fun controlHostPort(): Pair<String, Int>? = runCatching {
        val uri = URI(controlOrigin)
        val host = uri.host?.lowercase() ?: return@runCatching null
        val port = if (uri.port > 0) uri.port else 443
        host to port
    }.getOrNull()

    fun mobileAesKeyBytes(): ByteArray = mobileAesKey.toByteArray(Charsets.UTF_8)

    fun mobileAesIvBytes(): ByteArray = mobileAesIv.toByteArray(Charsets.UTF_8)

    fun responseAesKeyBytes(): ByteArray = responseAesKey.toByteArray(Charsets.UTF_8)

    fun responseAesIvBytes(): ByteArray = responseAesIv.toByteArray(Charsets.UTF_8)

    fun loginUserAgent(appVer: String): String = when (brand) {
        Brand.NIO -> "NextevCar/$appVer (iPad; iOS)"
        Brand.ONVO -> "Onvo/$appVer (Android)"
    }

    fun vehicleUserAgent(appVer: String): String = when (brand) {
        Brand.NIO -> NIO_VEHICLE_USER_AGENT
        Brand.ONVO -> "Onvo/$appVer"
    }

    fun appUserAgent(appVer: String): String = when (brand) {
        Brand.NIO -> "NextevCar/$appVer"
        Brand.ONVO -> "Onvo/$appVer"
    }

    fun stationSearchUserAgent(appVer: String): String = when (brand) {
        Brand.NIO -> "NextevCar/$appVer (Android Local Backend station-search)"
        Brand.ONVO -> "Onvo/$appVer (Android Local Backend station-search)"
    }

    fun controlUserAgent(appVer: String): String = when (brand) {
        Brand.NIO -> "NextevCar/$appVer (independent Android client)"
        Brand.ONVO -> "Onvo/$appVer (independent Android client)"
    }

    companion object {
        const val NIO_APP_ORIGIN = "https://app.nio.com"
        const val NIO_STATUS_ORIGIN = "https://icar.nio.com"
        const val NIO_CONTROL_ORIGIN = "https://icar.nio.com:4430"
        const val NIO_CONTROL_LEAF_SHA256 =
            "4dc4fd9558e3aa8932934e40539515066852b0930375d4bfb2fd18132527d673"
        const val NIO_PIN_ENCRYPTION_PATH = "/acc/2/get_encryption"
        const val NIO_SWITCH_CARS_PATH = "/app/api/icar/v2/switch/cars"
        const val NIO_GATEWAY_ORIGIN = "https://gateway-front-external.nio.com"
        const val NIO_SIGNING_SALT = "2bc9b00fdcf8f7ded6d77afdd7077e79"
        const val NIO_MOBILE_AES_KEY = "13579bdf02468ace13579bdf02468ace"
        const val NIO_MOBILE_AES_IV = "2468ace13579bdf0"
        const val NIO_RESPONSE_AES_KEY = "kc1$[41_fpqxeg70"
        const val NIO_RESPONSE_AES_IV = "g3QNdti5qCEoFVCj"
        const val NIO_STATION_PATH_PREFIX = "/nio/app/bff/map/resources/v1/swap/"
        const val NIO_NEARBY_AROUND_PATH = "/app/api/pe/map/resources/v1/scene/around/recall"
        const val NIO_STATION_SEARCH_PATH = "/app/api/pe/map/resources/v1/scene/search"
        const val NIO_COUPON_PATH = "/moat/10086/n/c/uds/api/coupon/list"
        const val NIO_CHECKIN_PATH = "/c/award_cn/checkin"
        const val NIO_VEHICLE_USER_AGENT =
            "VehicleWidgetExtension/6.9.0 (com.do1.WeiLaiApp.NIOVehicleWidget; build:2672) Alamofire/5.9.1"

        const val ONVO_APP_ORIGIN = "https://app-alps.nio.com"
        const val ONVO_STATUS_ORIGIN = "https://icar.onvo.cn"
        const val ONVO_CONTROL_ORIGIN = "https://icar.onvo.cn:4430"
        const val ONVO_CONTROL_LEAF_SHA256 =
            "8f3be6596a031a3eb3a356ffd1cf4adeca45ef9756130d1420d6745251b21a2c"
        const val ONVO_PIN_ENCRYPTION_PATH = "/api/1/sec/poseidon/account/get_encryption"
        const val ONVO_SWITCH_CARS_PATH = "/api/1/poseidon/switch/cars"
        const val ONVO_STATION_PATH_PREFIX = "/alps/app/bff/map/resources/v1/swap/"
        const val ONVO_NEARBY_AROUND_PATH = "/alps/app/bff/map/resources/v1/scene/around/recall"
        const val ONVO_STATION_SEARCH_PATH = "/alps/app/bff/map/resources/v1/scene/search"
        const val ONVO_COUPON_PATH = "/app/api/coupon/v2/coupon/list"
        const val ONVO_RESPONSE_AES_KEY = "dx5$[q2_g89m$]x6"
        const val ONVO_RESPONSE_AES_IV = "pdldqkq0squnOcvb"

        const val DEFAULT_SMS_PATH = "/n/a/user/encryption/access/verification_code"
        const val DEFAULT_LOGIN_PATH = "/n/a/user/encryption/access/app/login"
        const val DEFAULT_WIDGET_INFO_PATH = "/app/api/icar/v2/widget/info"
        const val DEFAULT_ORDER_DETAIL_PATH_PREFIX = "/app/api/pe/v1/swap/order/"

        fun nio(
            signingSaltOverride: String? = null,
            controlLeafSha256Override: String? = null
        ): BrandProfile = BrandProfile(
            brand = Brand.NIO,
            appOrigin = NIO_APP_ORIGIN,
            statusOrigin = NIO_STATUS_ORIGIN,
            controlOrigin = NIO_CONTROL_ORIGIN,
            controlLeafSha256 = controlLeafSha256Override?.trim()?.lowercase()?.ifEmpty { null }
                ?: NIO_CONTROL_LEAF_SHA256,
            pinEncryptionPath = NIO_PIN_ENCRYPTION_PATH,
            switchCarsPath = NIO_SWITCH_CARS_PATH,
            gatewayOrigin = NIO_GATEWAY_ORIGIN,
            signingSalt = signingSaltOverride?.trim()?.ifEmpty { null } ?: NIO_SIGNING_SALT,
            signHashType = SignHashType.MD5,
            loginHashType = SignHashType.MD5,
            mobileAesKey = NIO_MOBILE_AES_KEY,
            mobileAesIv = NIO_MOBILE_AES_IV,
            responseAesKey = NIO_RESPONSE_AES_KEY,
            responseAesIv = NIO_RESPONSE_AES_IV,
            smsPath = DEFAULT_SMS_PATH,
            loginPath = DEFAULT_LOGIN_PATH,
            widgetInfoPath = DEFAULT_WIDGET_INFO_PATH,
            stationPathPrefix = NIO_STATION_PATH_PREFIX,
            nearbyAroundPath = NIO_NEARBY_AROUND_PATH,
            stationSearchPath = NIO_STATION_SEARCH_PATH,
            couponPath = NIO_COUPON_PATH,
            checkinPath = NIO_CHECKIN_PATH,
            orderDetailPathPrefix = DEFAULT_ORDER_DETAIL_PATH_PREFIX,
            defaultAppId = "10002",
            defaultAppVersion = "6.9.0",
            defaultModelType = "ET5T"
        )

        fun onvo(
            signingSalt: String = "",
            controlLeafSha256Override: String? = null
        ): BrandProfile = BrandProfile(
            brand = Brand.ONVO,
            appOrigin = ONVO_APP_ORIGIN,
            statusOrigin = ONVO_STATUS_ORIGIN,
            controlOrigin = ONVO_CONTROL_ORIGIN,
            controlLeafSha256 = controlLeafSha256Override?.trim()?.lowercase()?.ifEmpty { null }
                ?: ONVO_CONTROL_LEAF_SHA256,
            pinEncryptionPath = ONVO_PIN_ENCRYPTION_PATH,
            switchCarsPath = ONVO_SWITCH_CARS_PATH,
            gatewayOrigin = NIO_GATEWAY_ORIGIN,
            signingSalt = signingSalt.trim(),
            signHashType = SignHashType.SHA256,
            loginHashType = SignHashType.SHA256,
            mobileAesKey = NIO_MOBILE_AES_KEY,
            mobileAesIv = NIO_MOBILE_AES_IV,
            responseAesKey = ONVO_RESPONSE_AES_KEY,
            responseAesIv = ONVO_RESPONSE_AES_IV,
            smsPath = DEFAULT_SMS_PATH,
            loginPath = DEFAULT_LOGIN_PATH,
            widgetInfoPath = DEFAULT_WIDGET_INFO_PATH,
            stationPathPrefix = ONVO_STATION_PATH_PREFIX,
            nearbyAroundPath = ONVO_NEARBY_AROUND_PATH,
            stationSearchPath = ONVO_STATION_SEARCH_PATH,
            couponPath = ONVO_COUPON_PATH,
            checkinPath = NIO_CHECKIN_PATH,
            orderDetailPathPrefix = DEFAULT_ORDER_DETAIL_PATH_PREFIX,
            defaultAppId = null,
            defaultAppVersion = "2.10.0",
            defaultModelType = "L60"
        )

        fun forBrand(
            brand: Brand,
            signingSalt: String = "",
            controlLeafSha256Override: String? = null
        ): BrandProfile = when (brand) {
            Brand.NIO -> nio(
                signingSaltOverride = signingSalt.takeIf { it.isNotBlank() },
                controlLeafSha256Override = controlLeafSha256Override
            )
            Brand.ONVO -> onvo(
                signingSalt = signingSalt,
                controlLeafSha256Override = controlLeafSha256Override
            )
        }
    }
}
