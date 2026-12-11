package com.shuto.happyvalley.niolocalbackend.upstream

import com.shuto.happyvalley.niolocalbackend.config.Brand
import com.shuto.happyvalley.niolocalbackend.config.BrandProfile
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.crypto.NioCrypto
import com.shuto.happyvalley.niolocalbackend.model.ActionInput
import com.shuto.happyvalley.niolocalbackend.model.ActionOutcome
import com.shuto.happyvalley.niolocalbackend.model.DownloadedImage
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import com.shuto.happyvalley.niolocalbackend.model.NearbyStation
import com.shuto.happyvalley.niolocalbackend.model.NearbyStationResult
import com.shuto.happyvalley.niolocalbackend.model.NioLoginResult
import com.shuto.happyvalley.niolocalbackend.model.NioSmsChallenge
import com.shuto.happyvalley.niolocalbackend.model.StationAvailableBatteryDto
import com.shuto.happyvalley.niolocalbackend.model.StationBatteryReadinessDto
import com.shuto.happyvalley.niolocalbackend.model.StationFeeItemDto
import com.shuto.happyvalley.niolocalbackend.model.StationFeePeriodDto
import com.shuto.happyvalley.niolocalbackend.model.StationLiveBundle
import com.shuto.happyvalley.niolocalbackend.model.StationLiveQueueDto
import com.shuto.happyvalley.niolocalbackend.model.StationLiveResponse
import com.shuto.happyvalley.niolocalbackend.model.StationStatusTagDto
import com.shuto.happyvalley.niolocalbackend.model.SwapStationSearchItem
import com.shuto.happyvalley.niolocalbackend.model.SwapStationSearchResult
import com.shuto.happyvalley.niolocalbackend.model.UpstreamVehicleStatusResponse
import com.shuto.happyvalley.niolocalbackend.model.UpstreamWidgetInfoResponse
import com.shuto.happyvalley.niolocalbackend.model.VehicleProfile
import com.shuto.happyvalley.niolocalbackend.model.VehicleSnapshot
import com.shuto.happyvalley.niolocalbackend.model.VehicleTrip
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripLocation
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripPage
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripTrack
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripTrackPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

class UpstreamApiException(
    val httpStatus: Int,
    val errorCode: String,
    override val message: String
) : Exception(message)

class UpstreamClientBundle(
    config: LocalBackendConfig,
    private val tokenProvider: () -> String,
    private val onTokenUpdated: suspend (String) -> Unit
) {
    val brandProfile: BrandProfile = config.toBrandProfile()

    val vehicleClient: NioVehicleClient = NioVehicleClient(
        config = config,
        brandProfile = brandProfile,
        tokenProvider = tokenProvider
    )

    val stationClient: NioStationClient = NioStationClient(
        config = config,
        brandProfile = brandProfile,
        tokenProvider = tokenProvider
    )

    val loginClient: NioLoginClient = NioLoginClient(
        config = config,
        brandProfile = brandProfile,
        onTokenUpdated = onTokenUpdated
    )

    val controlClient: VehicleControlClient? = if (config.isControlConfigured) {
        VehicleControlClient(
            config = config,
            brandProfile = brandProfile,
            tokenProvider = tokenProvider
        )
    } else {
        null
    }

    fun close() {
        vehicleClient.close()
        stationClient.close()
        loginClient.close()
        controlClient?.close()
    }
}

enum class VehicleAction(val wireName: String, val confirmation: String) {
    UNLOCK_DOORS("unlock-doors", "UNLOCK DOORS"),
    UNLOCK_START("unlock-start", "UNLOCK AND START"),
    LOCK("lock", "LOCK VEHICLE"),
    GUARD_ON("guard-on", "ENABLE GUARD MODE"),
    GUARD_OFF("guard-off", "DISABLE GUARD MODE"),
    MIRROR_EXPAND("mirror-expand", "EXPAND MIRRORS"),
    FIND("find", "FIND VEHICLE"),
    FIND_STOP("find-stop", "STOP FINDING"),
    AC_ON("ac-on", "START AC"),
    AC_OFF("ac-off", "STOP AC"),
    SEAT_HEAT_OFF("seat-heat-off", "STOP SEAT HEATING");

    val needsPin: Boolean
        get() = this == UNLOCK_DOORS || this == UNLOCK_START

    val requiresParked: Boolean
        get() = this != FIND_STOP && this != UNLOCK_DOORS

    val pollsState: Boolean
        get() = this == UNLOCK_START || this == LOCK || this == GUARD_ON || this == GUARD_OFF || this == AC_ON || this == AC_OFF

    val verifiedAfterPoll: Boolean
        get() = this == LOCK || this == GUARD_ON || this == GUARD_OFF || this == AC_ON || this == AC_OFF

    companion object {
        fun parse(raw: String): VehicleAction? = entries.firstOrNull {
            it.wireName.equals(raw.trim(), ignoreCase = true)
        }
    }
}

data class CommandPlan(
    val path: String,
    val query: List<Pair<String, String>>,
    val form: List<Pair<String, String>>?,
    val headers: List<Pair<String, String>>
) {
    override fun toString(): String = "CommandPlan(path=$path)"
}

