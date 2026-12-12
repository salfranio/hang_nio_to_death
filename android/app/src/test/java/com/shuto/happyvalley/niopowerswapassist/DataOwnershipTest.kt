package com.shuto.happyvalley.niopowerswapassist

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.lifecycle.viewModelScope
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import com.shuto.happyvalley.niopowerswapassist.core.database.*
import com.shuto.happyvalley.niopowerswapassist.core.network.*
import com.shuto.happyvalley.niopowerswapassist.core.security.BackendConfigStore
import com.shuto.happyvalley.niopowerswapassist.core.security.SecretCipher
import com.shuto.happyvalley.niopowerswapassist.data.AppRepository
import com.shuto.happyvalley.niopowerswapassist.feature.insights.InsightsViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DataOwnershipTest {
    @get:Rule val files = TemporaryFolder()
    private val storeJob = SupervisorJob()

    private val context = object : ContextWrapper(null) {
        override fun getFilesDir(): File = files.root
        override fun getApplicationContext(): Context = this
    }
    // Android FileStorage uses File.renameTo, which cannot replace an existing file
    // on Windows. Use the same preference format and Okio's atomic replace on the JVM.
    private val config by lazy {
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) {
                File(files.root, "test.preferences_pb").toOkioPath()
            },
            scope = CoroutineScope(storeJob + Dispatchers.IO)
        )
        BackendConfigStore(store, object : SecretCipher {
            override fun encrypt(plainText: String) = plainText
            override fun decrypt(cipherText: String) = cipherText
        })
    }
    private val rows = ConcurrentHashMap<String, CachedPayloadEntity>()
    private val cache = object : CachedPayloadDao {
        override suspend fun getByKey(key: String) = rows[key]
        override fun observeByKey(key: String) = flowOf(rows[key])
        override suspend fun upsert(entity: CachedPayloadEntity) { rows[entity.cacheKey] = entity }
        override suspend fun clearAll() = rows.clear()
    }
    private val pois = object : SavedPoiDao {
        override fun observeAll() = flowOf(emptyList<SavedPoiEntity>())
        override suspend fun upsert(entity: SavedPoiEntity) = error("Unexpected POI change")
        override suspend fun deleteById(id: String) = error("Unexpected POI deletion")
    }
    private fun repository() = AppRepository(
        context, config, BackendApiClient(configProvider = { config.currentConfig() }),
        BackendEventStreamClient(), cache, pois
    )
    private val repo by lazy { repository() }
    private val server = MockWebServer()
    private val key = "a".repeat(32)
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @Volatile private var slowPath = ""
    @Volatile private var vehicle = "A"
    @Volatile private var failSlow = false
    @Volatile private var statusOverride: String? = null
    @Volatile private var historyOverride: String? = null
    @Volatile private var withImage = false

    @Before fun setup() {
        Dispatchers.setMain(main)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.substringAfter("/api/v1/")
                val id = vehicle
                if (path == "events") {
                    started.countDown()
                    return MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: ready\ndata: {}\n\n")
                        .setBodyDelay(4, TimeUnit.SECONDS)
                }
                if (path == slowPath) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    if (failSlow) return MockResponse().setResponseCode(500)
                }
                val json = when (path) {
                    "vehicle/status" -> statusOverride ?: if (id.isEmpty()) """{"data":{}}""" else
                        """{"data":{"vehicle_id":"$id","connection_status":{"connected":true}}}"""
                    "vehicle/profile" -> if (id == "A" && withImage)
                        """{"vehicle_id":"A","image_available":true,"image_sha256":"abc"}"""
                        else if (id == "A") """{"vehicle_id":"A","display_name":"Car A"}"""
                        else return MockResponse().setResponseCode(503)
                    "vehicle/image" -> return MockResponse().setBody("image A")
                    "vehicle/history" -> historyOverride ?: """{"items":[{"vehicle_id":"A"}]}"""
                    "stations/nearest" -> """{"station_id":"station-A"}"""
                    "vehicle/trips/missing/track" -> return MockResponse().setResponseCode(404)
                        .setBody("""{"error":"trip_track_not_found"}""")
                    "vehicle/trips/B/track" -> """{"journey_id":"B","points":[{}]}"""
                    "vehicle/trips/A/track", "vehicle/trips/wrong/track" ->
                        """{"journey_id":"A","points":[{}]}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setBody(json)
            }
        }
        server.start()
        runBlocking {
            config.saveBackendConfig(server.url("/").toString(), key, "").getOrThrow()
            config.setSelectedStationId("")
        }
    }

    @After fun teardown() {
        release.countDown()
        server.shutdown()
        runBlocking { storeJob.cancelAndJoin() }
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun cancelledStreamReleasesBlockedReadBeforeNextSource() = runBlocking {
        val client = BackendEventStreamClient()
        val job = launch(Dispatchers.Default) {
            client.streamEvents(config.currentConfig(), null).collect()
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(withTimeoutOrNull(1500) { job.cancelAndJoin(); true } == true)
            assertEquals(1, server.requestCount)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun changedKeyInvalidatesCacheEvenAfterProcessRestart() = runBlocking {
        repo.refreshVehicleAndOrders()
        config.setSelectedStationId("station-A")
        config.setPreferredBatteryType("85")
        config.saveBackendConfig(server.url("/").toString(), "b".repeat(32), "").getOrThrow()
        val restarted = repository()
        restarted.loadCachedState()
        assertNull(restarted.dashboard.value)
        assertTrue(restarted.vehicleHistory.value.isEmpty())
        assertEquals("", config.currentPreferences().selectedStationId)
        assertEquals("85", config.currentPreferences().preferredBatteryType)
    }

    @Test fun controlKeyOnlyPreservesVehicleAndOriginalTime() = runBlocking {
        repo.refreshVehicleAndOrders()
        val sync = repo.lastSyncAtMs.value
        assertNotNull(sync)
        config.saveBackendConfig(server.url("/").toString(), key, "c".repeat(32)).getOrThrow()
        val restarted = repository()
        restarted.loadCachedState()
        assertEquals("A", restarted.dashboard.value?.vehicleId)
        assertEquals(sync, restarted.lastSyncAtMs.value)
    }

    @Test fun switchingVehicleDoesNotReuseOldProfileOrHistory() = runBlocking {
        repo.refreshVehicleAndOrders()
        repo.refreshCurrentStation()
        vehicle = "B"
        repo.refreshVehicleAndOrders()
        assertEquals("B", repo.dashboard.value?.vehicleId)
        assertNull(repo.activeStation.value)
        assertTrue(repo.vehicleHistory.value.isEmpty())
        assertFalse(rows.values.any { it.jsonBody.contains("Car A") })
    }

    @Test fun oldResponseCannotOverwriteNewTenant() = runBlocking {
        slowPath = "vehicle/status"
        val old = async(Dispatchers.IO) { runCatching { repo.refreshVehicleAndOrders() } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            slowPath = ""
            config.saveBackendConfig(server.url("/t/new").toString(), key, "").getOrThrow()
            vehicle = "B"
            repo.refreshVehicleAndOrders()
        } finally {
            release.countDown()
        }
        old.await()
        assertEquals("B", repo.dashboard.value?.vehicleId)
        val restarted = repository()
        restarted.loadCachedState()
        assertEquals("B", restarted.dashboard.value?.vehicleId)
    }

    @Test fun clearConfigurationRemovesBusinessDataAndSelection() = runBlocking {
        repo.refreshVehicleAndOrders()
        repo.refreshCurrentStation()
        config.setSelectedStationId("station-A")
        config.clearBackendConfig()
        repo.loadCachedState()
        assertNull(repo.dashboard.value)
        assertNull(repo.activeStation.value)
        assertNull(repo.lastSyncAtMs.value)
        assertEquals("", config.currentPreferences().selectedStationId)
        assertTrue(rows.values.none { it.jsonBody.contains("Car A") })
    }

    @Test fun repeatedSavePreservesSelectionAndStationClock() = runBlocking {
        repo.refreshCurrentStation()
        val stationSync = repo.lastStationSyncAtMs.value
        assertNotNull(stationSync)
        config.setSelectedStationId("station-A")
        config.saveBackendConfig(server.url("/").toString(), key, "").getOrThrow()
        val restarted = repository()
        restarted.loadCachedState()
        assertEquals("station-A", restarted.activeStation.value?.stationId)
        assertEquals("station-A", config.currentPreferences().selectedStationId)
        assertEquals(stationSync, restarted.lastStationSyncAtMs.value)
        assertNull(restarted.lastSyncAtMs.value)
    }

    @Test fun slowerFirstVehicleReadCannotUndoNewerVehicle() = runBlocking {
        slowPath = "vehicle/status"
        val old = async(Dispatchers.IO) { runCatching { repo.refreshVehicleAndOrders() } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            slowPath = ""
            vehicle = "B"
            repo.refreshVehicleAndOrders()
        } finally {
            release.countDown()
        }
        old.await()
        assertEquals("B", repo.dashboard.value?.vehicleId)
    }

    @Test fun lateStationCannotRepopulateCacheAfterVehicleSwitch() = runBlocking {
        repo.refreshVehicleAndOrders()
        slowPath = "stations/nearest"
        val station = async(Dispatchers.IO) { runCatching { repo.refreshCurrentStation() } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            vehicle = "B"
            repo.refreshVehicleAndOrders()
        } finally {
            release.countDown()
        }
        station.await()
        assertNull(repo.activeStation.value)
        assertNull(repo.lastStationSyncAtMs.value)
        val restarted = repository()
        restarted.loadCachedState()
        assertNull(restarted.activeStation.value)
    }

    @Test fun stationDoesNotAdvanceVehicleTime() = runBlocking {
        repo.refreshCurrentStation()
        assertNotNull(repo.activeStation.value)
        assertNotNull(repo.lastStationSyncAtMs.value)
        assertNull(repo.lastSyncAtMs.value)
        repo.refreshVehicleAndOrders()
        val sync = repo.lastSyncAtMs.value
        assertNotNull(sync)
        repo.refreshCurrentStation()
        assertEquals(sync, repo.lastSyncAtMs.value)
    }

    @Test fun emptyVehicleCannotAdvanceVehicleTime() = runBlocking {
        vehicle = ""
        runCatching { repo.refreshVehicleAndOrders() }
        assertNull(repo.lastSyncAtMs.value)
    }

    @Test fun failedRefreshRetainsPreviousVehicleTime() = runBlocking {
        repo.refreshVehicleAndOrders()
        val sync = repo.lastSyncAtMs.value
        assertNotNull(sync)
        slowPath = "vehicle/status"
        failSlow = true
        release.countDown()
        assertTrue(runCatching { repo.refreshVehicleAndOrders() }.isFailure)
        assertEquals(sync, repo.lastSyncAtMs.value)
    }

    @Test fun emptyNestedPayloadIsNotFreshTelemetry() = runBlocking {
        statusOverride = """{"data":{"vehicle_id":"A","soc_status":{},"connection_status":{}}}"""
        assertNull(repo.refreshVehicleAndOrders())
        assertNull(repo.lastSyncAtMs.value)
        assertNull(repo.dashboard.value)
    }

    @Test fun zeroSocAndDisconnectedAreValidReadings() = runBlocking {
        statusOverride = """{"data":{"vehicle_id":"A","soc_status":{"soc":0}}}"""
        assertNotNull(repo.refreshVehicleAndOrders())
        statusOverride = """{"data":{"vehicle_id":"A","connection_status":{"connected":false}}}"""
        assertNotNull(repo.refreshVehicleAndOrders())
    }

    @Test fun switchingVehicleDropsUnattributedHistoryAndOldImage() = runBlocking {
        withImage = true
        repo.refreshVehicleAndOrders()
        assertArrayEquals("image A".toByteArray(), repo.vehicleImageBytes.value)
        vehicle = "B"
        historyOverride = """{"items":[{"soc":23},{"vehicle_id":"A"},{"vehicle_id":"B","soc":68}]}"""
        repo.refreshVehicleAndOrders()
        assertNull(repo.vehicleImageBytes.value)
        assertEquals(listOf("B"), repo.vehicleHistory.value.map { it.vehicleId })
        val restarted = repository()
        restarted.loadCachedState()
        assertNull(restarted.vehicleImageBytes.value)
        assertEquals(listOf("B"), restarted.vehicleHistory.value.map { it.vehicleId })
    }

    private fun checkTrack(request: String, fail: Boolean = false, previous: String = "A") = runBlocking {
        val vm = InsightsViewModel(repo)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiState.collect() }
        try {
            withTimeout(8_000) {
                vm.uiState.first { it.isConfigured }
                val persistentJobs = vm.viewModelScope.coroutineContext.job.children.toSet()
                if (request == "B") {
                    slowPath = "vehicle/trips/$previous/track"
                    failSlow = fail
                    withContext(main) { vm.loadTripTrack(previous) }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    slowPath = ""
                }
                withContext(main) { vm.loadTripTrack(request) }
                val state = vm.uiState.first {
                    !it.isLoadingTrack && (it.selectedTripTrack != null || it.errorMessage != null || it.tripTrackNotFound)
                }
                if (request == "B") {
                    assertEquals("B", state.selectedTripTrack?.journeyId)
                    release.countDown()
                    // Wait for both network jobs, including the deliberately late reply.
                    vm.viewModelScope.coroutineContext.job.children.filterNot { it in persistentJobs }
                        .toList().joinAll()
                    withContext(main) { yield() }
                    assertEquals("B", vm.uiState.value.selectedTripTrack?.journeyId)
                    assertNull(vm.uiState.value.errorMessage)
                } else {
                    assertNull(state.selectedTripTrack)
                    if (request == "missing") assertTrue(state.tripTrackNotFound)
                    else assertNotNull(state.errorMessage)
                }
            }
        } finally {
            release.countDown()
            observer.cancelAndJoin()
            vm.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun mismatchedTrackIsRejected() = checkTrack("wrong")
    @Test fun missingTrackStillUsesEndpoints() = checkTrack("missing")
    @Test fun lateTrackSuccessDoesNotReplaceCurrentTrip() = checkTrack("B")
    @Test fun lateTrackFailureDoesNotReplaceCurrentTrip() = checkTrack("B", fail = true)
    @Test fun retrySameTripIgnoresOldError() = checkTrack("B", fail = true, previous = "B")
}
