package com.shuto.happyvalley.niolocalbackend.server

import com.shuto.happyvalley.niolocalbackend.config.Brand
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.model.ActionInput
import com.shuto.happyvalley.niolocalbackend.model.ActiveServiceOrderPage
import com.shuto.happyvalley.niolocalbackend.model.AvailableCouponsPage
import com.shuto.happyvalley.niolocalbackend.model.EnergyStats
import com.shuto.happyvalley.niolocalbackend.model.ErrorBody
import com.shuto.happyvalley.niolocalbackend.model.HealthResponse
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import com.shuto.happyvalley.niolocalbackend.model.NearbyStationsRequest
import com.shuto.happyvalley.niolocalbackend.model.NioLoginInput
import com.shuto.happyvalley.niolocalbackend.model.NioSmsInput
import com.shuto.happyvalley.niolocalbackend.model.PollOutcome
import com.shuto.happyvalley.niolocalbackend.model.PollRunSummary
import com.shuto.happyvalley.niolocalbackend.model.SendRouteSwitchOutcome
import com.shuto.happyvalley.niolocalbackend.model.ServiceStatus
import com.shuto.happyvalley.niolocalbackend.model.StraightLineEnergyEstimate
import com.shuto.happyvalley.niolocalbackend.model.StraightLineEnergyRequest
import com.shuto.happyvalley.niolocalbackend.model.SwapEventPage
import com.shuto.happyvalley.niolocalbackend.model.SwapStationPage
import com.shuto.happyvalley.niolocalbackend.model.SwapStationSearchItem
import com.shuto.happyvalley.niolocalbackend.model.SwapStationSearchResult
import com.shuto.happyvalley.niolocalbackend.model.VehicleChargingSamplePage
import com.shuto.happyvalley.niolocalbackend.model.VehicleChargingSessionPage
import com.shuto.happyvalley.niolocalbackend.model.VehicleSnapshotPage
import com.shuto.happyvalley.niolocalbackend.upstream.NioLoginClient
import com.shuto.happyvalley.niolocalbackend.upstream.NioStationClient
import com.shuto.happyvalley.niolocalbackend.upstream.NioVehicleClient
import com.shuto.happyvalley.niolocalbackend.upstream.UpstreamApiException
import com.shuto.happyvalley.niolocalbackend.upstream.UpstreamClientBundle
import com.shuto.happyvalley.niolocalbackend.upstream.VehicleControlClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import java.security.MessageDigest
import java.time.Instant

