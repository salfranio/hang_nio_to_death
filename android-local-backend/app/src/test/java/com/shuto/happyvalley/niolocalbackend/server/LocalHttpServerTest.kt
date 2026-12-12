package com.shuto.happyvalley.niolocalbackend.server

import com.shuto.happyvalley.niolocalbackend.config.BrandProfile
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.model.ActionOutcome
import com.shuto.happyvalley.niolocalbackend.model.ActiveServiceOrderPage
import com.shuto.happyvalley.niolocalbackend.model.AvailableCouponsPage
import com.shuto.happyvalley.niolocalbackend.model.EnergyStats
import com.shuto.happyvalley.niolocalbackend.model.ErrorBody
import com.shuto.happyvalley.niolocalbackend.model.HealthResponse
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import com.shuto.happyvalley.niolocalbackend.model.NearbyStationResult
import com.shuto.happyvalley.niolocalbackend.model.NioLoginResult
import com.shuto.happyvalley.niolocalbackend.model.NioSmsChallenge
import com.shuto.happyvalley.niolocalbackend.model.PollOutcome
import com.shuto.happyvalley.niolocalbackend.model.SendRouteSwitchOutcome
import com.shuto.happyvalley.niolocalbackend.model.ServiceStatus
import com.shuto.happyvalley.niolocalbackend.model.SseEventPayload
import com.shuto.happyvalley.niolocalbackend.model.StationLiveResponse
import com.shuto.happyvalley.niolocalbackend.model.StraightLineEnergyEstimate
import com.shuto.happyvalley.niolocalbackend.model.SwapEventPage
import com.shuto.happyvalley.niolocalbackend.model.SwapStation
import com.shuto.happyvalley.niolocalbackend.model.SwapStationPage
import com.shuto.happyvalley.niolocalbackend.model.SwapStationSearchResult
import com.shuto.happyvalley.niolocalbackend.model.VehicleChargingSamplePage
import com.shuto.happyvalley.niolocalbackend.model.VehicleChargingSessionPage
import com.shuto.happyvalley.niolocalbackend.model.VehicleProfile
import com.shuto.happyvalley.niolocalbackend.model.VehicleSnapshotPage
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripPage
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripTrack
import com.shuto.happyvalley.niolocalbackend.upstream.NioLoginClient
import com.shuto.happyvalley.niolocalbackend.upstream.NioStationClient
import com.shuto.happyvalley.niolocalbackend.upstream.NioVehicleClient
import com.shuto.happyvalley.niolocalbackend.upstream.VehicleControlClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LocalHttpServerTest {

    private fun testConfig(
        brand: String = "onvo",
        bearerToken: String = "test-upstream-bearer-token",
        controlApiKey: String = ""
    ): LocalBackendConfig = LocalBackendConfig(
        brand = brand,
        listenPort = 8080,
        apiKey = "a".repeat(64),
        controlApiKey = controlApiKey,
        bearerToken = bearerToken,
        vehicleId = "veh-1",
        deviceId = "0123456789abcdef0123456789abcdef",
        appId = if (brand == "nio") "10002" else "101549",
        appVersion = if (brand == "nio") "6.9.0" else "2.10.0",
        region = "cn",
        language = "zh-CN",
        modelType = if (brand == "nio") "ET5T" else "L90",
        signingSalt = "test-signing-salt"
    )

    private fun createRuntime(
        config: LocalBackendConfig,
        mockBaseUrl: String,
        stateDir: File? = null,
        heartbeatIntervalMs: Long = 15_000L,
        withControl: Boolean = false,
        onTokenUpdated: suspend (String) -> Unit = {}
    ): Pair<LocalServerRuntime, AtomicReference<String>> {
        val brandProfile = BrandProfile.forBrand(
            brand = config.resolvedBrand,
            signingSalt = config.signingSalt
        ).copy(
            appOrigin = mockBaseUrl,
            statusOrigin = mockBaseUrl,
            controlOrigin = mockBaseUrl,
            pinEncryptionOriginOverride = mockBaseUrl,
            switchCarsOriginOverride = mockBaseUrl
        )
        val tokenRef = AtomicReference(config.normalizedBearerToken)
        val okHttp = OkHttpClient()
        val vehicleClient = NioVehicleClient(config, brandProfile, { tokenRef.get() }, okHttp)
        val stationClient = NioStationClient(config, brandProfile, { tokenRef.get() }, okHttp, okHttp, okHttp)
        val loginClient = NioLoginClient(config, brandProfile, loginTokenUpdater(tokenRef, onTokenUpdated), okHttp)
        val controlClient = if (withControl) {
            VehicleControlClient(
                config = config,
                brandProfile = brandProfile,
                tokenProvider = { tokenRef.get() },
                vehicleHttpOverride = okHttp,
                appHttpOverride = okHttp,
                pollDelayOverrideMs = 1L
            )
        } else {
            null
        }
        val runtime = LocalServerRuntime(
            config = config,
            tokenProvider = { tokenRef.get() },
            vehicleClient = vehicleClient,
            stationClient = stationClient,
            loginClient = loginClient,
            controlClient = controlClient,
            stateStore = LocalStateStore(stateDir = stateDir),
            sseHub = SseEventHub(heartbeatIntervalMs = heartbeatIntervalMs),
            logHub = RequestLogHub()
        )
        return runtime to tokenRef
    }

    @Test
    fun healthzIsPublicAndApiRoutesEnforceConstantTimeApiKeyAuth() = testApplication {
        val server = MockWebServer()
        server.start()
        try {
            val cfg = testConfig()
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'))
            application { configureLocalHttpServer(runtime) }

            val health = client.get("/healthz")
            assertEquals(HttpStatusCode.OK, health.status)
            assertEquals("ok", LocalBackendJson.decodeFromString<HealthResponse>(health.bodyAsText()).status)

            val missingKey = client.get("/api/v1/status")
            assertEquals(HttpStatusCode.Unauthorized, missingKey.status)
            assertEquals("unauthorized", LocalBackendJson.decodeFromString<ErrorBody>(missingKey.bodyAsText()).error)

            val wrongKey = client.get("/api/v1/status") {
                header(HttpHeaders.Authorization, "Bearer ${"z".repeat(64)}")
            }
            assertEquals(HttpStatusCode.Unauthorized, wrongKey.status)

            val bearerOk = client.get("/api/v1/status") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, bearerOk.status)
            val statusBody = LocalBackendJson.decodeFromString<ServiceStatus>(bearerOk.bodyAsText())
            assertTrue(statusBody.vehicleConfigured)

            val xApiKeyOk = client.get("/api/v1/status") {
                header("X-API-Key", cfg.apiKey)
            }
            assertEquals(HttpStatusCode.OK, xApiKeyOk.status)

            val logs = runtime.logHub.logs.value
            assertTrue(logs.isNotEmpty())
            assertTrue(logs.none { it.summary.contains(cfg.apiKey) })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun requestLogHubRedactsSecretsAndBoundsEntries() {
        val hub = RequestLogHub(maxEntries = 3)
        hub.append("INFO", "GET", "/api/v1/status?token=secret123", 200, 12L, "Bearer my-secret-token")
        hub.append("WARN", "POST", "/api/v1/vehicle/action", 401, 5L, "pin_code=123456 failed")
        hub.append("ERROR", "POST", "/api/v1/test", 500, 3L, "-----BEGIN PRIVATE KEY-----\nABC")
        hub.append("INFO", "GET", "/healthz", 200, 1L, "ok")

        val entries = hub.logs.value
        assertEquals(3, entries.size)
        assertEquals("/api/v1/vehicle/action", entries[0].path)
        assertFalse(entries[0].summary.contains("123456"))
        assertFalse(entries[1].summary.contains("BEGIN PRIVATE KEY"))
        assertEquals("/healthz", entries[2].path)

        hub.clear()
        assertTrue(hub.logs.value.isEmpty())
    }

    @Test
    fun vehicleStatusProfileImageHistoryAndWidgetInfoWorkOnOnvoAndNio() = testApplication {
        val server = MockWebServer()
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        var currentSoc = 82.0
        var currentSampleTimeMs = 1700000000000L
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/api/2/rvs/vehicle/veh-1/status") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "server_time": 1700000100,
                            "data": {
                                "vehicle_id": "veh-1",
                                "position_status": {"latitude": 31.2304, "longitude": 121.4737, "sample_time": $currentSampleTimeMs},
                                "soc_status": {"soc": $currentSoc, "remaining_range": 420.0, "remaining_actual_range": 340.0},
                                "exterior_status": {"mileage": 12345.0, "vehicle_state": 2},
                                "hvac_status": {"temperature": 22.0, "outside_temperature": 18.0}
                            }
                        }"""
                    )
                    p.startsWith("/api/1/poseidon/switch/cars") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "data": [{
                                "vehicle_id": "veh-1",
                                "display_name": "L90 测试车",
                                "model_type": "L90",
                                "color": "云初黄",
                                "image": "${server.url("/car.png")}"
                            }]
                        }"""
                    )
                    p == "/car.png" -> MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(pngBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val cfg = testConfig(brand = "onvo")
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'))
            application { configureLocalHttpServer(runtime) }

            val statusRes = client.get("/api/v1/vehicle/status") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, statusRes.status)
            assertEquals(1L, runtime.sseHub.latestId())

            // Identical data should not emit duplicate vehicle_changed event
            val statusRes2 = client.get("/api/v1/vehicle/status") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, statusRes2.status)
            assertEquals(1L, runtime.sseHub.latestId())

            // Changed SOC and sample_time emit vehicle_changed and append second history snapshot
            currentSoc = 84.0
            currentSampleTimeMs = 1700000060000L
            val statusRes3 = client.get("/api/v1/vehicle/status") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, statusRes3.status)
            assertEquals(2L, runtime.sseHub.latestId())

            val historyRes = client.get("/api/v1/vehicle/history?limit=10") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, historyRes.status)
            val historyPage = LocalBackendJson.decodeFromString<VehicleSnapshotPage>(historyRes.bodyAsText())
            assertEquals(2, historyPage.items.size)
            assertEquals(84.0, historyPage.items.first().soc!!, 1e-6)

            // ONVO widget-info must return 404
            val widgetRes = client.get("/api/v1/vehicle/widget-info") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.NotFound, widgetRes.status)

            // Image before profile -> 404
            val missingImg = client.get("/api/v1/vehicle/image") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.NotFound, missingImg.status)

            // Profile fetches & caches image
            val profileRes = client.get("/api/v1/vehicle/profile") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, profileRes.status)
            val profile = LocalBackendJson.decodeFromString<VehicleProfile>(profileRes.bodyAsText())
            assertTrue(profile.imageAvailable)
            assertEquals("L90 测试车", profile.displayName)
            assertNotNull(profile.imageSha256)

            val imgRes = client.get("/api/v1/vehicle/image") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, imgRes.status)
            assertEquals("image/png", imgRes.headers[HttpHeaders.ContentType]?.substringBefore(';'))
            assertArrayEquals(pngBytes, imgRes.bodyAsBytes())

            val notModified = client.get("/api/v1/vehicle/image") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                header(HttpHeaders.IfNoneMatch, "\"${profile.imageSha256}\"")
            }
            assertEquals(HttpStatusCode.NotModified, notModified.status)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun upstreamAuthFailedReturns401WithReloginPromptAndSkipsEmptySnapshot() = testApplication {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/api/2/rvs/vehicle/veh-1/status") -> MockResponse().setBody(
                        """{
                            "result_code": "auth_failed",
                            "server_time": 1796981267,
                            "display_msg": "当前账号登录信息已失效，请重新验证登录",
                            "debug_msg": "need refresh 987654321",
                            "err_data": {"sub_code": "login_kicked"},
                            "data": {}
                        }"""
                    )
                    p.startsWith("/alps/app/bff/map/resources/v1/swap/PS-NIO-test") -> MockResponse().setBody(
                        """{
                            "result_code": "auth_failed",
                            "display_msg": "请重新登录"
                        }"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val cfg = testConfig(brand = "onvo")
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'))
            application { configureLocalHttpServer(runtime) }

            val statusRes = client.get("/api/v1/vehicle/status") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.Unauthorized, statusRes.status)
            val err = LocalBackendJson.decodeFromString<ErrorBody>(statusRes.bodyAsText())
            assertEquals("upstream_auth_failed", err.error)
            assertTrue(err.message.orEmpty().contains("顶号"))
            assertTrue(err.message.orEmpty().contains("短信登录"))
            assertFalse(err.message.orEmpty().contains("987654321"))
            assertEquals(0, runtime.stateStore.snapshotCount())

            val stationRes = client.get("/api/v1/stations/PS-NIO-test/live") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.Unauthorized, stationRes.status)
            val stationErr = LocalBackendJson.decodeFromString<ErrorBody>(stationRes.bodyAsText())
            assertEquals("upstream_auth_failed", stationErr.error)
            assertTrue(stationErr.message.orEmpty().contains("请重新登录"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun nioWidgetInfoForwardsUpstreamJson() = testApplication {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path.orEmpty().startsWith("/app/api/icar/v2/widget/info")) {
                    MockResponse().setBody("""{"result_code":"success","data":{"status":{"vehicle_id":"veh-1"}}}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val cfg = testConfig(brand = "nio")
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'))
            application { configureLocalHttpServer(runtime) }

            val res = client.get("/api/v1/vehicle/widget-info") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, res.status)
            assertTrue(res.bodyAsText().contains("\"veh-1\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun stationsNearbySearchLiveNearestAndStraightLineEnergyPersistToDisk() = testApplication {
        val tempDir = Files.createTempDirectory("nio-local-backend-test-").toFile()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/api/2/rvs/vehicle/veh-1/status") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "data": {
                                "vehicle_id": "veh-1",
                                "position_status": {"latitude": 31.0, "longitude": 121.0, "sample_time": 1700000000000},
                                "soc_status": {"soc": 55.0}
                            }
                        }"""
                    )
                    p.startsWith("/alps/app/bff/map/resources/v1/scene/around/recall") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "encrypt_type": 0,
                            "data": {
                                "map_pins": [
                                    {"id": "PS-NIO-001", "sub_type": "PowerSwap", "latitude": 31.1, "longitude": 121.0}
                                ],
                                "open_pin_list": [],
                                "recall_result": {
                                    "content_modules": [{
                                        "module_data": "{\"detail\":{\"id\":\"PS-NIO-001\",\"name\":\"附近一代站\",\"sub_type\":\"PowerSwap\"}}"
                                    }]
                                }
                            }
                        }"""
                    )
                    p.startsWith("/alps/app/bff/map/resources/v1/scene/search") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "encrypt_type": 0,
                            "request_id": "req-search-1",
                            "data": {
                                "search_tabs": [{
                                    "tab_type": "recharge",
                                    "tab_data": [{
                                        "id": "PS-NIO-002",
                                        "title": "搜索换电站",
                                        "sub_title": "浦东大道100号",
                                        "location": "121.5,31.2",
                                        "sub_type": "PowerSwap"
                                    }]
                                }]
                            }
                        }"""
                    )
                    p.startsWith("/alps/app/bff/map/resources/v1/swap/PS-NIO-001") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "encrypt_type": 0,
                            "data": {
                                "name": "附近一代站",
                                "address": "张江路88号",
                                "location": "121.0,31.1",
                                "wait_in_line": 1,
                                "battery": {
                                    "battery_list": [
                                        {"slot_id": 1, "battery_cap_series": 3, "progress": 99.0, "battery_occupied": false}
                                    ]
                                }
                            }
                        }"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val cfg = testConfig(brand = "onvo")
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'), stateDir = tempDir)
            application { configureLocalHttpServer(runtime) }

            val nearbyRes = client.post("/api/v1/stations/nearby") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"latitude":31.0,"longitude":121.0}""")
            }
            assertEquals(HttpStatusCode.OK, nearbyRes.status)
            val nearby = LocalBackendJson.decodeFromString<NearbyStationResult>(nearbyRes.bodyAsText())
            assertEquals("PS-NIO-001", nearby.stations.single().stationId)

            val searchRes = client.get("/api/v1/stations/search?name=浦东") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, searchRes.status)
            val search = LocalBackendJson.decodeFromString<SwapStationSearchResult>(searchRes.bodyAsText())
            assertEquals("PS-NIO-002", search.stations.single().stationId)

            val listRes = client.get("/api/v1/stations?limit=10&offset=0&q=浦东") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, listRes.status)
            val page = LocalBackendJson.decodeFromString<SwapStationPage>(listRes.bodyAsText())
            assertEquals(1, page.items.size)

            val detailRes = client.get("/api/v1/stations/PS-NIO-002") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, detailRes.status)
            assertEquals("浦东大道100号", LocalBackendJson.decodeFromString<SwapStation>(detailRes.bodyAsText()).stationAddress)

            val nearestRes = client.get("/api/v1/stations/nearest") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, nearestRes.status)
            val nearest = LocalBackendJson.decodeFromString<StationLiveResponse>(nearestRes.bodyAsText())
            assertEquals("PS-NIO-001", nearest.stationId)
            assertEquals(11.1, nearest.straightLineDistanceKm!!, 0.1)
            assertEquals(1, nearest.available75Count)

            val energyRes = client.post("/api/v1/stations/PS-NIO-001/straight-line-energy") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"latitude":31.0,"longitude":121.0}""")
            }
            assertEquals(HttpStatusCode.OK, energyRes.status)
            val energy = LocalBackendJson.decodeFromString<StraightLineEnergyEstimate>(energyRes.bodyAsText())
            assertEquals(11.1, energy.straightLineDistanceKm, 0.01)
            assertEquals("geodesic_straight_line", energy.distanceKind)

            val badEnergy = client.post("/api/v1/stations/PS-NIO-unknown/straight-line-energy") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"latitude":31.0,"longitude":121.0}""")
            }
            assertEquals(HttpStatusCode.NotFound, badEnergy.status)

            // Verify disk persistence to local_state.json
            val stateFile = File(tempDir, "local_state.json")
            assertTrue(stateFile.exists())
            val reloaded = LocalStateStore(stateDir = tempDir)
            assertEquals(2, reloaded.stationCount())
            assertEquals("张江路88号", reloaded.getStation("PS-NIO-001")?.stationAddress)
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vehicleActionRequiresControlKeyAndMapsUpstreamErrors() = testApplication {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.contains("field=exterior") -> MockResponse().setBody(
                        """{"result_code":"success","data":{"exterior_status":{"vehicle_state":2}}}"""
                    )
                    p.contains("/command/turn_on_air_conditioner") -> MockResponse().setBody(
                        """{"result_code":"success","data":{"command_id":"cmd-1"}}"""
                    )
                    p.contains("field=hvac") -> MockResponse().setBody(
                        """{"result_code":"success","data":{"hvac_status":{"air_conditioner_on":true}}}"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val controlKey = "b".repeat(64)
            val cfg = testConfig(brand = "onvo", controlApiKey = controlKey)
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'), withControl = true)
            application { configureLocalHttpServer(runtime) }

            val missingControlHeader = client.post("/api/v1/vehicle/action") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"action":"ac-on","confirmation":"START AC","temperature":24}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, missingControlHeader.status)

            val okAction = client.post("/api/v1/vehicle/action") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                header("X-Vehicle-Control-Key", controlKey)
                contentType(ContentType.Application.Json)
                setBody("""{"action":"ac-on","confirmation":"START AC","temperature":24}""")
            }
            assertEquals(HttpStatusCode.OK, okAction.status)
            val outcome = LocalBackendJson.decodeFromString<ActionOutcome>(okAction.bodyAsText())
            assertEquals("ac-on", outcome.action)
            assertEquals("verified", outcome.status)
            assertTrue(outcome.verified)
            assertEquals(1L, runtime.sseHub.latestId())

            val badAction = client.post("/api/v1/vehicle/action") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                header("X-Vehicle-Control-Key", controlKey)
                contentType(ContentType.Application.Json)
                setBody("""{"action":"lock","confirmation":"WRONG"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badAction.status)
            assertEquals("invalid_vehicle_action", LocalBackendJson.decodeFromString<ErrorBody>(badAction.bodyAsText()).error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun vehicleActionReturns503WhenControlDisabled() = testApplication {
        val server = MockWebServer()
        server.start()
        try {
            val cfg = testConfig(brand = "onvo", controlApiKey = "")
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'), withControl = false)
            application { configureLocalHttpServer(runtime) }

            val res = client.post("/api/v1/vehicle/action") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"action":"find","confirmation":"FIND VEHICLE"}""")
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, res.status)
            assertEquals("vehicle_control_disabled", LocalBackendJson.decodeFromString<ErrorBody>(res.bodyAsText()).error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun smsLoginCannotActivateTokenWhenSavingFails() = testApplication {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().addHeader("Set-Cookie", "tgw_l7_route=route-abc; Path=/")
                .setBody("""{"result_code":"success"}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{
                "access_token":"fresh-login-token","refresh_token":"fresh-refresh-token",
                "token_key":"tk","token_type":"bearer"}}"""))
            server.start()
            val config = testConfig()
            val (runtime, tokenRef) = createRuntime(config, server.url("").toString().trimEnd('/'),
                onTokenUpdated = { throw java.io.IOException("private storage detail") })
            application { configureLocalHttpServer(runtime) }
            val sms = client.post("/api/v1/auth/sms") {
                header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"mobile":"13800138000"}""")
            }
            assertEquals(HttpStatusCode.OK, sms.status)
            val challenge = LocalBackendJson.decodeFromString<NioSmsChallenge>(sms.bodyAsText())
            val response = client.post("/api/v1/auth/login") {
                header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"challenge_id":"${challenge.challengeId}","verification_code":"123456"}""")
            }
            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals(config.bearerToken, tokenRef.get())
            val body = response.bodyAsText()
            assertTrue(body.contains("token_persistence_failed"))
            assertFalse(body.contains("private storage detail"))
            assertFalse(body.contains("fresh-login-token"))
            assertFalse(body.contains("fresh-refresh-token"))
        }
    }

    @Test
    fun smsLoginHotUpdatesTokenAndTripsAndPollWork() = testApplication {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/n/a/user/encryption/access/verification_code") -> MockResponse()
                        .addHeader("Set-Cookie", "tgw_l7_route=route-abc; Path=/")
                        .setBody("""{"result_code":"success"}""")
                    p.startsWith("/n/a/user/encryption/access/app/login") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "data": {
                                "access_token": "fresh-login-token",
                                "refresh_token": "fresh-refresh-token",
                                "token_key": "tk",
                                "token_type": "bearer"
                            }
                        }"""
                    )
                    p.startsWith("/api/1/vehicle/veh-1/journey_merge/timing_journeys") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "server_time": 1700000100,
                            "data": {
                                "has_more": false,
                                "detail": [{
                                    "journey_id": "j-100",
                                    "start_time": 1700000000,
                                    "end_time": 1700000600,
                                    "distance": 12.0,
                                    "journey_duration_by_minutes": 10.0,
                                    "start_location": {"poi": "出发地", "poi_latitude": 31.0, "poi_longitude": 121.0},
                                    "end_location": {"poi": "目的地", "poi_latitude": 31.1, "poi_longitude": 121.0}
                                }]
                            }
                        }"""
                    )
                    p.startsWith("/api/1/vehicle/veh-1/journey_merge/j-100") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "data": {
                                "trip_eng": 2.4,
                                "track": [
                                    {"latitude": 31.0, "longitude": 121.0, "timestamp": 1700000010, "speed": 45.0}
                                ]
                            }
                        }"""
                    )
                    p.startsWith("/api/2/rvs/vehicle/veh-1/status") -> MockResponse().setBody(
                        """{
                            "result_code": "success",
                            "data": {
                                "vehicle_id": "veh-1",
                                "position_status": {"latitude": 31.0, "longitude": 121.0, "sample_time": 1700000000000}
                            }
                        }"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val refreshed = mutableListOf<String>()
            val coldCfg = testConfig(brand = "onvo", bearerToken = "")
            val (runtime, tokenRef) = createRuntime(
                config = coldCfg,
                mockBaseUrl = server.url("").toString().trimEnd('/'),
                onTokenUpdated = { refreshed.add(it) }
            )
            application { configureLocalHttpServer(runtime) }

            val statusBefore = LocalBackendJson.decodeFromString<ServiceStatus>(
                client.get("/api/v1/status") {
                    header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
                }.bodyAsText()
            )
            assertFalse(statusBefore.vehicleConfigured)

            val smsRes = client.post("/api/v1/auth/sms") {
                header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"mobile":"13800138000"}""")
            }
            assertEquals(HttpStatusCode.OK, smsRes.status)
            val challenge = LocalBackendJson.decodeFromString<NioSmsChallenge>(smsRes.bodyAsText())

            val loginRes = client.post("/api/v1/auth/login") {
                header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
                contentType(ContentType.Application.Json)
                setBody("""{"challenge_id":"${challenge.challengeId}","verification_code":"123456"}""")
            }
            assertEquals(HttpStatusCode.OK, loginRes.status)
            val loginBody = LocalBackendJson.decodeFromString<NioLoginResult>(loginRes.bodyAsText())
            assertEquals("success", loginBody.resultCode)
            assertEquals("fresh-login-token", tokenRef.get())
            assertEquals(listOf("fresh-login-token"), refreshed)

            val statusAfter = LocalBackendJson.decodeFromString<ServiceStatus>(
                client.get("/api/v1/status") {
                    header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
                }.bodyAsText()
            )
            assertTrue(statusAfter.vehicleConfigured)

            val pollRes = client.post("/api/v1/poll") {
                header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, pollRes.status)
            assertEquals("ok", LocalBackendJson.decodeFromString<PollOutcome>(pollRes.bodyAsText()).outcome)

            val tripsRes = client.get("/api/v1/vehicle/trips?count=20") {
                header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, tripsRes.status)
            val tripPage = LocalBackendJson.decodeFromString<VehicleTripPage>(tripsRes.bodyAsText())
            assertEquals(1, tripPage.items.size)
            assertEquals(2.4, tripPage.items.single().energyConsumedKwh!!, 1e-6)

            val trackRes = client.get("/api/v1/vehicle/trips/j-100/track") {
                header(HttpHeaders.Authorization, "Bearer ${coldCfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, trackRes.status)
            val track = LocalBackendJson.decodeFromString<VehicleTripTrack>(trackRes.bodyAsText())
            assertEquals(1, track.points.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun sseStreamsReadyHeartbeatReplayAndResync() = runBlocking {
        val mockServer = MockWebServer()
        mockServer.start()
        val freePort = ServerSocket(0).use { it.localPort }.coerceAtLeast(1024)
        val cfg = testConfig().copy(listenPort = freePort)
        val (runtime, _) = createRuntime(
            config = cfg,
            mockBaseUrl = mockServer.url("").toString().trimEnd('/'),
            heartbeatIntervalMs = 50L
        )
        val engine = embeddedServer(CIO, port = freePort, host = "127.0.0.1") {
            configureLocalHttpServer(runtime)
        }
        val sseClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        try {
            engine.start(wait = false)
            val baseUrl = "http://127.0.0.1:$freePort"

            val unauthReq = Request.Builder().url("$baseUrl/api/v1/events").get().build()
            sseClient.newCall(unauthReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            val connectReq = Request.Builder()
                .url("$baseUrl/api/v1/events")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Accept", "text/event-stream")
                .get()
                .build()
            sseClient.newCall(connectReq).execute().use { response ->
                assertEquals(200, response.code)
                assertTrue(response.header("Content-Type").orEmpty().contains("text/event-stream", ignoreCase = true))
                val source = response.body!!.source()
                val readyLines = readSseFrameLines(source)
                assertTrue(readyLines.any { it == "event: ready" })
                val readyData = readyLines.first { it.startsWith("data:") }.removePrefix("data:").trim()
                val readyPayload = LocalBackendJson.decodeFromString<SseEventPayload>(readyData)
                assertEquals(1, readyPayload.schemaVersion)
                assertEquals("initial_connect", readyPayload.reason)

                var heartbeatLine: String? = null
                while (heartbeatLine == null) {
                    val line = source.readUtf8Line() ?: break
                    if (line.startsWith(":")) heartbeatLine = line
                }
                assertEquals(": heartbeat", heartbeatLine)

                runtime.sseHub.publish("vehicle_changed", "test_push_1")
                val ev1Lines = readSseFrameLines(source)
                assertTrue(ev1Lines.any { it == "id: 1" })
                assertTrue(ev1Lines.any { it == "event: vehicle_changed" })
            }

            runtime.sseHub.publish("station_changed", "test_push_2")

            // Reconnect with Last-Event-ID: 1 -> replays only id 2
            val replayReq = Request.Builder()
                .url("$baseUrl/api/v1/events")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Accept", "text/event-stream")
                .header("Last-Event-ID", "1")
                .get()
                .build()
            sseClient.newCall(replayReq).execute().use { response ->
                assertEquals(200, response.code)
                val replayLines = readSseFrameLines(response.body!!.source())
                assertTrue(replayLines.any { it == "id: 2" })
                assertTrue(replayLines.any { it == "event: station_changed" })
            }

            // Reconnect with bad cursor -> emits resync
            val badCursorReq = Request.Builder()
                .url("$baseUrl/api/v1/events")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Accept", "text/event-stream")
                .header("Last-Event-ID", "bad-cursor")
                .get()
                .build()
            sseClient.newCall(badCursorReq).execute().use { response ->
                assertEquals(200, response.code)
                val resyncLines = readSseFrameLines(response.body!!.source())
                assertTrue(resyncLines.any { it == "event: resync" })
                val resyncData = resyncLines.first { it.startsWith("data:") }.removePrefix("data:").trim()
                val payload = LocalBackendJson.decodeFromString<SseEventPayload>(resyncData)
                assertEquals("cursor_unavailable", payload.reason)
            }

            // Expired cursor window in SseEventHub emits resync
            val smallHub = SseEventHub(replayLimit = 2)
            smallHub.publish("vehicle_changed", "e1")
            smallHub.publish("vehicle_changed", "e2")
            smallHub.publish("vehicle_changed", "e3")
            val expiredSub = smallHub.subscribe("0")
            assertTrue(expiredSub.initialFrames.single().second.contains("event: resync"))
            expiredSub.close()
        } finally {
            runtime.sseHub.closeAll()
            engine.stop(50L, 200L)
            sseClient.dispatcher.executorService.shutdown()
            sseClient.connectionPool.evictAll()
            mockServer.shutdown()
        }
    }

    @Test
    fun fallbackAndUnsupported501EndpointsReturnCleanContracts() = testApplication {
        val server = MockWebServer()
        server.start()
        try {
            val cfg = testConfig()
            val (runtime, _) = createRuntime(cfg, server.url("").toString().trimEnd('/'))
            application { configureLocalHttpServer(runtime) }

            val orders = client.get("/api/v1/orders/active") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, orders.status)
            assertTrue(LocalBackendJson.decodeFromString<ActiveServiceOrderPage>(orders.bodyAsText()).items.isEmpty())

            val swaps = client.get("/api/v1/swaps?limit=10&offset=0") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, swaps.status)
            assertTrue(LocalBackendJson.decodeFromString<SwapEventPage>(swaps.bodyAsText()).items.isEmpty())

            val swapDetail = client.get("/api/v1/swaps/swap-1") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.NotFound, swapDetail.status)

            val stats = client.get("/api/v1/energy/stats?from=2026-01-01T00:00:00Z&to=2026-02-01T00:00:00Z") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, stats.status)
            assertEquals("2026-01-01T00:00:00Z", LocalBackendJson.decodeFromString<EnergyStats>(stats.bodyAsText()).from)

            val coupons = client.get("/api/v1/coupons/available") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, coupons.status)
            assertEquals(0, LocalBackendJson.decodeFromString<AvailableCouponsPage>(coupons.bodyAsText()).amount)

            val chargingCur = client.get("/api/v1/vehicle/charging/current") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, chargingCur.status)
            assertTrue(LocalBackendJson.decodeFromString<VehicleChargingSamplePage>(chargingCur.bodyAsText()).items.isEmpty())

            val chargingSessions = client.get("/api/v1/vehicle/charging/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, chargingSessions.status)
            assertTrue(LocalBackendJson.decodeFromString<VehicleChargingSessionPage>(chargingSessions.bodyAsText()).items.isEmpty())

            val chargingSessionDetail = client.get("/api/v1/vehicle/charging/sessions/s-1") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.NotFound, chargingSessionDetail.status)

            val routeSwitch = client.get("/api/v1/vehicle/route/switch") {
                header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
            }
            assertEquals(HttpStatusCode.OK, routeSwitch.status)
            assertFalse(LocalBackendJson.decodeFromString<SendRouteSwitchOutcome>(routeSwitch.bodyAsText()).enabled)

            for (path in listOf(
                "/api/v1/vehicle/route/plan",
                "/api/v1/vehicle/route/send",
                "/api/v1/vehicle/route/send/confirm",
                "/api/v1/swap-orders",
                "/api/v1/check-in"
            )) {
                val res = client.post(path) {
                    header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(path, HttpStatusCode.NotImplemented, res.status)
                assertEquals(
                    "not_supported_in_local_backend",
                    LocalBackendJson.decodeFromString<ErrorBody>(res.bodyAsText()).error
                )
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun localBackendControllerStartsRunsSelfTestAndStopsCleanly() = runBlocking {
        val tempDir = Files.createTempDirectory("nio-local-controller-test-").toFile()
        val freePort = ServerSocket(0).use { it.localPort }.coerceAtLeast(1024)
        val cfg = testConfig().copy(listenPort = freePort)
        try {
            val startResult = LocalBackendController.start(
                config = cfg,
                filesDir = tempDir,
                onTokenRefreshed = {}
            )
            assertTrue(startResult.isSuccess)
            val runningState = LocalBackendController.runtimeState.value
            assertTrue(runningState.running)
            assertEquals("http://127.0.0.1:$freePort", runningState.listenAddress)
            assertEquals("onvo", runningState.brand)
            assertTrue(runningState.vehicleConfigured)
            assertFalse(runningState.controlEnabled)
            assertNull(runningState.lastError)

            val selfTest = LocalBackendController.runSelfTest(cfg)
            assertTrue(selfTest.isSuccess)
            assertTrue(selfTest.getOrThrow().contains("自检通过"))
        } finally {
            LocalBackendController.stop()
            assertFalse(LocalBackendController.runtimeState.value.running)
            tempDir.deleteRecursively()
        }
    }

    private fun readSseFrameLines(source: BufferedSource): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.isEmpty()) {
                if (lines.isNotEmpty()) break
            } else if (!line.startsWith(":")) {
                lines.add(line)
            }
        }
        return lines
    }
}
