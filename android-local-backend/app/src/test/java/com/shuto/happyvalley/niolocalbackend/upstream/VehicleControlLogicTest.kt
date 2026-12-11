package com.shuto.happyvalley.niolocalbackend.upstream

import com.shuto.happyvalley.niolocalbackend.config.Brand
import com.shuto.happyvalley.niolocalbackend.config.BrandProfile
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.model.ActionInput
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64

class VehicleControlLogicTest {

    @Test
    fun brandProfileConstantsMatchNioAndOnvoSpecs() {
        val onvo = BrandProfile.onvo("test-salt")
        assertEquals("https://app-alps.nio.com", onvo.appOrigin)
        assertEquals("https://icar.onvo.cn", onvo.statusOrigin)
        assertEquals("https://icar.onvo.cn:4430", onvo.controlOrigin)
        assertEquals(
            "8f3be6596a031a3eb3a356ffd1cf4adeca45ef9756130d1420d6745251b21a2c",
            onvo.controlLeafSha256
        )
        assertEquals("https://icar.onvo.cn:4430", onvo.pinEncryptionOrigin())
        assertEquals("/api/1/sec/poseidon/account/get_encryption", onvo.pinEncryptionPath)
        assertEquals("https://icar.onvo.cn", onvo.switchCarsOrigin())
        assertEquals("/api/1/poseidon/switch/cars", onvo.switchCarsPath)
        assertEquals("https://icar.onvo.cn/api/1/poseidon/switch/cars", onvo.switchCarsUrl())
        assertEquals("/alps/app/bff/map/resources/v1/swap/", onvo.stationPathPrefix)
        assertEquals("/alps/app/bff/map/resources/v1/scene/around/recall", onvo.nearbyAroundPath)
        assertEquals("/alps/app/bff/map/resources/v1/scene/search", onvo.stationSearchPath)
        assertEquals("dx5$[q2_g89m$]x6", onvo.responseAesKey)
        assertEquals("pdldqkq0squnOcvb", onvo.responseAesIv)
        assertEquals("2.10.0", onvo.defaultAppVersion)
        assertEquals("L60", onvo.defaultModelType)

        val nio = BrandProfile.nio()
        assertEquals("https://app.nio.com", nio.appOrigin)
        assertEquals("https://icar.nio.com", nio.statusOrigin)
        assertEquals("https://icar.nio.com:4430", nio.controlOrigin)
        assertEquals("https://app.nio.com", nio.pinEncryptionOrigin())
        assertEquals("/acc/2/get_encryption", nio.pinEncryptionPath)
        assertEquals("https://app.nio.com/app/api/icar/v2/switch/cars", nio.switchCarsUrl())
        assertEquals("6.9.0", nio.defaultAppVersion)
        assertEquals("ET5T", nio.defaultModelType)
    }