class NioVehicleClient(
    private val config: LocalBackendConfig,
    private val brandProfile: BrandProfile,
    private val tokenProvider: () -> String,
    private val http: OkHttpClient = defaultGetClient(brandProfile.vehicleUserAgent(config.effectiveAppVersion))
) {
    suspend fun fetchStatusRaw(): JsonObject = withContext(Dispatchers.IO) {
        requireVehicleConfigured()
        val token = currentToken()
        val path = "/api/2/rvs/vehicle/${NioCrypto.quoteRfc3986(config.vehicleId.trim())}/status"
        val query = listOf(
            "field" to "offcar_mode_status",
            "field" to "special",
            "field" to "connection",
            "field" to "exterior",
            "field" to "position",
            "field" to "soc",
            "field" to "hvac",
            "field" to "door",
            "lang" to config.language.trim(),
            "app_id" to config.effectiveAppId,
            "device_id" to config.deviceId.trim(),
            "app_ver" to config.effectiveAppVersion,
            "region" to config.region.trim()
        )
        val url = NioCrypto.signVehicleOrStationGet(
            origin = brandProfile.statusOrigin,
            path = path,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        val headers = if (brandProfile.brand == Brand.NIO) {
            listOf(
                "widget_family" to "accessoryCircular",
                "widget_identifier" to "widget.small.watch.nio.guardian"
            )
        } else {
            emptyList()
        }
        executeJsonGet(http, url, token, headers)
    }

    suspend fun fetchStatus(): UpstreamVehicleStatusResponse {
        val raw = fetchStatusRaw()
        return runCatching { LocalBackendJson.decodeFromJsonElement(UpstreamVehicleStatusResponse.serializer(), raw) }
            .getOrElse { throw UpstreamApiException(502, "upstream_error", "NIO vehicle endpoint returned invalid JSON") }
    }

    suspend fun fetchWidgetInfoRaw(): JsonObject = withContext(Dispatchers.IO) {
        requireVehicleConfigured()
        if (brandProfile.brand == Brand.ONVO) {
            throw UpstreamApiException(404, "widget_info_unsupported", "ONVO vehicles do not support widget-info")
        }
        val token = currentToken()
        val query = listOf(
            "app_id" to config.effectiveAppId,
            "app_ver" to config.effectiveAppVersion,
            "lang" to config.language.trim(),
            "vehicle_id" to config.vehicleId.trim(),
            "region" to config.region.trim(),
            "device_id" to config.deviceId.trim(),
            "widget_size" to "large",
            "widget_functions" to WIDGET_FUNCTIONS
        )
        val url = NioCrypto.signVehicleOrStationGet(
            origin = brandProfile.appOrigin,
            path = brandProfile.widgetInfoPath,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        executeJsonGet(http, url, token)
    }

    suspend fun fetchWidgetInfo(): UpstreamWidgetInfoResponse {
        val raw = fetchWidgetInfoRaw()
        return runCatching { LocalBackendJson.decodeFromJsonElement(UpstreamWidgetInfoResponse.serializer(), raw) }
            .getOrElse { throw UpstreamApiException(502, "upstream_error", "NIO widget endpoint returned invalid JSON") }
    }

    suspend fun fetchProfile(
        cachedImageUrl: String? = null,
        hasCachedImageBytes: Boolean = false
    ): Pair<VehicleProfile, DownloadedImage?> = withContext(Dispatchers.IO) {
        requireVehicleConfigured()
        val token = currentToken()
        val switchOrigin = brandProfile.switchCarsOrigin()
        val query = listOf(
            "app_id" to config.effectiveAppId,
            "app_ver" to config.effectiveAppVersion,
            "region" to config.region.trim(),
            "lang" to config.language.trim(),
            "device_id" to config.deviceId.trim()
        )
        val url = NioCrypto.signVehicleOrStationGet(
            origin = switchOrigin,
            path = brandProfile.switchCarsPath,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        val payload = executeJsonGet(http, url, token)
        val cars = parseSwitchCars(payload)
        val selected = selectCar(cars, config.vehicleId.trim())
        val imageUrl = selected.imageUrl
        val shouldReuse = hasCachedImageBytes && !imageUrl.isNullOrBlank() && imageUrl == cachedImageUrl
        val downloadedImage = if (!shouldReuse && !imageUrl.isNullOrBlank()) {
            downloadImage(imageUrl)
        } else {
            null
        }
        val profile = VehicleProfile(
            vehicleId = config.vehicleId.trim(),
            displayName = selected.displayName ?: selected.nickName,
            modelType = selected.modelType,
            color = selected.color,
            imageAvailable = downloadedImage != null || shouldReuse,
            imageUrl = imageUrl,
            imageSha256 = downloadedImage?.sha256,
            imageFetchedAt = downloadedImage?.let { Instant.now().toString() }
        )
        profile to downloadedImage
    }

    suspend fun fetchTrips(
        count: Int = 20,
        queryTime: Long? = null
    ): Pair<VehicleTripPage, List<VehicleTripTrack>> = coroutineScope {
        requireVehicleConfigured()
        val safeCount = count.coerceIn(1, 50)
        val token = currentToken()
        val path = "/api/1/vehicle/${NioCrypto.quoteRfc3986(config.vehicleId.trim())}/journey_merge/timing_journeys"
        val effectiveQueryTime = queryTime ?: Instant.now().epochSecond
        val query = listOf(
            "count" to safeCount.toString(),
            "query_order" to "-1",
            "lang" to config.language.trim(),
            "app_id" to config.effectiveAppId,
            "device_id" to config.deviceId.trim(),
            "app_ver" to config.effectiveAppVersion,
            "region" to config.region.trim(),
            "query_time" to effectiveQueryTime.toString()
        )
        val url = NioCrypto.signVehicleOrStationGet(
            origin = brandProfile.statusOrigin,
            path = path,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        val payload = withContext(Dispatchers.IO) { executeJsonGet(http, url, token) }
        val page = parseTripPage(payload)

        val semaphore = Semaphore(4)
        val detailResults = page.items.mapIndexed { index, trip ->
            async {
                semaphore.withPermit {
                    index to runCatching { fetchJourneyDetails(trip.id) }.getOrNull()
                }
            }
        }.awaitAll()

        val enrichedTrips = page.items.toMutableList()
        val tracks = mutableListOf<VehicleTripTrack>()
        for ((index, details) in detailResults) {
            if (details == null) continue
            val updated = applyJourneyDetails(enrichedTrips[index], details)
            enrichedTrips[index] = updated
            if (details.track.isNotEmpty()) {
                tracks.add(VehicleTripTrack(journeyId = updated.id, points = details.track))
            }
        }
        page.copy(items = enrichedTrips) to tracks
    }

    suspend fun fetchTripTrack(journeyId: String): VehicleTripTrack {
        requireVehicleConfigured()
        if (!isValidJourneyId(journeyId)) {
            throw UpstreamApiException(
                400,
                "invalid_journey_id",
                "journey_id may only contain ASCII letters, digits, hyphens and underscores"
            )
        }
        val details = fetchJourneyDetails(journeyId)
        if (details.track.isEmpty()) {
            throw UpstreamApiException(404, "trip_track_not_found", "no stored GPS track for this journey")
        }
        return VehicleTripTrack(journeyId = journeyId, points = details.track)
    }

    private suspend fun fetchJourneyDetails(journeyId: String): JourneyDetails = withContext(Dispatchers.IO) {
        val token = currentToken()
        val path = "/api/1/vehicle/${NioCrypto.quoteRfc3986(config.vehicleId.trim())}/journey_merge/${NioCrypto.quoteRfc3986(journeyId)}"
        val query = mutableListOf(
            "lang" to config.language.trim(),
            "app_id" to config.effectiveAppId,
            "device_id" to config.deviceId.trim(),
            "app_ver" to config.effectiveAppVersion,
            "region" to config.region.trim()
        )
        val accountId = config.accountId.trim()
        if (accountId.isNotEmpty()) {
            query.add("account_id" to accountId)
        }
        val url = NioCrypto.signVehicleOrStationGet(
            origin = brandProfile.statusOrigin,
            path = path,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        val payload = executeJsonGet(http, url, token)
        val resultCode = payload["result_code"].asStringOrNull()
        if (resultCode != "success") {
            val msg = payload["debug_msg"].asStringOrNull() ?: "journey detail failed"
            throw UpstreamApiException(502, "upstream_error", msg)
        }
        val data = payload["data"] as? JsonObject
        val trackArray = data?.get("track") as? JsonArray
        if (trackArray != null && trackArray.size > MAX_TRACK_POINTS) {
            throw UpstreamApiException(502, "upstream_error", "NIO journey track contains too many points: ${trackArray.size}")
        }
        JourneyDetails.fromData(data)
    }

    private fun downloadImage(url: String): DownloadedImage {
        val req = Request.Builder().url(url).get().build()
        val response = try {
            http.newCall(req).execute()
        } catch (e: IOException) {
            throw UpstreamApiException(502, "upstream_error", "NIO vehicle image download failed: ${e.message}")
        }
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw UpstreamApiException(502, "upstream_error", "NIO vehicle image endpoint returned HTTP ${resp.code}")
            }
            val contentType = resp.header("Content-Type").orEmpty()
            if (!contentType.startsWith("image/", ignoreCase = true)) {
                throw UpstreamApiException(502, "upstream_error", "vehicle image returned a non-image content type")
            }
            val contentLen = resp.body?.contentLength() ?: -1L
            if (contentLen > MAX_IMAGE_BYTES) {
                throw UpstreamApiException(502, "upstream_error", "vehicle image exceeds the size limit")
            }
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.size > MAX_IMAGE_BYTES) {
                throw UpstreamApiException(502, "upstream_error", "vehicle image exceeds the size limit")
            }
            val sha256 = NioCrypto.sha256Hex(bytes)
            return DownloadedImage(bytes = bytes, contentType = contentType, sha256 = sha256)
        }
    }

    private fun requireVehicleConfigured() {
        val token = currentToken()
        if (token.isEmpty() || config.vehicleId.trim().isEmpty() || config.deviceId.trim().isEmpty() ||
            config.effectiveAppId.isEmpty() || (brandProfile.brand == Brand.ONVO && brandProfile.signingSalt.isEmpty())
        ) {
            throw UpstreamApiException(503, "vehicle_not_configured", "NIO vehicle credentials are not configured")
        }
    }

    private fun currentToken(): String = LocalBackendConfig.normalizeBearerToken(tokenProvider())

    fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private data class ParsedCar(
        val vehicleId: String?,
        val displayName: String?,
        val nickName: String?,
        val modelType: String?,
        val color: String?,
        val imageUrl: String?
    )

    private fun parseSwitchCars(payload: JsonObject): List<ParsedCar> {
        val resultCode = payload["result_code"].asStringOrNull()
        if (resultCode != "success") {
            val msg = payload["debug_msg"].asStringOrNull() ?: resultCode ?: "switch/cars failed"
            throw UpstreamApiException(502, "upstream_error", msg)
        }
        val data = payload["data"] ?: return emptyList()
        val rawCars: List<JsonObject> = when (data) {
            is JsonArray -> data.mapNotNull { it as? JsonObject }
            is JsonObject -> (data["cars"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
            else -> emptyList()
        }
        return rawCars.map { raw ->
            val nestedProfile = raw["vehicle_profile"] as? JsonObject
            val vid = nestedProfile?.get("vehicle_id").asStringOrNull() ?: raw["vehicle_id"].asStringOrNull()
            val color = nestedProfile?.get("color").asStringOrNull() ?: raw["color"].asStringOrNull()
            val nick = nestedProfile?.get("nick_name").asStringOrNull()
            val display = raw["display_name"].asStringOrNull() ?: raw["auth_display_name"].asStringOrNull()
            val image = raw["image"].asStringOrNull() ?: raw["resource"].asStringOrNull()
            ParsedCar(
                vehicleId = vid,
                displayName = display,
                nickName = nick,
                modelType = raw["model_type"].asStringOrNull(),
                color = color,
                imageUrl = image
            )
        }
    }

    private fun selectCar(cars: List<ParsedCar>, targetVehicleId: String): ParsedCar {
        cars.firstOrNull { it.vehicleId == targetVehicleId }?.let { return it }
        if (cars.size == 1) return cars[0]
        throw UpstreamApiException(404, "vehicle_profile_not_found", "NIO account does not list the configured vehicle")
    }

    private data class JourneyDetails(
        val energyKwh: Double? = null,
        val startOdo: Double? = null,
        val endOdo: Double? = null,
        val maxSpeed: Double? = null,
        val tripOdometer: Double? = null,
        val rapidAcceleration: Int? = null,
        val rapidDeceleration: Int? = null,
        val rapidSwerve: Int? = null,
        val track: List<VehicleTripTrackPoint> = emptyList()
    ) {
        companion object {
            fun fromData(data: JsonObject?): JourneyDetails {
                if (data == null) return JourneyDetails()
                fun nonNegDouble(key: String): Double? =
                    data[key].asDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                fun nonNegInt(key: String): Int? =
                    data[key].asLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
                return JourneyDetails(
                    energyKwh = nonNegDouble("trip_eng"),
                    startOdo = nonNegDouble("start_odo"),
                    endOdo = nonNegDouble("end_odo"),
                    maxSpeed = nonNegDouble("max_speed"),
                    tripOdometer = nonNegDouble("trip_odometer"),
                    rapidAcceleration = nonNegInt("rapid_acceleration"),
                    rapidDeceleration = nonNegInt("rapid_deceleration"),
                    rapidSwerve = nonNegInt("rapid_swerve"),
                    track = parseTrackPoints(data)
                )
            }

            private fun parseTrackPoints(data: JsonObject): List<VehicleTripTrackPoint> {
                val items = data["track"] as? JsonArray ?: return emptyList()
                return items.mapNotNull { elem ->
                    val obj = elem as? JsonObject ?: return@mapNotNull null
                    val lat = obj["latitude"].asDoubleOrNull() ?: return@mapNotNull null
                    val lon = obj["longitude"].asDoubleOrNull() ?: return@mapNotNull null
                    if (!validGps(lat, lon)) return@mapNotNull null
                    val ts = obj["timestamp"].asLongOrNull() ?: return@mapNotNull null
                    val sampledAt = timestampToIsoUtc(ts) ?: return@mapNotNull null
                    VehicleTripTrackPoint(
                        latitude = lat,
                        longitude = lon,
                        sampledAt = sampledAt,
                        speedKph = obj["speed"].asDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 },
                        powerConsumption = obj["power_consumption"].asDoubleOrNull()?.takeIf { it.isFinite() },
                        npStatus = obj["np_status"].asLongOrNull()?.toInt()
                    )
                }.sortedBy { it.sampledAt }
            }
        }
    }

    private fun parseTripPage(payload: JsonObject): VehicleTripPage {
        val resultCode = payload["result_code"].asStringOrNull()
        if (resultCode != "success") {
            val msg = payload["debug_msg"].asStringOrNull() ?: resultCode ?: "journey request failed"
            throw UpstreamApiException(502, "upstream_error", msg)
        }
        val data = payload["data"] as? JsonObject
            ?: throw UpstreamApiException(502, "upstream_error", "NIO journey endpoint returned an invalid payload")
        val detail = (data["detail"] as? JsonArray).orEmpty()
        val items = detail.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val journeyId = obj["journey_id"].asStringOrNull() ?: return@mapNotNull null
            val startRaw = obj["start_time"].asLongOrNull() ?: return@mapNotNull null
            val endRaw = obj["end_time"].asLongOrNull() ?: return@mapNotNull null
            val startedAt = timestampToIsoUtc(startRaw) ?: return@mapNotNull null
            val endedAt = timestampToIsoUtc(endRaw) ?: return@mapNotNull null
            val distance = obj["distance"].asDoubleOrNull() ?: 0.0
            val durMinRaw = obj["journey_duration_by_minutes"].asDoubleOrNull() ?: 0.0
            val durMin = if (durMinRaw.isFinite() && durMinRaw >= 0.0) {
                durMinRaw.roundToInt().coerceAtLeast(0)
            } else {
                0
            }
            VehicleTrip(
                id = journeyId,
                tripId = obj["trip_id"].asStringOrNull(),
                startedAt = startedAt,
                endedAt = endedAt,
                distanceKilometers = distance,
                durationMinutes = durMin,
                averageSpeedKph = obj["avg_speed"].asDoubleOrNull(),
                maximumSpeedKph = obj["max_speed"].asDoubleOrNull(),
                odometerKilometers = obj["trip_odometer"].asDoubleOrNull(),
                rapidAccelerationCount = obj["rapid_acceleration"].asLongOrNull()?.toInt(),
                rapidDecelerationCount = obj["rapid_deceleration"].asLongOrNull()?.toInt(),
                rapidSwerveCount = obj["rapid_swerve"].asLongOrNull()?.toInt(),
                isCombined = obj["is_comb"].asBooleanOrNull() ?: false,
                startLocation = parseLocation(obj["start_location"] as? JsonObject),
                endLocation = parseLocation(obj["end_location"] as? JsonObject)
            )
        }
        val nextQueryTime = items.lastOrNull()?.startedAt?.let {
            runCatching { Instant.parse(it).epochSecond }.getOrNull()
        }
        return VehicleTripPage(
            items = items,
            hasMore = data["has_more"].asBooleanOrNull() ?: false,
            nextQueryTime = nextQueryTime,
            serverTime = payload["server_time"].asLongOrNull()
        )
    }

    private fun parseLocation(obj: JsonObject?): VehicleTripLocation {
        if (obj == null) return VehicleTripLocation()
        return VehicleTripLocation(
            address = obj["address"].asStringOrNull(),
            city = obj["city"].asStringOrNull(),
            district = obj["district"].asStringOrNull(),
            province = obj["province"].asStringOrNull(),
            roadName = obj["road_name"].asStringOrNull(),
            town = obj["town"].asStringOrNull(),
            poi = obj["poi"].asStringOrNull(),
            latitude = obj["poi_latitude"].asDoubleOrNull(),
            longitude = obj["poi_longitude"].asDoubleOrNull()
        )
    }

    private fun applyJourneyDetails(trip: VehicleTrip, details: JourneyDetails): VehicleTrip {
        var distance = trip.distanceKilometers
        val preciseDistance = preciseDistanceFromOdometers(distance, details.startOdo, details.endOdo)
        if (preciseDistance != null) {
            distance = preciseDistance
        }
        val energy = details.energyKwh?.takeIf { it.isFinite() && it >= 0.0 }
        val avgConsumption = if (energy != null && distance > 0.0) {
            energy / distance * 100.0
        } else {
            trip.avgConsumptionKwhPer100km
        }
        return trip.copy(
            distanceKilometers = distance,
            maximumSpeedKph = trip.maximumSpeedKph ?: details.maxSpeed,
            odometerKilometers = trip.odometerKilometers ?: details.tripOdometer ?: details.endOdo,
            rapidAccelerationCount = details.rapidAcceleration ?: trip.rapidAccelerationCount,
            rapidDecelerationCount = details.rapidDeceleration ?: trip.rapidDecelerationCount,
            rapidSwerveCount = details.rapidSwerve ?: trip.rapidSwerveCount,
            energyConsumedKwh = energy ?: trip.energyConsumedKwh,
            avgConsumptionKwhPer100km = avgConsumption
        )
    }

    private fun preciseDistanceFromOdometers(
        listedDistanceKm: Double,
        startOdo: Double?,
        endOdo: Double?
    ): Double? {
        if (!listedDistanceKm.isFinite() || listedDistanceKm < 0.0 || listedDistanceKm % 1.0 != 0.0) {
            return null
        }
        val start = startOdo ?: return null
        val end = endOdo ?: return null
        if (!start.isFinite() || !end.isFinite() || start < 0.0 || end <= start) return null
        val distance = end - start
        return if (distance.isFinite() && distance >= listedDistanceKm && distance < listedDistanceKm + 1.0) {
            distance
        } else {
            null
        }
    }

    companion object {
        private const val MAX_TRACK_POINTS = 5_000
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        private const val WIDGET_FUNCTIONS =
            "rvs_set_doorlock,rvs_set_air_conditioner,rvs_set_tailgate,rvs_exe_findme"

        fun extractSnapshot(payload: JsonObject): VehicleSnapshot? {
            val data = payload["data"] as? JsonObject ?: return null
            val status = data["status"] as? JsonObject ?: data
            val position = status["position_status"] as? JsonObject ?: return null
            val latitude = position["latitude"].asDoubleOrNull() ?: return null
            val longitude = position["longitude"].asDoubleOrNull() ?: return null
            if (!validGps(latitude, longitude)) return null

            val soc = status["soc_status"] as? JsonObject
            val exterior = status["exterior_status"] as? JsonObject
            val hvac = status["hvac_status"] as? JsonObject
            val rawTs = position["sample_time"].asLongOrNull()
                ?: soc?.get("sample_time").asLongOrNull()
                ?: return null
            val sampledAt = timestampToIsoUtc(rawTs) ?: return null
            val vehicleId = status["vehicle_id"].asStringOrNull()
                ?: data["vehicle_id"].asStringOrNull()
                ?: return null

            return VehicleSnapshot(
                vehicleId = vehicleId,
                sampledAt = sampledAt,
                latitude = latitude,
                longitude = longitude,
                soc = soc?.get("soc").asDoubleOrNull(),
                remainingRange = soc?.get("remaining_range").asDoubleOrNull(),
                remainingActualRange = soc?.get("remaining_actual_range").asDoubleOrNull(),
                mileage = exterior?.get("mileage").asDoubleOrNull(),
                insideTemperature = hvac?.get("temperature").asDoubleOrNull(),
                outsideTemperature = hvac?.get("outside_temperature").asDoubleOrNull()
            )
        }

        fun isValidJourneyId(value: String): Boolean =
            value.isNotEmpty() && value.length <= 128 && value.all {
                it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-'
            }
    }
}

class NioStationClient(
    private val config: LocalBackendConfig,
    private val brandProfile: BrandProfile,
    private val tokenProvider: () -> String,
    private val http: OkHttpClient = defaultGetClient(brandProfile.appUserAgent(config.effectiveAppVersion)),
    private val searchHttp: OkHttpClient = defaultGetClient(brandProfile.stationSearchUserAgent(config.effectiveAppVersion)),
    private val postHttp: OkHttpClient = defaultNoRetryClient(brandProfile.appUserAgent(config.effectiveAppVersion))
) {
    suspend fun fetchNearbyStations(latitude: Double, longitude: Double): NearbyStationResult =
        withContext(Dispatchers.IO) {
            requireVehicleConfigured()
            if (!validCoordinate(latitude, longitude)) {
                throw UpstreamApiException(400, "invalid_request", "valid latitude and longitude are required")
            }
            val token = currentToken()
            val bodyJson = buildJsonObject {
                put("latitude", latitude)
                put("longitude", longitude)
                put("recall_latitude", latitude)
                put("recall_longitude", longitude)
                put("zoom_level", CAPTURED_ZOOM_LEVEL)
                put("screen_ratio", CAPTURED_SCREEN_RATIO)
                put("with_recall", true)
                putJsonObject("filter") {
                    put("resource_types", "PS")
                }
                putJsonObject("vehicle_info") {
                    put("vehicle_id", config.vehicleId.trim())
                    put("model_type", config.effectiveModelType)
                    put("model_type_year", "G1.2")
                    put("vehicle_latitude", latitude)
                    put("vehicle_longitude", longitude)
                }
            }.toString()

            val query = listOf(
                "app_id" to config.effectiveAppId,
                "region" to config.region.trim(),
                "lang" to config.language.trim().replace('-', '_').lowercase(),
                "app_ver" to config.effectiveAppVersion,
                "timestamp" to Instant.now().epochSecond.toString(),
                "device_id" to config.deviceId.trim(),
                "scene" to "resource",
                "biz_type" to "around_detail",
                "scene_info" to "auto"
            )
            val url = NioCrypto.signNearbyPost(
                brand = brandProfile,
                queryPairs = query,
                jsonBody = bodyJson,
                bearerToken = token
            )
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json,text/json,text/plain")
                .header("Accept-Encoding", "identity")
                .header("Content-Type", "application/json")
                .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val envelope = executeEnvelopeRequest(postHttp, request)
            val code = envelope["result_code"].asStringOrNull()
                ?: throw UpstreamApiException(502, "upstream_error", "NIO nearby-station response was invalid")
            if (code != "success" && code != "0") {
                throw UpstreamApiException(502, "upstream_error", "NIO nearby-station request was rejected: $code")
            }
            val data = decodeEncryptedEnvelopeData(envelope, brandProfile)
            parseNearbyResult(data, latitude, longitude, Instant.now().toString())
        }

    suspend fun searchStations(name: String): SwapStationSearchResult = withContext(Dispatchers.IO) {
        requireVehicleConfigured()
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 100 || trimmed.any { it.isISOControl() }) {
            throw UpstreamApiException(400, "invalid_request", "station search name is invalid")
        }
        val token = currentToken()
        val query = listOf(
            "app_id" to config.effectiveAppId,
            "region" to config.region.trim(),
            "lang" to config.language.trim(),
            "app_ver" to config.effectiveAppVersion,
            "timestamp" to Instant.now().epochSecond.toString(),
            "device_id" to config.deviceId.trim(),
            "keywords" to trimmed,
            "biz_type" to "front_page"
        )
        val url = NioCrypto.signVehicleOrStationGet(
            origin = brandProfile.appOrigin,
            path = brandProfile.stationSearchPath,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json,text/json,text/plain")
            .get()
            .build()
        val envelope = executeEnvelopeRequest(searchHttp, request)
        val code = envelope["result_code"].asStringOrNull()
            ?: throw UpstreamApiException(502, "upstream_error", "NIO station-search response was invalid")
        if (code != "success" && code != "0") {
            val msg = envelope["display_msg"].asStringOrNull()
                ?: envelope["debug_msg"].asStringOrNull()
                ?: code
            throw UpstreamApiException(502, "upstream_rejected", "NIO station-search request was rejected: $msg")
        }
        val requestId = envelope["request_id"].asStringOrNull()
        val data = decodeEncryptedEnvelopeData(envelope, brandProfile)
        SwapStationSearchResult(
            query = trimmed,
            source = "remote",
            requestId = requestId,
            stations = parseSearchStations(data)
        )
    }

    suspend fun fetchStationLive(
        stationId: String,
        knownStationName: String? = null,
        straightLineDistanceKm: Double? = null
    ): StationLiveBundle = withContext(Dispatchers.IO) {
        requireVehicleConfigured()
        if (!isValidStationId(stationId)) {
            throw UpstreamApiException(400, "invalid_request", "station id is invalid")
        }
        val token = currentToken()
        val path = "${brandProfile.stationPathPrefix}${NioCrypto.quoteRfc3986(stationId)}"
        val query = listOf(
            "region" to config.region.trim(),
            "vehicle_id" to config.vehicleId.trim(),
            "device_id" to config.deviceId.trim(),
            "lang" to config.language.trim().replace('-', '_').lowercase(),
            "app_ver" to config.effectiveAppVersion,
            "app_id" to config.effectiveAppId
        )
        val url = NioCrypto.signVehicleOrStationGet(
            origin = brandProfile.appOrigin,
            path = path,
            queryPairs = query,
            bearerToken = token,
            timestampSeconds = Instant.now().epochSecond,
            brand = brandProfile
        )
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json,text/json,text/plain")
            .get()
            .build()
        val envelope = executeEnvelopeRequest(http, request)
        val payload = decodeEncryptedEnvelopeData(envelope, brandProfile)
        parseStationLiveBundle(
            stationId = stationId,
            payload = payload,
            fallbackName = knownStationName ?: stationId,
            straightLineDistanceKm = straightLineDistanceKm
        )
    }

    private fun requireVehicleConfigured() {
        val token = currentToken()
        if (token.isEmpty() || config.vehicleId.trim().isEmpty() || config.deviceId.trim().isEmpty() ||
            config.effectiveAppId.isEmpty() || (brandProfile.brand == Brand.ONVO && brandProfile.signingSalt.isEmpty())
        ) {
            throw UpstreamApiException(503, "vehicle_not_configured", "NIO vehicle credentials are not configured")
        }
    }

    private fun currentToken(): String = LocalBackendConfig.normalizeBearerToken(tokenProvider())

    fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        searchHttp.dispatcher.executorService.shutdown()
        searchHttp.connectionPool.evictAll()
        postHttp.dispatcher.executorService.shutdown()
        postHttp.connectionPool.evictAll()
    }

    companion object {
        private const val CAPTURED_ZOOM_LEVEL = 14
        private const val CAPTURED_SCREEN_RATIO = 1.4586666666666666

        fun isValidStationId(value: String): Boolean =
            value.startsWith("PS-NIO-") &&
                value.length > "PS-NIO-".length &&
                value.length <= 128 &&
                value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

        fun parseStationLiveBundle(
            stationId: String,
            payload: JsonObject,
            fallbackName: String,
            straightLineDistanceKm: Double? = null
        ): StationLiveBundle {
            val nowInstant = Instant.now()
            val capturedAt = nowInstant.toString()
            val payloadName = payload["name"].asStringOrNull()?.trim()?.ifEmpty { null }
                ?: (payload["data"] as? JsonObject)?.get("name").asStringOrNull()?.trim()?.ifEmpty { null }
            val stationName = payloadName ?: fallbackName
            val address = payload["address"].asStringOrNull()?.trim()?.ifEmpty { null }
            val coords = parseLocationPair(payload["location"].asStringOrNull())

            val feeInfo = payload["fee_info"] as? JsonObject
            val currentFees = parseFeeItems(feeInfo?.get("current_fee") as? JsonArray)
            val feePeriods = (feeInfo?.get("detail") as? JsonArray).orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val tp = obj["time_period"].asStringOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val fees = parseFeeItems(obj["fee"] as? JsonArray)
                if (fees.isEmpty()) null else StationFeePeriodDto(timePeriod = tp, fees = fees)
            }
            val feeNotices = (feeInfo?.get("fee_special_desc_array") as? JsonArray).orEmpty()
                .mapNotNull { it.asStringOrNull()?.trim()?.ifEmpty { null } }
            val feeTimezone = feeInfo?.get("timezone").asStringOrNull()
                ?: feeInfo?.get("time_zone").asStringOrNull()

            val readiness = parseBatteryReadiness(payload, nowInstant)
            val available75 = readiness.filter {
                it.capacityKwh == 75.0 &&
                    it.batteryOccupied == false &&
                    (it.progressPercent ?: -1.0) >= 92.0
            }.map {
                StationAvailableBatteryDto(
                    batteryId = null,
                    slotId = it.slotId,
                    batteryCapSeries = it.batteryCapSeries,
                    capacityKwh = it.capacityKwh,
                    socPercent = it.progressPercent,
                    occupied = it.batteryOccupied ?: false,
                    productionDate = it.productionDate
                )
            }

            val queue = StationLiveQueueDto(
                vehiclesAhead = payload["wait_in_line"].asLongOrNull()?.toInt(),
                estimatedWaitMinutes = null,
                navigationCount = payload["nav_count"].asLongOrNull()?.toInt(),
                waitingDescription = payload["waiting_desc"].asStringOrNull()
                    ?: payload["wait_in_line_desc"].asStringOrNull(),
                observedAt = capturedAt,
                upstreamUpdatedAt = null
            )

            val tags = (payload["rich_tags"] as? JsonArray).orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val text = obj["text"].asStringOrNull()?.trim()?.ifEmpty { null } ?: return@mapNotNull null
                StationStatusTagDto(text = text, type = obj["type"].asStringOrNull())
            }

            val response = StationLiveResponse(
                stationId = stationId,
                stationName = stationName,
                straightLineDistanceKm = straightLineDistanceKm,
                capturedAt = capturedAt,
                available75Count = available75.size,
                available75Batteries = available75,
                batteryReadiness = readiness,
                currentFees = currentFees,
                feePeriods = feePeriods,
                feeNotices = feeNotices,
                feeTimezone = feeTimezone,
                isScannable = payload["is_scannable"].asBooleanOrNull(),
                notification = payload["notification"].asStringOrNull()?.trim()?.ifEmpty { null },
                statusTags = tags,
                queue = queue
            )
            return StationLiveBundle(
                response = response,
                latitude = coords?.first,
                longitude = coords?.second,
                address = address
            )
        }

        private fun parseBatteryReadiness(payload: JsonObject, capturedAt: Instant): List<StationBatteryReadinessDto> {
            val battery = payload["battery"] as? JsonObject ?: return emptyList()
            val values: List<JsonObject> = (battery["battery_cap_level_sort_list"] as? JsonArray)?.flatMap { groupElem ->
                val group = groupElem as? JsonObject ?: return@flatMap emptyList()
                (group["battery_list"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            } ?: (battery["battery_list"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

            return values.map { item ->
                val batteryId = item["battery_id"].asStringOrNull().orEmpty()
                val desc = item["lower_case_desc"].asStringOrNull()
                val chargingDesc = item["charging_time_desc"].asStringOrNull()?.takeIf { it.isNotBlank() }
                val minutes = item["charging_time_desc"].asLongOrNull()?.toInt()
                    ?.takeIf { it in 1..1440 }
                val completeAt = minutes?.let { capturedAt.plusSeconds(it * 60L).toString() }
                StationBatteryReadinessDto(
                    slotId = item["slot_id"].asLongOrNull()?.toInt(),
                    batteryCapSeries = item["battery_cap_series"].asLongOrNull()?.toInt(),
                    capacityKwh = capacityFromValue(item, batteryId, desc),
                    progressPercent = item["progress"].asDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 },
                    batteryOccupied = item["battery_occupied"].asBooleanFlexibleOrNull(),
                    chargingRemainingMinutes = minutes,
                    chargingTimeDescription = chargingDesc,
                    estimatedChargeCompleteAt = completeAt,
                    batteryId = null,
                    productionDate = productionDateFromId(batteryId)
                )
            }.sortedBy { it.slotId ?: Int.MAX_VALUE }
        }

        private fun capacityFromValue(item: JsonObject, batteryId: String, description: String?): Double? {
            if (description?.contains("102") == true) return 102.0
            val fromSeries = when (item["battery_cap_series"].asLongOrNull()?.toInt()) {
                0 -> 70.0
                3 -> 75.0
                2 -> 100.0
                8 -> 102.0
                else -> null
            }
            if (fromSeries != null) return fromSeries
            val fromDesc = description?.let { d ->
                when {
                    d.contains("150") -> 150.0
                    d.contains("102") -> 102.0
                    d.contains("100") -> 100.0
                    d.contains("75") -> if (batteryId.startsWith("P007")) 70.0 else 75.0
                    d.contains("70") -> 70.0
                    d.contains("85") -> 85.0
                    d.contains("60") -> 60.0
                    else -> null
                }
            }
            if (fromDesc != null) return fromDesc
            return when (item["battery_cap_level"].asLongOrNull()?.toInt()) {
                5 -> 60.0
                6 -> 85.0
                8 -> 102.0
                else -> null
            }
        }

        private fun productionDateFromId(batteryId: String): String? {
            if (batteryId.length < 15) return null
            val sub = batteryId.substring(10, 15)
            if (!sub.all { it in '0'..'9' }) return null
            val ordinal = sub.substring(0, 3).toIntOrNull() ?: return null
            val year = 2000 + (sub.substring(3, 5).toIntOrNull() ?: return null)
            return runCatching { LocalDate.ofYearDay(year, ordinal).toString() }.getOrNull()
        }

        private fun parseFeeItems(arr: JsonArray?): List<StationFeeItemDto> =
            arr.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj["name"].asStringOrNull() ?: return@mapNotNull null
                val fee = obj["fee"].asStringOrNull() ?: return@mapNotNull null
                val feeType = obj["type"].asStringOrNull()
                val normalizedName = name.trim().replace(" ", "").lowercase()
                val isTotal = feeType?.lowercase()?.contains("total_fee") == true ||
                    normalizedName in setOf("合计", "总计", "总费用", "total", "totalfee")
                StationFeeItemDto(
                    name = name,
                    fee = fee,
                    unit = obj["unit"].asStringOrNull().orEmpty(),
                    currency = obj["currency"].asStringOrNull() ?: "¥",
                    feeType = feeType,
                    isTotal = isTotal
                )
            }

        private fun parseNearbyResult(
            data: JsonObject,
            centerLat: Double,
            centerLon: Double,
            fetchedAt: String
        ): NearbyStationResult {
            val names = mutableMapOf<String, String>()
            val contentModules = ((data["recall_result"] as? JsonObject)
                ?.get("content_modules") as? JsonArray).orEmpty()
            for (moduleElem in contentModules) {
                val moduleObj = moduleElem as? JsonObject ?: continue
                val moduleText = moduleObj["module_data"].asStringOrNull() ?: continue
                val detailRoot = runCatching { LocalBackendJson.parseToJsonElement(moduleText) }.getOrNull()
                    as? JsonObject ?: continue
                val detail = detailRoot["detail"] as? JsonObject ?: continue
                if (detail["sub_type"].asStringOrNull() != "PowerSwap") continue
                val id = detail["id"].asStringOrNull() ?: continue
                val name = detail["name"].asStringOrNull() ?: continue
                names[id] = name
            }

            val stationsMap = linkedMapOf<String, NearbyStation>()
            for (pinKey in listOf("map_pins", "open_pin_list")) {
                val pins = (data[pinKey] as? JsonArray).orEmpty()
                for (pinElem in pins) {
                    val pin = pinElem as? JsonObject ?: continue
                    val id = pin["id"].asStringOrNull() ?: continue
                    val lat = pin["latitude"].asDoubleOrNull() ?: continue
                    val lon = pin["longitude"].asDoubleOrNull() ?: continue
                    if (pin["sub_type"].asStringOrNull() != "PowerSwap" ||
                        !id.startsWith("PS-NIO-") ||
                        !validCoordinate(lat, lon)
                    ) {
                        continue
                    }
                    if (!stationsMap.containsKey(id)) {
                        val distKm = (haversineKm(centerLat, centerLon, lat, lon) * 10.0).roundToLong() / 10.0
                        stationsMap[id] = NearbyStation(
                            stationId = id,
                            name = names[id],
                            latitude = lat,
                            longitude = lon,
                            straightLineDistanceKm = distKm
                        )
                    }
                }
            }
            val sorted = stationsMap.values.sortedWith(
                compareBy<NearbyStation>({ it.straightLineDistanceKm }, { it.stationId })
            )
            return NearbyStationResult(
                source = "nio_cn_around_recall",
                coverage = "upstream_viewport_results_not_a_radius_complete_list",
                fetchedAt = fetchedAt,
                viewportScreenRatio = CAPTURED_SCREEN_RATIO,
                viewportZoomLevel = CAPTURED_ZOOM_LEVEL,
                stations = sorted
            )
        }

        private fun parseSearchStations(data: JsonObject): List<SwapStationSearchItem> {
            val tabs = (data["search_tabs"] as? JsonArray).orEmpty()
            return tabs.asSequence()
                .mapNotNull { it as? JsonObject }
                .filter { it["tab_type"].asStringOrNull() == "recharge" }
                .flatMap { (it["tab_data"] as? JsonArray).orEmpty().asSequence() }
                .mapNotNull { it as? JsonObject }
                .filter {
                    it["sub_type"].asStringOrNull() == "PowerSwap" &&
                        it["id"].asStringOrNull()?.startsWith("PS-NIO-") == true
                }
                .mapNotNull { item ->
                    val id = item["id"].asStringOrNull() ?: return@mapNotNull null
                    val coords = parseLocationPair(item["location"].asStringOrNull()) ?: return@mapNotNull null
                    val subTitle = item["sub_title"].asStringOrNull()?.takeIf { it.isNotBlank() }
                    SwapStationSearchItem(
                        stationId = id,
                        name = item["title"].asStringOrNull().orEmpty(),
                        address = subTitle,
                        iconUrl = item["icon"].asStringOrNull(),
                        latitude = coords.first,
                        longitude = coords.second
                    )
                }
                .toList()
        }

        private fun parseLocationPair(raw: String?): Pair<Double, Double>? {
            val text = raw ?: return null
            val idx = text.indexOf(',')
            if (idx <= 0 || idx >= text.length - 1) return null
            val lon = text.substring(0, idx).trim().toDoubleOrNull() ?: return null
            val lat = text.substring(idx + 1).trim().toDoubleOrNull() ?: return null
            if (!validCoordinate(lat, lon)) return null
            return lat to lon
        }
    }
}

class NioLoginClient(
    private val config: LocalBackendConfig,
    private val brandProfile: BrandProfile,
    private val onTokenUpdated: suspend (String) -> Unit,
    private val http: OkHttpClient = defaultNoRetryClient(brandProfile.loginUserAgent(config.effectiveAppVersion))
) {
    private data class PendingChallenge(
        val id: String,
        val encryptedMobile: String,
        val cookie: String,
        val sessionId: String,
        val createdAtMs: Long
    )

    private val smsGate = Mutex()
    private val pendingLock = Any()
    private var pending: PendingChallenge? = null
    private val secureRandom = SecureRandom()

    suspend fun sendSms(mobile: String): NioSmsChallenge {
        requireLoginConfigured()
        if (mobile.length != 11 || mobile[1] !in '3'..'9' || !mobile.all { it in '0'..'9' }) {
            throw UpstreamApiException(400, "invalid_request", "invalid mobile number")
        }
        return smsGate.withLock {
            val encryptedMobile = NioCrypto.encryptMobileAes256Cbc(
                mobile = mobile,
                key = brandProfile.mobileAesKeyBytes(),
                iv = brandProfile.mobileAesIvBytes()
            )
            synchronized(pendingLock) { pending = null }

            val sessionId = UUID.randomUUID().toString()
            val deviceId = config.deviceId.trim().lowercase()
            val nonce = buildString(32) {
                repeat(32) {
                    append(('A'.code + secureRandom.nextInt(26)).toChar())
                }
            }
            val form = listOf(
                "classifier" to "login",
                "client_id" to deviceId,
                "country_code" to "86",
                "device_id" to deviceId,
                "mobile" to encryptedMobile,
                "nonce" to nonce,
                "terminal" to """{"model":"iPad","name":"iPad"}"""
            )
            val (payload, cookies) = withContext(Dispatchers.IO) {
                postLoginForm(brandProfile.smsPath, form, sessionId, cookie = null)
            }
            checkBusiness(payload)
            val routeCookie = extractRoutingCookie(cookies)
            val id = UUID.randomUUID().toString()
            synchronized(pendingLock) {
                pending = PendingChallenge(
                    id = id,
                    encryptedMobile = encryptedMobile,
                    cookie = routeCookie,
                    sessionId = sessionId,
                    createdAtMs = System.currentTimeMillis()
                )
            }
            NioSmsChallenge(challengeId = id, expiresInSeconds = 600)
        }
    }

    suspend fun login(challengeId: String, verificationCode: String): NioLoginResult {
        requireLoginConfigured()
        if (verificationCode.length != 6 || !verificationCode.all { it in '0'..'9' }) {
            throw UpstreamApiException(400, "invalid_request", "invalid verification code")
        }
        val active = synchronized(pendingLock) {
            val current = pending
            if (current == null ||
                current.id != challengeId.trim() ||
                System.currentTimeMillis() - current.createdAtMs > 600_000L
            ) {
                null
            } else {
                pending = null
                current
            }
        } ?: throw UpstreamApiException(400, "invalid_request", "no matching unexpired SMS challenge")

        val deviceId = config.deviceId.trim().lowercase()
        val form = listOf(
            "client_id" to deviceId,
            "country_code" to "86",
            "device_id" to deviceId,
            "mobile" to active.encryptedMobile,
            "terminal" to """{"name":"iPad","model":"iPad"}""",
            "verification_code" to verificationCode
        )
        val (payload, _) = withContext(Dispatchers.IO) {
            postLoginForm(brandProfile.loginPath, form, active.sessionId, cookie = active.cookie)
        }
        checkBusiness(payload)
        val data = payload["data"] as? JsonObject
            ?: throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login returned an invalid response")
        for (key in listOf("access_token", "refresh_token", "token_key", "token_type")) {
            val value = data[key].asStringOrNull()
                ?: throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login response missing $key")
            if (value.isEmpty() || value.length > 4096 || value.any { it.isWhitespace() }) {
                throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login response invalid $key")
            }
        }
        val tokenType = data["token_type"].asStringOrNull().orEmpty()
        if (!tokenType.equals("bearer", ignoreCase = true)) {
            throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login returned non-bearer token_type")
        }
        val accessToken = data["access_token"].asStringOrNull().orEmpty()
        onTokenUpdated(accessToken)
        return NioLoginResult(
            resultCode = "success",
            backendConfigSaved = true,
            vehicleClientReloaded = true,
            data = data
        )
    }

    private fun postLoginForm(
        path: String,
        form: List<Pair<String, String>>,
        sessionId: String,
        cookie: String?
    ): Pair<JsonObject, List<String>> {
        val deviceId = config.deviceId.trim().lowercase()
        val query = listOf(
            "app_id" to config.effectiveAppId,
            "region" to config.region.trim(),
            "lang" to config.language.trim(),
            "app_ver" to config.effectiveAppVersion,
            "timestamp" to Instant.now().epochSecond.toString(),
            "device_id" to deviceId
        )
        val url = NioCrypto.signLoginPost(
            origin = brandProfile.appOrigin,
            path = path,
            brand = brandProfile,
            queryPairs = query,
            form = form
        )
        val formBody = FormBody.Builder(Charsets.UTF_8).apply {
            form.forEach { (k, v) -> add(k, v) }
        }.build()

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json,text/json,text/plain")
            .header("Accept-Language", "zh-CN")
            .header("x-request-session-id", sessionId)
            .post(formBody)
        if (cookie != null) {
            reqBuilder.header("Cookie", cookie)
        }
        val response = try {
            http.newCall(reqBuilder.build()).execute()
        } catch (e: IOException) {
            throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login request failed: ${e.message}")
        }
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login returned HTTP ${resp.code}")
            }
            val setCookies = resp.headers("Set-Cookie")
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.size > 1024 * 1024) {
                throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login response too large")
            }
            val payload = runCatching {
                LocalBackendJson.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            }.getOrElse {
                throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login returned invalid JSON")
            }
            return payload to setCookies
        }
    }

    private fun extractRoutingCookie(setCookies: List<String>): String {
        val routes = setCookies.mapNotNull { headerVal ->
            val firstPart = headerVal.substringBefore(';').trim()
            if (firstPart.startsWith("tgw_l7_route=")) {
                firstPart.removePrefix("tgw_l7_route=")
            } else {
                null
            }
        }
        if (routes.size != 1 ||
            routes[0].isEmpty() ||
            routes[0].length > 4096 ||
            routes[0].any { it.isISOControl() || it == ',' || it == ';' || it.isWhitespace() }
        ) {
            throw UpstreamApiException(502, "nio_login_upstream_error", "NIO login missing valid routing cookie")
        }
        return "tgw_l7_route=${routes[0]}"
    }

    private fun checkBusiness(payload: JsonObject) {
        val code = payload["result_code"].asStringOrNull()
        if (code == "success") return
        val resolvedCode = code ?: "unknown"
        val displayMsg = payload["display_msg"].asStringOrNull()?.takeIf { it.length <= 500 }
        val message = payload["message"].asStringOrNull()?.takeIf { it.length <= 500 }
        val detail = displayMsg ?: message ?: ""
        throw UpstreamApiException(502, "nio_login_rejected", "$resolvedCode: $detail")
    }

    private fun requireLoginConfigured() {
        if (!config.isLoginConfigured) {
            throw UpstreamApiException(
                503,
                "login_not_configured",
                "NIO_DEVICE_ID (32 hex chars), App ID, and Signing Salt (ONVO) are required for NIO login"
            )
        }
    }

    fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