class LocalServerRuntime(
    val config: LocalBackendConfig,
    val tokenProvider: () -> String,
    val vehicleClient: NioVehicleClient,
    val stationClient: NioStationClient,
    val loginClient: NioLoginClient,
    val controlClient: VehicleControlClient?,
    val stateStore: LocalStateStore = LocalStateStore(),
    val sseHub: SseEventHub = SseEventHub(),
    val logHub: RequestLogHub = RequestLogHub()
) {
    constructor(
        config: LocalBackendConfig,
        bundle: UpstreamClientBundle,
        tokenProvider: () -> String,
        stateStore: LocalStateStore = LocalStateStore(),
        sseHub: SseEventHub = SseEventHub(),
        logHub: RequestLogHub = RequestLogHub()
    ) : this(
        config = config,
        tokenProvider = tokenProvider,
        vehicleClient = bundle.vehicleClient,
        stationClient = bundle.stationClient,
        loginClient = bundle.loginClient,
        controlClient = bundle.controlClient,
        stateStore = stateStore,
        sseHub = sseHub,
        logHub = logHub
    )

    private val pollMutex = Mutex()

    val isPollInProgress: Boolean
        get() = pollMutex.isLocked

    fun isLiveVehicleConfigured(): Boolean {
        val token = LocalBackendConfig.normalizeBearerToken(tokenProvider())
        val saltOk = config.resolvedBrand == Brand.NIO || config.signingSalt.trim().isNotEmpty()
        return token.isNotEmpty() &&
            config.vehicleId.trim().isNotEmpty() &&
            config.deviceId.trim().isNotEmpty() &&
            config.effectiveAppId.isNotEmpty() &&
            saltOk
    }

    fun requireVehicleConfigured() {
        if (!isLiveVehicleConfigured()) {
            throw UpstreamApiException(
                503,
                "vehicle_not_configured",
                "NIO vehicle credentials are not configured"
            )
        }
    }

    suspend fun triggerManualPoll(): PollOutcome = pollMutex.withLock {
        requireVehicleConfigured()
        val startedAt = Instant.now().toString()
        try {
            val statusRaw = vehicleClient.fetchStatusRaw()
            val snapshot = NioVehicleClient.extractSnapshot(statusRaw)
            val vehicleChanged = stateStore.recordVehicleStatus(statusRaw, snapshot)
            if (vehicleChanged) {
                sseHub.publish("vehicle_changed", "manual_poll")
            }

            val vehicleId = config.vehicleId.trim()
            if (stateStore.getVehicleProfile(vehicleId) == null) {
                runCatching {
                    val meta = stateStore.getCachedVehicleImageMeta(vehicleId)
                    val (profile, img) = vehicleClient.fetchProfile(meta.imageUrl, meta.hasImageBytes)
                    stateStore.saveVehicleProfile(profile, img)
                }
            }

            var batteryCount: Int? = null
            val pos = snapshot ?: stateStore.latestVehicleSnapshot()
            if (pos != null) {
                val nearby = runCatching {
                    stationClient.fetchNearbyStations(pos.latitude, pos.longitude)
                }.getOrNull()
                if (nearby != null) {
                    stateStore.upsertNearbyStations(nearby.stations)
                    val nearest = nearby.stations.firstOrNull {
                        NioStationClient.isValidStationId(it.stationId)
                    }
                    if (nearest != null) {
                        val bundle = runCatching {
                            stationClient.fetchStationLive(
                                stationId = nearest.stationId,
                                knownStationName = nearest.name,
                                straightLineDistanceKm = nearest.straightLineDistanceKm
                            )
                        }.getOrNull()
                        if (bundle != null) {
                            stateStore.upsertLiveStation(bundle)
                            sseHub.publish("station_changed", "manual_poll")
                            batteryCount = bundle.response.available75Count
                        }
                    }
                }
            } else {
                val recent = stateStore.mostRecentStation()
                if (recent != null) {
                    val bundle = runCatching {
                        stationClient.fetchStationLive(recent.stationId, recent.stationName, null)
                    }.getOrNull()
                    if (bundle != null) {
                        stateStore.upsertLiveStation(bundle)
                        sseHub.publish("station_changed", "manual_poll")
                        batteryCount = bundle.response.available75Count
                    }
                }
            }

            val finishedAt = Instant.now().toString()
            val snapshotId = snapshot?.sampledAt
            stateStore.recordLastPoll(
                PollRunSummary(
                    startedAt = startedAt,
                    finishedAt = finishedAt,
                    outcome = "ok",
                    message = "poll completed",
                    snapshotId = snapshotId
                )
            )
            PollOutcome(
                outcome = "ok",
                message = "轮询完成",
                snapshotId = snapshotId,
                batteryCount = batteryCount,
                candidateEventId = null
            )
        } catch (e: Throwable) {
            val finishedAt = Instant.now().toString()
            stateStore.recordLastPoll(
                PollRunSummary(
                    startedAt = startedAt,
                    finishedAt = finishedAt,
                    outcome = "error",
                    message = e.message ?: "poll failed",
                    snapshotId = null
                )
            )
            throw e
        }
    }
}

private val StartNanoKey = AttributeKey<Long>("local_server_start_nano")
private val LoggedKey = AttributeKey<Boolean>("local_server_logged")
private val LogSummaryKey = AttributeKey<String>("local_server_log_summary")