    @Test
    fun parseImportJsonSupportsSnakeCaseEnvKeysAndGeneratesMissingApiKeys() {
        val envStyleJson = """
            {
              "NIO_BRAND": "onvo",
              "listen_port": "8099",
              "NIO_BEARER_TOKEN": "Bearer token-xyz",
              "NIO_VEHICLE_ID": "veh-onvo-1",
              "NIO_DEVICE_ID": "0123456789abcdef0123456789abcdef",
              "NIO_APP_ID": "101549",
              "NIO_APP_VERSION": "2.10.0",
              "NIO_REGION": "cn",
              "NIO_LANGUAGE": "zh-CN",
              "NIO_ACCOUNT_ID": "acc-1",
              "NIO_SWAP_MODEL_TYPE": "L90",
              "NIO_SIGNING_SALT": "example-salt",
              "PIN": "123456",
              "client_cert_pem": "-----BEGIN CERTIFICATE-----\nCERT\n-----END CERTIFICATE-----",
              "client_key_pem": "-----BEGIN PRIVATE KEY-----\nKEY\n-----END PRIVATE KEY-----",
              "server_ca_pem": "-----BEGIN CERTIFICATE-----\nCA\n-----END CERTIFICATE-----"
            }
        """.trimIndent()
        val parsed = LocalBackendConfig.parseImportJson(envStyleJson).getOrThrow()
        assertEquals("onvo", parsed.brand)
        assertEquals(Brand.ONVO, parsed.resolvedBrand)
        assertEquals(8099, parsed.listenPort)
        assertEquals(64, parsed.apiKey.length)
        assertEquals(64, parsed.controlApiKey.length)
        assertNotEquals(parsed.apiKey, parsed.controlApiKey)
        assertEquals("token-xyz", parsed.bearerToken)
        assertEquals("veh-onvo-1", parsed.vehicleId)
        assertEquals("101549", parsed.appId)
        assertEquals("L90", parsed.modelType)
        assertEquals("example-salt", parsed.signingSalt)
        assertEquals("123456", parsed.controlPin)
        assertTrue(parsed.isVehicleConfigured)
        assertTrue(parsed.isControlConfigured)
        assertTrue(parsed.isPinConfigured)

        // CamelCase with explicit keys and invalid port rejection
        val camelJson = """
            {
              "brand": "nio",
              "listenPort": 8081,
              "apiKey": "${"a".repeat(64)}",
              "controlApiKey": "${"b".repeat(64)}",
              "vehicleId": "veh-nio",
              "deviceId": "fedcba9876543210fedcba9876543210",
              "bearerToken": "nio-tok",
              "controlPin": "654321"
            }
        """.trimIndent()
        val camelParsed = LocalBackendConfig.parseImportJson(camelJson).getOrThrow()
        assertEquals("nio", camelParsed.brand)
        assertEquals("10002", camelParsed.appId)
        assertEquals("a".repeat(64), camelParsed.apiKey)
        assertEquals("b".repeat(64), camelParsed.controlApiKey)
        assertTrue(camelParsed.isVehicleConfigured)
        assertFalse(camelParsed.isControlConfigured)

        assertTrue(LocalBackendConfig.parseImportJson("""{"listen_port": 80}""").isFailure)
        assertTrue(
            LocalBackendConfig.parseImportJson(
                """{"NIO_BRAND":"onvo","NIO_BEARER_TOKEN":"t","NIO_VEHICLE_ID":"v","NIO_DEVICE_ID":"d"}"""
            ).isFailure
        )
    }

    @Test
    fun verifyE2eCompatibilityMatchesNioAndOnvoSpecs() {
        val nioOk = LocalBackendJson.parseToJsonElement(
            """{"data":{"cars":[{"e2e_type":0,"vehicle_profile":{"vehicle_id":"v"}}]}}"""
        )
        VehicleControlClient.verifyE2eCompatibilityPayload(Brand.NIO, nioOk, "v")

        val nioBad = LocalBackendJson.parseToJsonElement(
            """{"data":{"cars":[{"e2e_type":1,"vehicle_profile":{"vehicle_id":"v"}}]}}"""
        )
        assertControlError(409, "vehicle_state_unsafe") {
            VehicleControlClient.verifyE2eCompatibilityPayload(Brand.NIO, nioBad, "v")
        }

        val nioMissing = LocalBackendJson.parseToJsonElement(
            """{"data":{"cars":[{"vehicle_profile":{"vehicle_id":"v"}}]}}"""
        )
        assertControlError(409, "vehicle_state_unsafe") {
            VehicleControlClient.verifyE2eCompatibilityPayload(Brand.NIO, nioMissing, "v")
        }

        val onvoFlat = LocalBackendJson.parseToJsonElement(
            """{
                "result_code": "success",
                "data": [{
                    "vehicle_id": "onvo-veh-1",
                    "model_type": "L90",
                    "dk_cert_mode": "ecc",
                    "new_cert_modes": ["ecc_v2"]
                }]
            }"""
        )
        VehicleControlClient.verifyE2eCompatibilityPayload(Brand.ONVO, onvoFlat, "onvo-veh-1")
        assertControlError(409, "vehicle_state_unsafe") {
            VehicleControlClient.verifyE2eCompatibilityPayload(Brand.ONVO, onvoFlat, "other-veh")
        }

        val onvoBadE2e = LocalBackendJson.parseToJsonElement(
            """{"data":[{"vehicle_id":"onvo-veh-1","e2e_type":1}]}"""
        )
        assertControlError(409, "vehicle_state_unsafe") {
            VehicleControlClient.verifyE2eCompatibilityPayload(Brand.ONVO, onvoBadE2e, "onvo-veh-1")
        }
    }