class VehicleControlClient(
    private val config: LocalBackendConfig,
    private val brandProfile: BrandProfile,
    private val tokenProvider: () -> String,
    private val vehicleHttpOverride: OkHttpClient? = null,
    private val appHttpOverride: OkHttpClient? = null,
    private val pollDelayOverrideMs: Long? = null
) {
    private val gate = Mutex()
    private val secureRandom = SecureRandom()
    private val controlHost: String
    private val vehicleHttp: OkHttpClient
    private val appHttp: OkHttpClient

    init {
        val (host, _) = brandProfile.controlHostPort()
            ?: throw IllegalArgumentException("control origin host is invalid")
        controlHost = host
        val userAgent = brandProfile.controlUserAgent(config.effectiveAppVersion)
        vehicleHttp = vehicleHttpOverride ?: NioCrypto.PinnedIcarTls.buildClient(
            clientCertPem = config.clientCertPem,
            clientKeyPem = config.clientKeyPem,
            serverCaPem = config.serverCaPem,
            expectedHost = controlHost,
            expectedLeafSha256 = brandProfile.controlLeafSha256,
            userAgent = userAgent
        )
        appHttp = appHttpOverride ?: defaultNoRetryClient(userAgent)
    }

    suspend fun execute(input: ActionInput): ActionOutcome {
        val action = VehicleAction.parse(input.action)
            ?: throw UpstreamApiException(400, "invalid_vehicle_action", "invalid vehicle command input: unknown action")
        if (input.confirmation != action.confirmation) {
            throw UpstreamApiException(400, "invalid_vehicle_action", "invalid vehicle command input: typed confirmation does not match action")
        }
        val expandMirrors = input.expandMirrors == true
        if (expandMirrors != (input.mirrorConfirmation == "EXPAND MIRRORS")) {
            throw UpstreamApiException(400, "invalid_vehicle_action", "invalid vehicle command input: mirror expansion needs its own exact confirmation")
        }
        if (expandMirrors && action != VehicleAction.GUARD_ON && action != VehicleAction.GUARD_OFF) {
            throw UpstreamApiException(400, "invalid_vehicle_action", "invalid vehicle command input: mirror expansion is only available with guard mode")
        }
        if (action.needsPin && config.controlPin.trim().isEmpty()) {
            throw UpstreamApiException(503, "vehicle_pin_unavailable", "server-side vehicle PIN is unavailable")
        }

        // Validate ordinary command parameters before any credential-bearing upstream request.
        buildCommand(
            action = action,
            vehicleId = config.vehicleId.trim(),
            deviceId = config.deviceId.trim(),
            encryptedPin = if (action.needsPin) "placeholder" else null,
            keyId = if (action.needsPin) "placeholder" else null,
            temperature = input.temperature,
            recirculation = input.recirculation
        )

        return gate.withLock {
            val checkedDoorAction = action == VehicleAction.UNLOCK_START || action == VehicleAction.LOCK
            val doorState = if (checkedDoorAction) {
                coroutineScope {
                    val e2e = async { verifyE2eCompatibility() }
                    val parked = async { requireParked() }
                    val doors = async { doorState() }
                    e2e.await()
                    parked.await()
                    doors.await()
                }
            } else {
                null
            }

            if (action == VehicleAction.UNLOCK_DOORS) {
                verifyE2eCompatibility()
            }
            if (!checkedDoorAction && action.requiresParked) {
                requireParked()
            }
            if (doorState != null) {
                if (action == VehicleAction.LOCK && doorState.lockStatus == 1L) {
                    return@withLock ActionOutcome(
                        action = action.wireName,
                        status = "already_desired",
                        verified = true,
                        mirrors = null
                    )
                }
                if (!doorState.allClosed) {
                    throw UpstreamApiException(409, "vehicle_state_unsafe", "vehicle state is not safe or unambiguous for this action")
                }
            }

            val guardAlreadyDesired = if (action == VehicleAction.GUARD_ON || action == VehicleAction.GUARD_OFF) {
                guardEnabled() == (action == VehicleAction.GUARD_ON)
            } else {
                false
            }

            if (action == VehicleAction.MIRROR_EXPAND && mirrorsExpanded()) {
                return@withLock ActionOutcome(
                    action = action.wireName,
                    status = "already_desired",
                    verified = true,
                    mirrors = null
                )
            }

            var encryptedPin: String? = null
            var keyId: String? = null
            if (action.needsPin) {
                val (pubKey, fetchedKeyId) = pinKey()
                encryptedPin = runCatching { NioCrypto.encryptPin(config.controlPin.trim(), pubKey) }
                    .getOrElse { throw UpstreamApiException(502, "vehicle_action_failed", "PIN encryption failed: ${it.message}") }
                keyId = fetchedKeyId
            }

            if (!guardAlreadyDesired) {
                sendCommand(
                    action = action,
                    encryptedPin = encryptedPin,
                    keyId = keyId,
                    temperature = input.temperature,
                    recirculation = input.recirculation
                )
                if (action.pollsState) {
                    pollState(action)
                }
            }

            var mirrors: String? = null
            if (expandMirrors) {
                if (mirrorsExpanded()) {
                    mirrors = "already_expanded"
                } else {
                    sendCommand(VehicleAction.MIRROR_EXPAND, null, null, null, null)
                    mirrors = "accepted_unverified"
                }
            }

            val verified = action.verifiedAfterPoll
            val status = when {
                guardAlreadyDesired -> "already_desired"
                verified -> "verified"
                else -> "accepted_unverified"
            }
            ActionOutcome(
                action = action.wireName,
                status = status,
                verified = verified,
                mirrors = mirrors
            )
        }
    }

    private suspend fun request(
        method: String,
        origin: String,
        path: String,
        extraQuery: List<Pair<String, String>> = emptyList(),
        form: List<Pair<String, String>>? = null,
        headers: List<Pair<String, String>> = emptyList()
    ): JsonObject = withContext(Dispatchers.IO) {
        val bearerToken = LocalBackendConfig.normalizeBearerToken(tokenProvider())
        val url = NioCrypto.signControlRequest(
            origin = origin,
            method = method,
            path = path,
            brand = brandProfile,
            appId = config.effectiveAppId,
            region = config.region.trim(),
            language = config.language.trim(),
            appVersion = config.effectiveAppVersion,
            deviceId = config.deviceId.trim(),
            bearerToken = bearerToken,
            timestampSeconds = Instant.now().epochSecond,
            extraQuery = extraQuery,
            form = form
        )

        val client = if (origin == brandProfile.controlOrigin) vehicleHttp else appHttp
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json,text/json,text/plain")
            .header("Accept-Language", "zh-CN,zh-Hans;q=0.9")
        for ((name, value) in headers) {
            reqBuilder.header(name, value)
        }
        if (method.equals("POST", ignoreCase = true)) {
            val body = if (form != null) {
                FormBody.Builder(Charsets.UTF_8).apply {
                    form.forEach { (k, v) -> add(k, v) }
                }.build()
            } else {
                ByteArray(0).toRequestBody("application/x-www-form-urlencoded".toMediaType())
            }
            reqBuilder.post(body)
        } else {
            reqBuilder.get()
        }

        val response = try {
            client.newCall(reqBuilder.build()).execute()
        } catch (e: IOException) {
            throw UpstreamApiException(502, "vehicle_action_failed", "upstream vehicle request failed: ${e.message}")
        }
        response.use { resp ->
            val rawBytes = resp.body?.bytes() ?: ByteArray(0)
            if (rawBytes.size > MAX_RESPONSE) {
                throw UpstreamApiException(502, "vehicle_action_failed", "upstream vehicle response exceeded 1 MiB")
            }
            val parsed = runCatching {
                LocalBackendJson.parseToJsonElement(rawBytes.toString(Charsets.UTF_8))
            }.getOrNull()

            if (!resp.isSuccessful) {
                if (parsed != null) {
                    classifyUpstreamError(parsed)?.let { throw it }
                }
                if (resp.code == 401) {
                    throw UpstreamApiException(
                        401,
                        "upstream_auth_failed",
                        buildUpstreamAuthFailureMessage(subCode = null, displayMsg = null)
                    )
                }
                throw UpstreamApiException(502, "vehicle_action_failed", "upstream vehicle response was rejected (HTTP ${resp.code})")
            }

            val payload = parsed as? JsonObject
                ?: throw UpstreamApiException(502, "vehicle_action_failed", "upstream vehicle response was invalid")
            if (!businessSuccess(payload)) {
                classifyUpstreamError(payload)?.let { throw it }
                throw UpstreamApiException(502, "vehicle_action_failed", "upstream vehicle response was invalid")
            }
            payload
        }
    }

    private suspend fun statusField(field: String): JsonObject {
        val path = "/api/2/rvs/vehicle/${NioCrypto.quoteRfc3986(config.vehicleId.trim())}/status"
        return request(
            method = "GET",
            origin = brandProfile.controlOrigin,
            path = path,
            extraQuery = listOf("field" to field)
        )
    }

    private suspend fun requireParked() {
        val payload = statusField("exterior")
        if (uniqueLong(payload, "vehicle_state") != 2L) {
            throw UpstreamApiException(409, "vehicle_state_unsafe", "vehicle state is not safe or unambiguous for this action")
        }
    }

    private suspend fun verifyE2eCompatibility() {
        val payload = request(
            method = "GET",
            origin = brandProfile.switchCarsOrigin(),
            path = brandProfile.switchCarsPath
        )
        verifyE2eCompatibilityPayload(brandProfile.brand, payload, config.vehicleId.trim())
    }

    private data class DoorState(val lockStatus: Long, val allClosed: Boolean)

    private suspend fun doorState(): DoorState {
        val payload = statusField("door")
        val lock = uniqueLong(payload, "vehicle_lock_status")
            ?: throw UpstreamApiException(409, "vehicle_state_unsafe", "vehicle lock status unavailable")
        if (lock != 0L && lock != 1L) {
            throw UpstreamApiException(409, "vehicle_state_unsafe", "vehicle lock status ambiguous")
        }
        val ajarKeys = listOf(
            "door_ajar_front_left_status",
            "door_ajar_front_right_status",
            "door_ajar_rear_left_status",
            "door_ajar_rear_right_status"
        )
        val statuses = ajarKeys.map { key ->
            uniqueLong(payload, key)
                ?: throw UpstreamApiException(409, "vehicle_state_unsafe", "door status unavailable: $key")
        }
        return DoorState(lockStatus = lock, allClosed = statuses.all { it == 1L })
    }

    private suspend fun guardEnabled(): Boolean {
        val payload = statusField("offcar_mode_status")
        val modes = mutableListOf<Long>()
        collectValues(payload, "offcar_mode_status") { value ->
            val obj = value as? JsonObject ?: return@collectValues
            obj["defender_mode"].asLongOrNull()?.let { modes.add(it) }
        }
        return when {
            modes.size == 1 && modes[0] == 0L -> false
            modes.size == 1 && modes[0] == 2L -> true
            else -> throw UpstreamApiException(409, "vehicle_state_unsafe", "guard mode state unavailable")
        }
    }

    private suspend fun mirrorsExpanded(): Boolean {
        val payload = statusField("window")
        val left = uniqueLong(payload, "mirr_frnt_le_sts")
            ?: throw UpstreamApiException(409, "vehicle_state_unsafe", "mirror status unavailable")
        val right = uniqueLong(payload, "mirr_frnt_ri_sts")
            ?: throw UpstreamApiException(409, "vehicle_state_unsafe", "mirror status unavailable")
        if (left != right || (left != 0L && left != 1L)) {
            throw UpstreamApiException(409, "vehicle_state_unsafe", "mirror status ambiguous")
        }
        return left == 0L
    }

    private suspend fun acEnabled(): Boolean {
        val payload = statusField("hvac")
        return uniqueBoolean(payload, "air_conditioner_on")
            ?: throw UpstreamApiException(409, "vehicle_state_unsafe", "HVAC status unavailable")
    }

    private suspend fun pinKey(): Pair<String, String> {
        val query = mutableListOf<Pair<String, String>>()
        if (brandProfile.brand == Brand.NIO) {
            val nonce = buildString(32) {
                repeat(32) {
                    append(('A'.code + secureRandom.nextInt(26)).toChar())
                }
            }
            query.add("nonce" to nonce)
        }
        val payload = request(
            method = "GET",
            origin = brandProfile.pinEncryptionOrigin(),
            path = brandProfile.pinEncryptionPath,
            extraQuery = query
        )
        val key = uniqueString(payload, "key")
            ?.takeIf { it.isNotEmpty() }
            ?: throw UpstreamApiException(502, "vehicle_action_failed", "PIN public key missing in upstream response")
        val id = uniqueString(payload, "key_id")
            ?.takeIf { it.isNotEmpty() }
            ?: throw UpstreamApiException(502, "vehicle_action_failed", "PIN key_id missing in upstream response")
        return key to id
    }

    private suspend fun sendCommand(
        action: VehicleAction,
        encryptedPin: String?,
        keyId: String?,
        temperature: Double?,
        recirculation: Int?
    ) {
        val plan = buildCommand(
            action = action,
            vehicleId = config.vehicleId.trim(),
            deviceId = config.deviceId.trim(),
            encryptedPin = encryptedPin,
            keyId = keyId,
            temperature = temperature,
            recirculation = recirculation
        )
        // Single-flight POST: never retried.
        val payload = request(
            method = "POST",
            origin = brandProfile.controlOrigin,
            path = plan.path,
            extraQuery = plan.query,
            form = plan.form,
            headers = plan.headers
        )
        if (!commandAccepted(payload)) {
            throw UpstreamApiException(502, "vehicle_action_failed", "upstream vehicle command was not explicitly accepted")
        }
    }

    private suspend fun pollState(action: VehicleAction) {
        for (attempt in 0 until 18) {
            if (attempt != 0) {
                delay(pollDelayOverrideMs ?: statePollDelayMillis(attempt))
            }
            val observed = when (action) {
                VehicleAction.UNLOCK_START -> doorState().lockStatus == 0L
                VehicleAction.LOCK -> doorState().lockStatus == 1L
                VehicleAction.GUARD_ON -> guardEnabled()
                VehicleAction.GUARD_OFF -> !guardEnabled()
                VehicleAction.AC_ON -> acEnabled()
                VehicleAction.AC_OFF -> !acEnabled()
                else -> return
            }
            if (observed) return
        }
        throw UpstreamApiException(409, "vehicle_action_unverified", "vehicle command was accepted but its desired state was not observed")
    }

    fun close() {
        vehicleHttp.dispatcher.executorService.shutdown()
        vehicleHttp.connectionPool.evictAll()
        appHttp.dispatcher.executorService.shutdown()
        appHttp.connectionPool.evictAll()
    }

    companion object {
        private const val MAX_RESPONSE = 1024 * 1024

        fun statePollDelayMillis(attempt: Int): Long = when {
            attempt <= 0 -> 0L
            attempt <= 3 -> 1_000L
            else -> 3_000L
        }

        fun formatRustDouble(value: Double): String {
            return if (value % 1.0 == 0.0 && value >= Long.MIN_VALUE.toDouble() && value <= Long.MAX_VALUE.toDouble()) {
                value.toLong().toString()
            } else {
                value.toString()
            }
        }

        fun buildCommand(
            action: VehicleAction,
            vehicleId: String,
            deviceId: String,
            encryptedPin: String?,
            keyId: String?,
            temperature: Double?,
            recirculation: Int?
        ): CommandPlan {
            if (vehicleId.isEmpty() || deviceId.isEmpty()) {
                throw UpstreamApiException(400, "invalid_vehicle_action", "vehicle and device IDs are required")
            }
            if (action != VehicleAction.AC_ON && (temperature != null || recirculation != null)) {
                throw UpstreamApiException(400, "invalid_vehicle_action", "AC settings require ac-on")
            }

            val pathPrefix = "/api/1/vehicle/${NioCrypto.quoteRfc3986(vehicleId)}/command/"
            var form: MutableList<Pair<String, String>>? = mutableListOf("device_id" to deviceId)
            val query = mutableListOf<Pair<String, String>>()
            val headers = mutableListOf("X-Requested-Type" to "RemoveDeviceId")

            val route = when (action) {
                VehicleAction.UNLOCK_DOORS, VehicleAction.UNLOCK_START -> {
                    val pin = encryptedPin?.takeIf { it.isNotEmpty() }
                        ?: throw UpstreamApiException(400, "invalid_vehicle_action", "encrypted PIN is required")
                    val key = keyId?.takeIf { it.isNotEmpty() }
                        ?: throw UpstreamApiException(400, "invalid_vehicle_action", "PIN key ID is required")
                    val fields = form!!
                    fields.add("pin_code_key_id" to key)
                    fields.add("pin_code" to pin)
                    fields.add("operation_confirmed" to "true")
                    headers.add("X-E2e-Signature-Enable" to "true")
                    if (action == VehicleAction.UNLOCK_DOORS) {
                        fields.add("key_id" to key)
                        headers.add("X-Scene-Type" to "TestDrive")
                        "unlock_all_doors"
                    } else {
                        "unlock_immo"
                    }
                }
                VehicleAction.LOCK -> {
                    form!!.add("operation_confirmed" to "false")
                    headers.add("X-E2e-Signature-Enable" to "true")
                    "lock_doors"
                }
                VehicleAction.GUARD_ON -> {
                    form = mutableListOf("vid" to vehicleId)
                    query.add("operation_confirmed" to "true")
                    headers.add("X-Scene-Type" to "TestDrive")
                    "turn_on_defender_mode"
                }
                VehicleAction.GUARD_OFF -> {
                    form = mutableListOf("vid" to vehicleId)
                    "turn_off_defender_mode"
                }
                VehicleAction.MIRROR_EXPAND -> {
                    form = null
                    headers.add("Content-Type" to "application/x-www-form-urlencoded")
                    "stretch_rearview_mirror"
                }
                VehicleAction.FIND -> "findme"
                VehicleAction.FIND_STOP -> "stop_findme"
                VehicleAction.AC_ON -> {
                    val fields = form!!
                    fields.add("operation_confirmed" to "false")
                    if (temperature != null) {
                        if (!temperature.isFinite() || temperature !in 16.0..30.0) {
                            throw UpstreamApiException(400, "invalid_vehicle_action", "AC temperature must be 16–30 C")
                        }
                        fields.add("temperature" to formatRustDouble(temperature))
                    }
                    if (recirculation != null) {
                        if (recirculation !in 0..1) {
                            throw UpstreamApiException(400, "invalid_vehicle_action", "recirculation must be 0 or 1")
                        }
                        fields.add("recirculation" to recirculation.toString())
                    }
                    headers.add("exclude-confirmed" to "false")
                    "turn_on_air_conditioner"
                }
                VehicleAction.AC_OFF -> {
                    headers.add("cbn-ovr-ht-confirm" to "false")
                    "turn_off_air_conditioner"
                }
                VehicleAction.SEAT_HEAT_OFF -> "turn_off_seats_heating"
            }
            return CommandPlan(
                path = pathPrefix + route,
                query = query,
                form = form,
                headers = headers
            )
        }

        fun verifyE2eCompatibilityPayload(
            brand: Brand,
            payload: JsonElement,
            vehicleId: String
        ) {
            if (brand == Brand.NIO) {
                val matches = mutableListOf<Long>()
                fun walkNio(value: JsonElement) {
                    when (value) {
                        is JsonObject -> {
                            val profileVid = (value["vehicle_profile"] as? JsonObject)
                                ?.get("vehicle_id")
                                ?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
                            if (profileVid == vehicleId) {
                                val mode = (value["e2e_type"] as? JsonPrimitive)?.longOrNull
                                if (mode != null) {
                                    matches.add(mode)
                                }
                            } else {
                                value.values.forEach { walkNio(it) }
                            }
                        }
                        is JsonArray -> value.forEach { walkNio(it) }
                        else -> {}
                    }
                }
                walkNio(payload)
                if (matches.size == 1 && matches[0] == 0L) return
                throw UpstreamApiException(409, "vehicle_state_unsafe", "vehicle is not e2e compatible")
            }

            // ONVO Poseidon flat entries: `dk_cert_mode = "ecc"` replaces `e2e_type`.
            val matches = mutableListOf<Long?>()
            fun walkOnvo(value: JsonElement) {
                when (value) {
                    is JsonObject -> {
                        val topVid = (value["vehicle_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                        val nestedVid = (value["vehicle_profile"] as? JsonObject)
                            ?.get("vehicle_id")
                            ?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
                        if (topVid == vehicleId || nestedVid == vehicleId) {
                            val e2eElem = value["e2e_type"]
                            val mode = when (e2eElem) {
                                null, is JsonNull -> null
                                is JsonPrimitive -> if (e2eElem.isString) -1L else (e2eElem.longOrNull ?: -1L)
                                else -> -1L
                            }
                            matches.add(mode)
                        } else {
                            value.values.forEach { walkOnvo(it) }
                        }
                    }
                    is JsonArray -> value.forEach { walkOnvo(it) }
                    else -> {}
                }
            }
            walkOnvo(payload)
            if (matches.size == 1 && (matches[0] == null || matches[0] == 0L)) return
            throw UpstreamApiException(409, "vehicle_state_unsafe", "vehicle is not e2e compatible")
        }

        fun collectValues(value: JsonElement, key: String, visit: (JsonElement) -> Unit) {
            when (value) {
                is JsonObject -> {
                    for ((name, child) in value) {
                        if (name == key) {
                            visit(child)
                        }
                        collectValues(child, key, visit)
                    }
                }
                is JsonArray -> value.forEach { collectValues(it, key, visit) }
                else -> {}
            }
        }

        fun uniqueLong(payload: JsonElement, key: String): Long? {
            val found = mutableListOf<Long?>()
            collectValues(payload, key) { elem ->
                val prim = elem as? JsonPrimitive
                found.add(if (prim != null && !prim.isString) prim.longOrNull else null)
            }
            return if (found.size == 1) found[0] else null
        }

        fun uniqueBoolean(payload: JsonElement, key: String): Boolean? {
            val found = mutableListOf<Boolean?>()
            collectValues(payload, key) { elem ->
                val prim = elem as? JsonPrimitive
                found.add(if (prim != null && !prim.isString) prim.booleanOrNull else null)
            }
            return if (found.size == 1) found[0] else null
        }

        fun uniqueString(payload: JsonElement, key: String): String? {
            val found = mutableListOf<String?>()
            collectValues(payload, key) { elem ->
                val prim = elem as? JsonPrimitive
                found.add(if (prim != null && prim.isString) prim.contentOrNull else null)
            }
            return if (found.size == 1) found[0] else null
        }

        private enum class StatusPresence { ABSENT, AMBIGUOUS }

        private fun statusValue(payload: JsonElement, key: String): Pair<StatusPresence?, String?> {
            val found = mutableListOf<JsonElement>()
            collectValues(payload, key) { found.add(it) }
            return when {
                found.isEmpty() -> StatusPresence.ABSENT to null
                found.size == 1 -> {
                    val single = found[0]
                    if (single is JsonPrimitive && single !is JsonNull && (single.isString || single.longOrNull != null || single.doubleOrNull != null)) {
                        null to single.content
                    } else {
                        StatusPresence.AMBIGUOUS to null
                    }
                }
                else -> StatusPresence.AMBIGUOUS to null
            }
        }

        fun classifyUpstreamError(payload: JsonElement): UpstreamApiException? {
            upstreamAuthFailureException(payload)?.let { return it }
            val (_, rawCode) = statusValue(payload, "result_code")
            val code = rawCode?.trim()?.lowercase() ?: return null
            return when (code) {
                "api_not_accessible" -> UpstreamApiException(
                    403,
                    "vehicle_action_not_accessible",
                    "upstream vehicle API is not accessible for this account or vehicle"
                )
                "sign_failed" -> UpstreamApiException(
                    502,
                    "vehicle_signature_failed",
                    "upstream vehicle request signature was rejected"
                )
                else -> null
            }
        }

        fun businessSuccess(payload: JsonElement): Boolean {
            for (key in listOf("result_code", "code")) {
                val (presence, value) = statusValue(payload, key)
                if (presence == StatusPresence.ABSENT) continue
                if (presence == StatusPresence.AMBIGUOUS || value == null) return false
                return value.trim().lowercase() in setOf("0", "200", "ok", "success", "succeeded")
            }
            return true
        }

        fun commandAccepted(payload: JsonElement): Boolean {
            for (key in listOf("result_code", "code", "command_status")) {
                val (presence, value) = statusValue(payload, key)
                if (presence == StatusPresence.ABSENT) continue
                if (presence == StatusPresence.AMBIGUOUS || value == null) return false
                return value.trim().lowercase() in setOf(
                    "0", "200", "ok", "success", "succeeded", "accepted", "pending", "running"
                )
            }
            return uniqueString(payload, "command_id")?.isNotBlank() == true
        }
    }
}

private fun defaultGetClient(userAgent: String): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .writeTimeout(20, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .addInterceptor { chain ->
        val req = chain.request().newBuilder()
            .header("User-Agent", userAgent)
            .build()
        chain.proceed(req)
    }
    .build()

private fun defaultNoRetryClient(userAgent: String): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .writeTimeout(20, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .addInterceptor { chain ->
        val req = chain.request().newBuilder()
            .header("User-Agent", userAgent)
            .build()
        chain.proceed(req)
    }
    .build()

private val UPSTREAM_AUTH_FAILURE_CODES = setOf(
    "auth_failed",
    "token_expired",
    "invalid_token",
    "unauthorized"
)

internal fun buildUpstreamAuthFailureMessage(subCode: String?, displayMsg: String?): String {
    val guide = "请在「设置 → 账号短信登录」重新验证"
    return when {
        subCode == "login_kicked" -> "账号登录已失效（可能在其他设备登录被顶号），$guide"
        displayMsg != null -> "账号登录已失效：$displayMsg（$guide）"
        else -> "账号登录已失效或 Token 已过期，$guide"
    }
}

internal fun upstreamAuthFailureException(payload: JsonElement): UpstreamApiException? {
    val obj = payload as? JsonObject
    val rawCode = obj?.get("result_code").asStringOrNull()
        ?: findUniqueString(payload, "result_code")
        ?: return null
    if (rawCode.trim().lowercase() !in UPSTREAM_AUTH_FAILURE_CODES) {
        return null
    }
    val subCode = (obj?.get("err_data") as? JsonObject)
        ?.get("sub_code")
        .asStringOrNull()
        ?.trim()
        ?.lowercase()
    val displayMsg = obj?.get("display_msg")
        .asStringOrNull()
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= 200 }
    return UpstreamApiException(
        httpStatus = 401,
        errorCode = "upstream_auth_failed",
        message = buildUpstreamAuthFailureMessage(subCode, displayMsg)
    )
}

internal fun checkUpstreamAuthFailure(payload: JsonElement) {
    upstreamAuthFailureException(payload)?.let { throw it }
}

private fun findUniqueString(element: JsonElement, key: String): String? {
    val found = mutableListOf<String?>()
    fun walk(node: JsonElement) {
        when (node) {
            is JsonObject -> {
                for ((name, child) in node) {
                    if (name == key) {
                        found.add(child.asStringOrNull())
                    }
                    walk(child)
                }
            }
            is JsonArray -> node.forEach { walk(it) }
            else -> {}
        }
    }
    walk(element)
    return if (found.size == 1) found[0] else null
}

private fun executeJsonObject(
    client: OkHttpClient,
    request: Request,
    requestLabel: String,
    endpointLabel: String
): JsonObject {
    val response = try {
        client.newCall(request).execute()
    } catch (e: IOException) {
        throw UpstreamApiException(502, "upstream_error", "$requestLabel failed: ${e.message}")
    }
    response.use { resp ->
        val body = resp.body?.string().orEmpty()
        val parsedObj = runCatching { LocalBackendJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        if (!resp.isSuccessful) {
            if (parsedObj != null) {
                checkUpstreamAuthFailure(parsedObj)
            }
            if (resp.code == 401) {
                throw UpstreamApiException(
                    401,
                    "upstream_auth_failed",
                    buildUpstreamAuthFailureMessage(subCode = null, displayMsg = null)
                )
            }
            throw UpstreamApiException(502, "upstream_error", "$endpointLabel returned HTTP ${resp.code}")
        }
        val payload = parsedObj
            ?: throw UpstreamApiException(502, "upstream_error", "$endpointLabel returned invalid JSON")
        checkUpstreamAuthFailure(payload)
        return payload
    }
}

private fun executeJsonGet(
    client: OkHttpClient,
    url: HttpUrl,
    bearerToken: String,
    extraHeaders: List<Pair<String, String>> = emptyList()
): JsonObject {
    val builder = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $bearerToken")
        .header("Accept", "application/json,text/json,text/plain")
        .header("Accept-Language", "zh-CN,zh-Hans;q=0.9")
        .get()
    for ((name, value) in extraHeaders) {
        builder.header(name, value)
    }
    return executeJsonObject(
        client = client,
        request = builder.build(),
        requestLabel = "upstream request",
        endpointLabel = "upstream endpoint"
    )
}

private fun executeEnvelopeRequest(client: OkHttpClient, request: Request): JsonObject =
    executeJsonObject(
        client = client,
        request = request,
        requestLabel = "upstream station request",
        endpointLabel = "upstream station endpoint"
    )

private fun decodeEncryptedEnvelopeData(envelope: JsonObject, brand: BrandProfile): JsonObject {
    val encryptType = envelope["encrypt_type"].asLongOrNull()?.toInt()
    val dataElem = envelope["data"]
        ?: throw UpstreamApiException(502, "upstream_error", "station response envelope missing data")
    return when {
        encryptType == 0 || (encryptType == null && dataElem is JsonObject) -> {
            dataElem as? JsonObject
                ?: throw UpstreamApiException(502, "upstream_error", "expected JSON object station payload")
        }
        encryptType == null || encryptType == 1 -> {
            val encoded = dataElem.asStringOrNull()
                ?: throw UpstreamApiException(502, "upstream_error", "expected encrypted station payload string")
            val plaintext = runCatching {
                NioCrypto.decryptResponseAes128Cbc(
                    ciphertextBase64 = encoded,
                    key = brand.responseAesKeyBytes(),
                    iv = brand.responseAesIvBytes()
                )
            }.getOrElse {
                throw UpstreamApiException(502, "upstream_error", "station response cannot be decrypted")
            }
            runCatching {
                LocalBackendJson.parseToJsonElement(plaintext.toString(Charsets.UTF_8)).jsonObject
            }.getOrElse {
                throw UpstreamApiException(502, "upstream_error", "decrypted station payload is invalid")
            }
        }
        else -> throw UpstreamApiException(502, "upstream_error", "unsupported encrypt_type $encryptType")
    }
}

private fun validCoordinate(latitude: Double, longitude: Double): Boolean =
    latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0

private fun validGps(latitude: Double, longitude: Double): Boolean =
    validCoordinate(latitude, longitude) && !(abs(latitude) < 0.01 && abs(longitude) < 0.01)

private fun timestampToIsoUtc(rawTimestamp: Long): String? {
    val millis = if (abs(rawTimestamp) < 10_000_000_000L) {
        rawTimestamp * 1_000L
    } else {
        rawTimestamp
    }
    return runCatching { Instant.ofEpochMilli(millis).toString() }.getOrNull()
}

private fun haversineKm(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Double {
    val latDelta = Math.toRadians(toLat - fromLat)
    val lonDelta = Math.toRadians(toLon - fromLon)
    val fromRad = Math.toRadians(fromLat)
    val toRad = Math.toRadians(toLat)
    val a = sin(latDelta / 2.0).pow(2) + cos(fromRad) * cos(toRad) * sin(lonDelta / 2.0).pow(2)
    return 2.0 * 6371.0088 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
}

private fun JsonElement?.asStringOrNull(): String? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.contentOrNull
}

private fun JsonElement?.asDoubleOrNull(): Double? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.doubleOrNull ?: p.contentOrNull?.trim()?.toDoubleOrNull()
}

private fun JsonElement?.asLongOrNull(): Long? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    p.longOrNull?.let { return it }
    p.doubleOrNull?.let { if (it.isFinite()) return it.toLong() }
    return p.contentOrNull?.trim()?.toLongOrNull()
}

private fun JsonElement?.asBooleanOrNull(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.booleanOrNull
}

private fun JsonElement?.asBooleanFlexibleOrNull(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    p.booleanOrNull?.let { return it }
    p.longOrNull?.let { return it != 0L }
    return when (p.contentOrNull?.trim()?.lowercase()) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> null
    }
}