fun Application.configureLocalHttpServer(runtime: LocalServerRuntime) {
    val requestLoggerPlugin = createApplicationPlugin("LocalRequestLogger") {
        onCall { call ->
            call.attributes.put(StartNanoKey, System.nanoTime())
        }
        onCallRespond { call, body ->
            if (call.attributes.contains(LoggedKey)) return@onCallRespond
            call.attributes.put(LoggedKey, true)
            val startNano = call.attributes.getOrNull(StartNanoKey)
            val durationMs = startNano?.let { ((System.nanoTime() - it) / 1_000_000L).coerceAtLeast(0L) }
            val statusCode = (body as? OutgoingContent)?.status?.value
                ?: call.response.status()?.value
                ?: 200
            val level = when {
                statusCode >= 500 -> "ERROR"
                statusCode >= 400 -> "WARN"
                else -> "INFO"
            }
            val summary = call.attributes.getOrNull(LogSummaryKey)
                ?: if (statusCode < 400) "ok" else "http_$statusCode"
            runtime.logHub.append(
                level = level,
                method = call.request.httpMethod.value,
                path = call.request.path(),
                statusCode = statusCode,
                durationMs = durationMs,
                summary = summary
            )
        }
    }

    val apiKeyAuthPlugin = createRouteScopedPlugin("ApiKeyAuth") {
        onCall { call ->
            authorizeApiKey(call, runtime.config.apiKey.trim())
        }
    }

    install(requestLoggerPlugin)

    install(ContentNegotiation) {
        json(LocalBackendJson)
    }

    install(StatusPages) {
        exception<UpstreamApiException> { call, cause ->
            val status = runCatching { HttpStatusCode.fromValue(cause.httpStatus) }
                .getOrElse { HttpStatusCode.BadGateway }
            call.attributes.put(LogSummaryKey, cause.errorCode)
            call.respond(
                status,
                ErrorBody(
                    error = cause.errorCode,
                    message = cause.message
                )
            )
        }
        exception<BadRequestException> { call, _ ->
            call.attributes.put(LogSummaryKey, "invalid_request")
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorBody(error = "invalid_request", message = "invalid JSON body")
            )
        }
        exception<CannotTransformContentToTypeException> { call, _ ->
            call.attributes.put(LogSummaryKey, "invalid_request")
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorBody(error = "invalid_request", message = "invalid request content type or body")
            )
        }
        exception<SerializationException> { call, _ ->
            call.attributes.put(LogSummaryKey, "invalid_request")
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorBody(error = "invalid_request", message = "invalid JSON body")
            )
        }
        exception<Throwable> { call, cause ->
            call.attributes.put(LogSummaryKey, "internal_error")
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorBody(
                    error = "internal_error",
                    message = cause.message ?: "internal server error"
                )
            )
        }
    }

    routing {
        get("/healthz") {
            call.respond(HttpStatusCode.OK, HealthResponse(status = "ok"))
        }

        route("/api/v1") {
            install(apiKeyAuthPlugin)

            get("/status") {
                val vehicleReady = runtime.isLiveVehicleConfigured()
                val stationCount = runtime.stateStore.stationCount()
                call.respond(
                    HttpStatusCode.OK,
                    ServiceStatus(
                        vehicleConfigured = vehicleReady,
                        stationConfigured = stationCount > 0 || vehicleReady,
                        stationTemplateConfigured = vehicleReady,
                        serviceOrderConfigured = false,
                        pollIntervalSeconds = 0,
                        serviceOrderPollIntervalSeconds = 0,
                        pollInProgress = runtime.isPollInProgress,
                        snapshotCount = runtime.stateStore.snapshotCount(),
                        confirmedCount = 0,
                        candidateCount = 0,
                        observedServiceOrderCount = 0,
                        lastPoll = runtime.stateStore.lastPoll()
                    )
                )
            }

            post("/poll") {
                val outcome = runtime.triggerManualPoll()
                call.attributes.put(LogSummaryKey, "poll:${outcome.outcome}")
                call.respond(HttpStatusCode.OK, outcome)
            }

            get("/events") {
                val lastEventId = call.request.headers["Last-Event-ID"]
                val subscription = runtime.sseHub.subscribe(lastEventId)
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.response.header("X-Accel-Buffering", "no")
                call.attributes.put(
                    LogSummaryKey,
                    if (lastEventId == null) "sse_connect" else "sse_reconnect"
                )
                call.respondBytesWriter(
                    contentType = ContentType.Text.EventStream,
                    status = HttpStatusCode.OK
                ) {
                    subscription.streamTo(this)
                }
            }

            post("/auth/sms") {
                val input = call.receive<NioSmsInput>()
                val challenge = runtime.loginClient.sendSms(input.mobile)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.attributes.put(LogSummaryKey, "sms_challenge_sent")
                call.respond(HttpStatusCode.OK, challenge)
            }

            post("/auth/login") {
                val input = call.receive<NioLoginInput>()
                val result = runtime.loginClient.login(input.challengeId, input.verificationCode)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.attributes.put(LogSummaryKey, "login_succeeded")
                call.respond(HttpStatusCode.OK, result)
            }

            get("/vehicle/profile") {
                runtime.requireVehicleConfigured()
                val vehicleId = runtime.config.vehicleId.trim()
                val cached = runtime.stateStore.getVehicleProfile(vehicleId)
                if (cached != null) {
                    call.attributes.put(LogSummaryKey, "profile_cached")
                    call.respond(HttpStatusCode.OK, cached)
                    return@get
                }
                val meta = runtime.stateStore.getCachedVehicleImageMeta(vehicleId)
                val (fetched, downloadedImage) = runtime.vehicleClient.fetchProfile(
                    cachedImageUrl = meta.imageUrl,
                    hasCachedImageBytes = meta.hasImageBytes
                )
                val saved = runtime.stateStore.saveVehicleProfile(fetched, downloadedImage)
                call.attributes.put(LogSummaryKey, "profile_fetched")
                call.respond(HttpStatusCode.OK, saved)
            }

            get("/vehicle/status") {
                val raw = runtime.vehicleClient.fetchStatusRaw()
                val snapshot = NioVehicleClient.extractSnapshot(raw)
                val changed = runtime.stateStore.recordVehicleStatus(raw, snapshot)
                if (changed) {
                    runtime.sseHub.publish("vehicle_changed", "vehicle_status_changed")
                }
                call.attributes.put(LogSummaryKey, if (changed) "status_changed" else "status_unchanged")
                call.respond(HttpStatusCode.OK, raw)
            }

            get("/vehicle/widget-info") {
                val raw = runtime.vehicleClient.fetchWidgetInfoRaw()
                call.respond(HttpStatusCode.OK, raw)
            }

            get("/vehicle/image") {
                runtime.requireVehicleConfigured()
                val image = runtime.stateStore.getVehicleImage(runtime.config.vehicleId.trim())
                    ?: throw UpstreamApiException(404, "vehicle_image_not_found", "no cached vehicle image")
                val etag = image.sha256.takeIf { it.isNotBlank() }?.let { "\"$it\"" }
                if (etag != null && call.request.headers[HttpHeaders.IfNoneMatch] == etag) {
                    call.response.header(HttpHeaders.ETag, etag)
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
                if (etag != null) {
                    call.response.header(HttpHeaders.ETag, etag)
                }
                val contentType = runCatching { ContentType.parse(image.contentType) }
                    .getOrElse { ContentType.Image.PNG }
                call.respondBytes(
                    bytes = image.bytes,
                    contentType = contentType,
                    status = HttpStatusCode.OK
                )
            }

            get("/vehicle/history") {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 200)
                    .coerceIn(1, 2000)
                val items = runtime.stateStore.listVehicleSnapshots(limit)
                call.respond(HttpStatusCode.OK, VehicleSnapshotPage(items = items, limit = limit))
            }

            get("/vehicle/trips") {
                val count = (call.request.queryParameters["count"]?.toIntOrNull() ?: 20)
                    .coerceIn(1, 50)
                val queryTime = call.request.queryParameters["query_time"]?.toLongOrNull()
                val (page, tracks) = runtime.vehicleClient.fetchTrips(count = count, queryTime = queryTime)
                runtime.stateStore.recordTripsAndTracks(page.items, tracks)
                call.respond(HttpStatusCode.OK, page)
            }

            get("/vehicle/trips/{journeyId}/track") {
                runtime.requireVehicleConfigured()
                val journeyId = call.parameters["journeyId"].orEmpty()
                if (!NioVehicleClient.isValidJourneyId(journeyId)) {
                    throw UpstreamApiException(
                        400,
                        "invalid_journey_id",
                        "journey_id may only contain ASCII letters, digits, hyphens and underscores"
                    )
                }
                val track = runtime.stateStore.getTripTrack(journeyId)
                    ?: runtime.vehicleClient.fetchTripTrack(journeyId).also {
                        runtime.stateStore.recordTripTrack(it)
                    }
                call.respond(HttpStatusCode.OK, track)
            }

            post("/vehicle/action") {
                val control = runtime.controlClient
                    ?: throw UpstreamApiException(
                        503,
                        "vehicle_control_disabled",
                        "vehicle control is not configured"
                    )
                val providedControlKey = call.request.headers["X-Vehicle-Control-Key"]
                val expectedControlKey = runtime.config.controlApiKey.trim()
                if (expectedControlKey.isEmpty() ||
                    providedControlKey == null ||
                    !constantTimeEquals(expectedControlKey, providedControlKey)
                ) {
                    throw UpstreamApiException(
                        401,
                        "unauthorized",
                        "valid X-Vehicle-Control-Key header is required"
                    )
                }
                val input = call.receive<ActionInput>()
                val outcome = control.execute(input)
                runtime.sseHub.publish("vehicle_changed", "vehicle_action_${input.action}")
                call.attributes.put(LogSummaryKey, "action:${outcome.action}:${outcome.status}")
                call.respond(HttpStatusCode.OK, outcome)
            }

            get("/stations") {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 100)
                    .coerceIn(1, 200)
                val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
                    .coerceAtLeast(0)
                val query = call.request.queryParameters["q"]
                val items = runtime.stateStore.listStations(limit, offset, query)
                call.respond(
                    HttpStatusCode.OK,
                    SwapStationPage(items = items, limit = limit, offset = offset)
                )
            }

            get("/stations/nearest") {
                runtime.requireVehicleConfigured()
                val statusRaw = runtime.vehicleClient.fetchStatusRaw()
                val snapshot = NioVehicleClient.extractSnapshot(statusRaw)
                val vehicleChanged = runtime.stateStore.recordVehicleStatus(statusRaw, snapshot)
                if (vehicleChanged) {
                    runtime.sseHub.publish("vehicle_changed", "vehicle_status_changed")
                }

                val pos = snapshot ?: runtime.stateStore.latestVehicleSnapshot()
                val bundle = if (pos != null) {
                    val nearby = runCatching {
                        runtime.stationClient.fetchNearbyStations(pos.latitude, pos.longitude)
                    }.getOrNull()
                    if (nearby != null) {
                        runtime.stateStore.upsertNearbyStations(nearby.stations)
                        val closest = nearby.stations
                            .filter { NioStationClient.isValidStationId(it.stationId) }
                            .minByOrNull { it.straightLineDistanceKm }
                        if (closest != null) {
                            runtime.stationClient.fetchStationLive(
                                stationId = closest.stationId,
                                knownStationName = closest.name,
                                straightLineDistanceKm = closest.straightLineDistanceKm
                            )
                        } else {
                            val cached = runtime.stateStore.nearestCachedStation(pos.latitude, pos.longitude)
                                ?: throw UpstreamApiException(
                                    503,
                                    "no_nearby_station",
                                    "no nearby swap station was found"
                                )
                            runtime.stationClient.fetchStationLive(
                                stationId = cached.first.stationId,
                                knownStationName = cached.first.stationName,
                                straightLineDistanceKm = cached.second
                            )
                        }
                    } else {
                        val cached = runtime.stateStore.nearestCachedStation(pos.latitude, pos.longitude)
                            ?: throw UpstreamApiException(
                                503,
                                "no_nearby_station",
                                "no nearby swap station was found"
                            )
                        runtime.stationClient.fetchStationLive(
                            stationId = cached.first.stationId,
                            knownStationName = cached.first.stationName,
                            straightLineDistanceKm = cached.second
                        )
                    }
                } else {
                    val fallbackStation = runtime.stateStore.mostRecentStation()
                        ?: throw UpstreamApiException(
                            503,
                            "vehicle_position_unavailable",
                            "vehicle status did not contain a valid position sample"
                        )
                    runtime.stationClient.fetchStationLive(
                        stationId = fallbackStation.stationId,
                        knownStationName = fallbackStation.stationName,
                        straightLineDistanceKm = null
                    )
                }

                runtime.stateStore.upsertLiveStation(bundle)
                runtime.sseHub.publish("station_changed", "nearest_station_updated")
                call.attributes.put(LogSummaryKey, "nearest:${bundle.response.stationId}")
                call.respond(HttpStatusCode.OK, bundle.response)
            }

            post("/stations/nearby") {
                val input = call.receive<NearbyStationsRequest>()
                val result = runtime.stationClient.fetchNearbyStations(input.latitude, input.longitude)
                runtime.stateStore.upsertNearbyStations(result.stations)
                call.attributes.put(LogSummaryKey, "nearby:${result.stations.size}")
                call.respond(HttpStatusCode.OK, result)
            }

            get("/stations/search") {
                val rawName = call.request.queryParameters["name"]?.trim().orEmpty()
                if (rawName.isEmpty() || rawName.length > 100 || rawName.any { it.isISOControl() }) {
                    throw UpstreamApiException(400, "invalid_request", "station search name is invalid")
                }
                if (runtime.isLiveVehicleConfigured()) {
                    val result = runtime.stationClient.searchStations(rawName)
                    runtime.stateStore.upsertSearchedStations(result.stations)
                    call.attributes.put(LogSummaryKey, "search:${result.stations.size}")
                    call.respond(HttpStatusCode.OK, result)
                } else {
                    val local = runtime.stateStore.listStations(50, 0, rawName)
                    if (local.isEmpty()) {
                        runtime.requireVehicleConfigured()
                    }
                    val result = SwapStationSearchResult(
                        query = rawName,
                        source = "local",
                        requestId = null,
                        stations = local.map { st ->
                            SwapStationSearchItem(
                                stationId = st.stationId,
                                name = st.stationName,
                                address = st.stationAddress,
                                iconUrl = null,
                                latitude = st.latitude,
                                longitude = st.longitude
                            )
                        }
                    )
                    call.attributes.put(LogSummaryKey, "search_local:${result.stations.size}")
                    call.respond(HttpStatusCode.OK, result)
                }
            }

            get("/stations/{id}") {
                val id = call.parameters["id"].orEmpty()
                val station = runtime.stateStore.getStation(id)
                    ?: throw UpstreamApiException(404, "station_not_found", "swap station was not found")
                call.respond(HttpStatusCode.OK, station)
            }

            get("/stations/{id}/live") {
                val id = call.parameters["id"].orEmpty()
                val known = runtime.stateStore.getStation(id)
                val latestSnap = runtime.stateStore.latestVehicleSnapshot()
                val knownDistKm = if (latestSnap != null && known?.latitude != null && known.longitude != null) {
                    LocalStateStore.roundToDecimals(
                        LocalStateStore.haversineKm(
                            latestSnap.latitude,
                            latestSnap.longitude,
                            known.latitude,
                            known.longitude
                        ),
                        1
                    )
                } else {
                    null
                }
                val bundle = runtime.stationClient.fetchStationLive(
                    stationId = id,
                    knownStationName = known?.stationName,
                    straightLineDistanceKm = knownDistKm
                )
                val resolvedDistKm = knownDistKm ?: if (
                    latestSnap != null && bundle.latitude != null && bundle.longitude != null
                ) {
                    LocalStateStore.roundToDecimals(
                        LocalStateStore.haversineKm(
                            latestSnap.latitude,
                            latestSnap.longitude,
                            bundle.latitude,
                            bundle.longitude
                        ),
                        1
                    )
                } else {
                    null
                }
                val finalResponse = if (resolvedDistKm != null && bundle.response.straightLineDistanceKm == null) {
                    bundle.response.copy(straightLineDistanceKm = resolvedDistKm)
                } else {
                    bundle.response
                }
                runtime.stateStore.upsertLiveStation(bundle.copy(response = finalResponse))
                runtime.sseHub.publish("station_changed", "station_live_updated")
                call.attributes.put(LogSummaryKey, "station_live:$id")
                call.respond(HttpStatusCode.OK, finalResponse)
            }

            post("/stations/{id}/straight-line-energy") {
                val stationId = call.parameters["id"].orEmpty()
                val input = call.receive<StraightLineEnergyRequest>()
                if (!NioStationClient.isValidStationId(stationId) ||
                    !LocalStateStore.isValidCoordinate(input.latitude, input.longitude)
                ) {
                    throw UpstreamApiException(
                        400,
                        "invalid_request",
                        "valid station id, latitude and longitude are required"
                    )
                }
                val suppliedCoords: Pair<Double, Double>? = when {
                    input.stationLatitude == null && input.stationLongitude == null -> null
                    input.stationLatitude != null &&
                        input.stationLongitude != null &&
                        LocalStateStore.isValidCoordinate(input.stationLatitude, input.stationLongitude) ->
                        input.stationLatitude to input.stationLongitude
                    else -> throw UpstreamApiException(
                        400,
                        "invalid_request",
                        "station_latitude and station_longitude must be supplied together as valid coordinates"
                    )
                }

                val known = runtime.stateStore.getStation(stationId)
                val (stationLat, stationLon) = when {
                    known?.latitude != null &&
                        known.longitude != null &&
                        LocalStateStore.isValidCoordinate(known.latitude, known.longitude) ->
                        known.latitude to known.longitude
                    suppliedCoords != null -> suppliedCoords
                    known != null -> throw UpstreamApiException(
                        422,
                        "station_coordinates_unavailable",
                        "station coordinates are not in the known directory; provide coordinates from a nearby result"
                    )
                    else -> throw UpstreamApiException(
                        404,
                        "station_not_found",
                        "station coordinates are not in the known directory; provide coordinates from a nearby result"
                    )
                }

                val distanceKm = LocalStateStore.roundToDecimals(
                    LocalStateStore.haversineKm(input.latitude, input.longitude, stationLat, stationLon),
                    1
                )
                val energyCache = runtime.stateStore.computeTripEnergyCache()
                val estimatedKwh = energyCache.summary?.consumptionKwhPer100km?.let { rate ->
                    LocalStateStore.roundToDecimals(distanceKm * rate / 100.0, 2)
                }
                call.respond(
                    HttpStatusCode.OK,
                    StraightLineEnergyEstimate(
                        stationId = stationId,
                        straightLineDistanceKm = distanceKm,
                        roadDistanceKm = null,
                        roadTravelTimeMinutes = null,
                        estimatedEnergyKwh = estimatedKwh,
                        distanceKind = "geodesic_straight_line",
                        energyCache = energyCache
                    )
                )
            }

            // Empty / clean fallback endpoints so main app tabs never show crashes
            get("/orders/active") {
                call.respond(HttpStatusCode.OK, ActiveServiceOrderPage(items = emptyList()))
            }

            get("/swaps") {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 100)
                    .coerceIn(1, 200)
                val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
                    .coerceAtLeast(0)
                call.respond(
                    HttpStatusCode.OK,
                    SwapEventPage(items = emptyList(), limit = limit, offset = offset)
                )
            }

            get("/swaps/{id}") {
                throw UpstreamApiException(404, "not_found", "swap event was not found")
            }

            get("/energy/stats") {
                val from = call.request.queryParameters["from"].orEmpty()
                val to = call.request.queryParameters["to"].orEmpty()
                call.respond(
                    HttpStatusCode.OK,
                    EnergyStats(
                        from = from,
                        to = to,
                        currentMonthTimezone = "Asia/Shanghai"
                    )
                )
            }

            get("/coupons/available") {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50)
                    .coerceIn(1, 100)
                val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
                    .coerceAtLeast(0)
                call.respond(
                    HttpStatusCode.OK,
                    AvailableCouponsPage(
                        amount = 0,
                        limit = limit,
                        offset = offset,
                        hasMore = false
                    )
                )
            }

            get("/vehicle/charging/current") {
                call.respond(HttpStatusCode.OK, VehicleChargingSamplePage())
            }

            get("/vehicle/charging/sessions") {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50)
                    .coerceIn(1, 100)
                call.respond(
                    HttpStatusCode.OK,
                    VehicleChargingSessionPage(items = emptyList(), limit = limit)
                )
            }

            get("/vehicle/charging/sessions/{id}") {
                throw UpstreamApiException(
                    404,
                    "charging_session_not_found",
                    "charging session was not found"
                )
            }

            get("/vehicle/route/switch") {
                call.respond(HttpStatusCode.OK, SendRouteSwitchOutcome(enabled = false))
            }

            post("/vehicle/route/plan") {
                throw notSupportedInLocalBackend()
            }

            post("/vehicle/route/send") {
                throw notSupportedInLocalBackend()
            }

            post("/vehicle/route/send/confirm") {
                throw notSupportedInLocalBackend()
            }

            post("/swap-orders") {
                throw notSupportedInLocalBackend()
            }

            post("/check-in") {
                throw notSupportedInLocalBackend()
            }
        }
    }
}

private fun notSupportedInLocalBackend(): UpstreamApiException = UpstreamApiException(
    httpStatus = 501,
    errorCode = "not_supported_in_local_backend",
    message = "本地独立后端模式暂不支持此操作"
)

private fun authorizeApiKey(call: ApplicationCall, expectedApiKey: String) {
    val provided = call.request.headers["X-API-Key"]
        ?: call.request.headers["Authorization"]?.let { auth ->
            if (auth.startsWith("Bearer ", ignoreCase = true)) {
                auth.substring(7)
            } else {
                null
            }
        }
    if (expectedApiKey.isEmpty() ||
        provided == null ||
        !constantTimeEquals(expectedApiKey, provided)
    ) {
        throw UpstreamApiException(
            httpStatus = 401,
            errorCode = "unauthorized",
            message = "provide the configured API key as Bearer token or X-API-Key"
        )
    }
}

internal fun constantTimeEquals(expected: String, actual: String): Boolean =
    MessageDigest.isEqual(
        expected.toByteArray(Charsets.UTF_8),
        actual.toByteArray(Charsets.UTF_8)
    )