    @Test
    fun buildCommandCoversAll11ActionsAndValidation() {
        val unlockDoors = VehicleControlClient.buildCommand(
            VehicleAction.UNLOCK_DOORS, "v/1", "dev1", "cipher", "key1", null, null
        )
        assertEquals("/api/1/vehicle/v%2F1/command/unlock_all_doors", unlockDoors.path)
        assertTrue(unlockDoors.form!!.contains("key_id" to "key1"))
        assertTrue(unlockDoors.form!!.contains("pin_code" to "cipher"))
        assertTrue(unlockDoors.headers.contains("X-E2e-Signature-Enable" to "true"))
        assertTrue(unlockDoors.headers.contains("X-Scene-Type" to "TestDrive"))

        val unlockStart = VehicleControlClient.buildCommand(
            VehicleAction.UNLOCK_START, "v/1", "dev1", "cipher", "key1", null, null
        )
        assertEquals("/api/1/vehicle/v%2F1/command/unlock_immo", unlockStart.path)
        assertFalse(unlockStart.form!!.any { it.first == "key_id" })

        val lock = VehicleControlClient.buildCommand(
            VehicleAction.LOCK, "v1", "dev1", null, null, null, null
        )
        assertEquals("/api/1/vehicle/v1/command/lock_doors", lock.path)
        assertTrue(lock.form!!.contains("operation_confirmed" to "false"))

        val guardOn = VehicleControlClient.buildCommand(
            VehicleAction.GUARD_ON, "v1", "dev1", null, null, null, null
        )
        assertEquals("/api/1/vehicle/v1/command/turn_on_defender_mode", guardOn.path)
        assertEquals(listOf("vid" to "v1"), guardOn.form)
        assertEquals(listOf("operation_confirmed" to "true"), guardOn.query)
        assertTrue(guardOn.headers.contains("X-Scene-Type" to "TestDrive"))

        val guardOff = VehicleControlClient.buildCommand(
            VehicleAction.GUARD_OFF, "v1", "dev1", null, null, null, null
        )
        assertEquals("/api/1/vehicle/v1/command/turn_off_defender_mode", guardOff.path)
        assertEquals(listOf("vid" to "v1"), guardOff.form)

        val mirror = VehicleControlClient.buildCommand(
            VehicleAction.MIRROR_EXPAND, "v1", "dev1", null, null, null, null
        )
        assertEquals("/api/1/vehicle/v1/command/stretch_rearview_mirror", mirror.path)
        assertNull(mirror.form)
        assertTrue(mirror.headers.contains("Content-Type" to "application/x-www-form-urlencoded"))

        assertEquals(
            "/api/1/vehicle/v1/command/findme",
            VehicleControlClient.buildCommand(VehicleAction.FIND, "v1", "dev1", null, null, null, null).path
        )
        assertEquals(
            "/api/1/vehicle/v1/command/stop_findme",
            VehicleControlClient.buildCommand(VehicleAction.FIND_STOP, "v1", "dev1", null, null, null, null).path
        )

        val acOn = VehicleControlClient.buildCommand(
            VehicleAction.AC_ON, "v1", "dev1", null, null, 24.0, 1
        )
        assertEquals("/api/1/vehicle/v1/command/turn_on_air_conditioner", acOn.path)
        assertTrue(acOn.form!!.contains("temperature" to "24"))
        assertTrue(acOn.form!!.contains("recirculation" to "1"))
        assertTrue(acOn.headers.contains("exclude-confirmed" to "false"))

        val acOff = VehicleControlClient.buildCommand(
            VehicleAction.AC_OFF, "v1", "dev1", null, null, null, null
        )
        assertEquals("/api/1/vehicle/v1/command/turn_off_air_conditioner", acOff.path)
        assertTrue(acOff.headers.contains("cbn-ovr-ht-confirm" to "false"))

        val seatOff = VehicleControlClient.buildCommand(
            VehicleAction.SEAT_HEAT_OFF, "v1", "dev1", null, null, null, null
        )
        assertEquals("/api/1/vehicle/v1/command/turn_off_seats_heating", seatOff.path)

        // Bounds & cross-parameter validation
        assertControlError(400, "invalid_vehicle_action") {
            VehicleControlClient.buildCommand(VehicleAction.AC_ON, "v1", "dev1", null, null, Double.NaN, null)
        }
        assertControlError(400, "invalid_vehicle_action") {
            VehicleControlClient.buildCommand(VehicleAction.AC_ON, "v1", "dev1", null, null, 31.0, null)
        }
        assertControlError(400, "invalid_vehicle_action") {
            VehicleControlClient.buildCommand(VehicleAction.AC_ON, "v1", "dev1", null, null, null, 2)
        }
        assertControlError(400, "invalid_vehicle_action") {
            VehicleControlClient.buildCommand(VehicleAction.LOCK, "v1", "dev1", null, null, 22.0, null)
        }
    }

    @Test
    fun upstreamPayloadClassificationAndFailClosedChecks() {
        assertTrue(VehicleControlClient.commandAccepted(LocalBackendJson.parseToJsonElement("""{"result_code":"success"}""")))
        assertFalse(VehicleControlClient.commandAccepted(LocalBackendJson.parseToJsonElement("""{"result_code":"pin_code_not_correct"}""")))
        assertFalse(VehicleControlClient.businessSuccess(LocalBackendJson.parseToJsonElement("""{"result_code":null}""")))
        assertFalse(
            VehicleControlClient.businessSuccess(
                LocalBackendJson.parseToJsonElement("""{"a":{"code":"success"},"b":{"code":"failed"}}""")
            )
        )
        assertEquals(
            2L,
            VehicleControlClient.uniqueLong(LocalBackendJson.parseToJsonElement("""{"data":{"vehicle_state":2}}"""), "vehicle_state")
        )
        assertNull(
            VehicleControlClient.uniqueLong(
                LocalBackendJson.parseToJsonElement("""{"a":{"vehicle_state":2},"b":{"vehicle_state":2}}"""),
                "vehicle_state"
            )
        )
        assertEquals(
            403,
            VehicleControlClient.classifyUpstreamError(LocalBackendJson.parseToJsonElement("""{"result_code":"api_not_accessible"}"""))?.httpStatus
        )
        assertEquals(
            502,
            VehicleControlClient.classifyUpstreamError(LocalBackendJson.parseToJsonElement("""{"result_code":"sign_failed"}"""))?.httpStatus
        )
        val kicked = VehicleControlClient.classifyUpstreamError(
            LocalBackendJson.parseToJsonElement(
                """{"result_code":"auth_failed","display_msg":"当前账号登录信息已失效","debug_msg":"need refresh 999888","err_data":{"sub_code":"login_kicked"}}"""
            )
        )
        assertNotNull(kicked)
        assertEquals(401, kicked!!.httpStatus)
        assertEquals("upstream_auth_failed", kicked.errorCode)
        assertTrue(kicked.message.contains("顶号"))
        assertTrue(kicked.message.contains("短信登录"))
        assertFalse(kicked.message.contains("999888"))

        val genericAuth = upstreamAuthFailureException(
            LocalBackendJson.parseToJsonElement(
                """{"result_code":"token_expired","display_msg":"登录已过期"}"""
            )
        )
        assertNotNull(genericAuth)
        assertEquals(401, genericAuth!!.httpStatus)
        assertEquals("upstream_auth_failed", genericAuth.errorCode)
        assertTrue(genericAuth.message.contains("登录已过期"))
        assertTrue(genericAuth.message.contains("短信登录"))
    }

    @Test
    fun executeRejectsInvalidConfirmationsAndMissingPinBeforeNetwork() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val brand = BrandProfile.onvo("salt").copy(
                appOrigin = baseUrl,
                statusOrigin = baseUrl,
                controlOrigin = baseUrl
            )
            val cfg = LocalBackendConfig(
                brand = "onvo",
                apiKey = "a".repeat(64),
                controlApiKey = "b".repeat(64),
                bearerToken = "tok",
                vehicleId = "veh-1",
                deviceId = "dev-1",
                appId = "101549",
                signingSalt = "salt",
                controlPin = ""
            )
            val http = OkHttpClient()
            val client = VehicleControlClient(
                config = cfg,
                brandProfile = brand,
                tokenProvider = { cfg.bearerToken },
                vehicleHttpOverride = http,
                appHttpOverride = http,
                pollDelayOverrideMs = 0L
            )

            assertControlError(400, "invalid_vehicle_action") {
                runBlocking {
                    client.execute(ActionInput(action = "unlock-start", confirmation = "UNLOCK DOORS"))
                }
            }
            assertControlError(400, "invalid_vehicle_action") {
                runBlocking {
                    client.execute(
                        ActionInput(
                            action = "guard-on",
                            confirmation = "ENABLE GUARD MODE",
                            expandMirrors = true,
                            mirrorConfirmation = "WRONG"
                        )
                    )
                }
            }
            assertControlError(400, "invalid_vehicle_action") {
                runBlocking {
                    client.execute(
                        ActionInput(
                            action = "lock",
                            confirmation = "LOCK VEHICLE",
                            expandMirrors = true,
                            mirrorConfirmation = "EXPAND MIRRORS"
                        )
                    )
                }
            }
            assertControlError(503, "vehicle_pin_unavailable") {
                runBlocking {
                    client.execute(ActionInput(action = "unlock-doors", confirmation = "UNLOCK DOORS"))
                }
            }
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun executeOnvoUnlockDoorsAndAcPollingFlowWithMockServer() = runBlocking {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val rsaPubB64 = Base64.getEncoder().encodeToString(kpg.generateKeyPair().public.encoded)

        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val brand = BrandProfile.onvo("onvo-salt").copy(
                appOrigin = baseUrl,
                statusOrigin = baseUrl,
                controlOrigin = baseUrl
            )
            val cfg = LocalBackendConfig(
                brand = "onvo",
                apiKey = "a".repeat(64),
                controlApiKey = "b".repeat(64),
                bearerToken = "onvo-tok",
                vehicleId = "onvo-veh-1",
                deviceId = "onvo-dev-1",
                appId = "101549",
                appVersion = "2.10.0",
                signingSalt = "onvo-salt",
                controlPin = "123456"
            )
            val http = OkHttpClient()
            val client = VehicleControlClient(
                config = cfg,
                brandProfile = brand,
                tokenProvider = { cfg.bearerToken },
                vehicleHttpOverride = http,
                appHttpOverride = http,
                pollDelayOverrideMs = 0L
            )

            // 1. UNLOCK_DOORS: switch/cars -> pin_key (NO nonce on ONVO) -> POST unlock_all_doors
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":[{"vehicle_id":"onvo-veh-1","dk_cert_mode":"ecc"}]}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"key":"$rsaPubB64","key_id":"kid-1"}}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"command_id":"cmd-1","status":"running"}}"""))

            val unlockOutcome = client.execute(ActionInput(action = "unlock-doors", confirmation = "UNLOCK DOORS"))
            assertEquals("accepted_unverified", unlockOutcome.status)
            assertFalse(unlockOutcome.verified)

            val r1 = server.takeRequest()
            val r2 = server.takeRequest()
            val r3 = server.takeRequest()
            assertTrue(r1.path!!.startsWith("/api/1/poseidon/switch/cars"))
            assertTrue(r2.path!!.startsWith("/api/1/sec/poseidon/account/get_encryption"))
            assertFalse(r2.path!!.contains("nonce="))
            assertEquals("POST", r3.method)
            assertTrue(r3.path!!.startsWith("/api/1/vehicle/onvo-veh-1/command/unlock_all_doors"))

            // 2. AC_ON: exterior (parked=2) -> POST turn_on_air_conditioner -> poll hvac (false then true)
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"exterior_status":{"vehicle_state":2}}}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"command_id":"cmd-2"}}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"hvac_status":{"air_conditioner_on":false}}}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"hvac_status":{"air_conditioner_on":true}}}"""))

            val acOutcome = client.execute(ActionInput(action = "ac-on", confirmation = "START AC", temperature = 22.0, recirculation = 1))
            assertEquals("verified", acOutcome.status)
            assertTrue(acOutcome.verified)

            server.takeRequest(); server.takeRequest(); server.takeRequest(); server.takeRequest()

            // 3. Poll timeout -> 409 vehicle_action_unverified
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"exterior_status":{"vehicle_state":2}}}"""))
            server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"command_id":"cmd-3"}}"""))
            repeat(18) {
                server.enqueue(MockResponse().setBody("""{"result_code":"success","data":{"hvac_status":{"air_conditioner_on":true}}}"""))
            }
            assertControlError(409, "vehicle_action_unverified") {
                runBlocking {
                    client.execute(ActionInput(action = "ac-off", confirmation = "STOP AC"))
                }
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parsesOnvoSnapshotAndSharedStation60And85KwhPacks() {
        val statusJson = LocalBackendJson.parseToJsonElement(
            """{
                "result_code": "success",
                "data": {
                    "vehicle_id": "onvo-veh-1",
                    "position_status": {"latitude": 31.2304, "longitude": 121.4737, "sample_time": 1700000000000},
                    "soc_status": {"soc": 86.5, "remaining_range": 475.0, "remaining_actual_range": 254.0},
                    "exterior_status": {"mileage": 20528},
                    "hvac_status": {"temperature": 2.8, "outside_temperature": -13.4}
                }
            }"""
        ).jsonObject
        val snap = NioVehicleClient.extractSnapshot(statusJson)
        assertNotNull(snap)
        assertEquals("onvo-veh-1", snap!!.vehicleId)
        assertEquals(86.5, snap.soc!!, 1e-6)
        assertEquals(20528.0, snap.mileage!!, 1e-6)

        val stationPayload = LocalBackendJson.parseToJsonElement(
            """{
                "name": "测试四代站",
                "location": "121.4737,31.2304",
                "battery": {
                    "battery_cap_level_sort_list": [
                        {"battery_list": [{"battery_id": "BAT000000005621", "slot_id": 1, "battery_cap_level": 1, "lower_case_desc": "(70/75kWh)", "progress": 100.0, "battery_occupied": 0}]},
                        {"battery_list": [{"battery_cap_level": 5, "slot_id": 2, "lower_case_desc": "(60kWh)", "progress": 100.0, "battery_occupied": 0}, {"battery_cap_level": 6, "slot_id": 3, "lower_case_desc": "(85kWh)", "progress": 95.0, "battery_occupied": 0}]}
                    ]
                }
            }"""
        ).jsonObject
        val bundle = NioStationClient.parseStationLiveBundle("PS-NIO-test", stationPayload, "fallback")
        assertEquals("测试四代站", bundle.response.stationName)
        assertEquals(31.2304, bundle.latitude!!, 1e-6)
        assertEquals(121.4737, bundle.longitude!!, 1e-6)
        assertEquals(3, bundle.response.batteryReadiness.size)
        assertEquals(listOf(75.0, 60.0, 85.0), bundle.response.batteryReadiness.map { it.capacityKwh })
        assertTrue(bundle.response.batteryReadiness.all { it.batteryId == null })
        assertEquals(1, bundle.response.available75Count)
    }

    private inline fun assertControlError(
        expectedHttp: Int,
        expectedCode: String,
        block: () -> Unit
    ) {
        try {
            block()
            throw AssertionError("Expected UpstreamApiException($expectedHttp, $expectedCode)")
        } catch (e: UpstreamApiException) {
            assertEquals(expectedHttp, e.httpStatus)
            assertEquals(expectedCode, e.errorCode)
        }
    }
}
