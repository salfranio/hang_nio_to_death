package com.shuto.happyvalley.niopowerswapassist.data

import android.content.Context
import com.shuto.happyvalley.niopowerswapassist.core.database.CachedPayloadDao
import com.shuto.happyvalley.niopowerswapassist.core.database.CachedPayloadEntity
import com.shuto.happyvalley.niopowerswapassist.core.database.SavedPoiDao
import com.shuto.happyvalley.niopowerswapassist.core.database.SavedPoiEntity
import com.shuto.happyvalley.niopowerswapassist.core.domain.BatteryReadinessMapper
import com.shuto.happyvalley.niopowerswapassist.core.domain.StationSnapshotUi
import com.shuto.happyvalley.niopowerswapassist.core.domain.VehicleControlAction
import com.shuto.happyvalley.niopowerswapassist.core.domain.VehicleDashboardMapper
import com.shuto.happyvalley.niopowerswapassist.core.domain.VehicleDashboardUi
import com.shuto.happyvalley.niopowerswapassist.core.network.ActionOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.ActiveServiceOrder
import com.shuto.happyvalley.niopowerswapassist.core.network.AvailableCouponsPage
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendApiClient
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendApiException
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendEventReconnectPolicy
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendEventStreamClient
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendEventStreamException
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendEventStreamStatus
import com.shuto.happyvalley.niopowerswapassist.core.network.BackendJson
import com.shuto.happyvalley.niopowerswapassist.core.network.CheckInOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.CreateSwapOrderOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.EnergyStats
import com.shuto.happyvalley.niopowerswapassist.core.network.NearbyStationResult
import com.shuto.happyvalley.niopowerswapassist.core.network.NioLoginResult
import com.shuto.happyvalley.niopowerswapassist.core.network.NioSmsChallenge
import com.shuto.happyvalley.niopowerswapassist.core.network.PlanRouteInput
import com.shuto.happyvalley.niopowerswapassist.core.network.PlanRouteOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.PollOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.SendRouteInput
import com.shuto.happyvalley.niopowerswapassist.core.network.SendRouteOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.SendRoutePoiInput
import com.shuto.happyvalley.niopowerswapassist.core.network.SendRouteSwitchOutcome
import com.shuto.happyvalley.niopowerswapassist.core.network.ServiceStatus
import com.shuto.happyvalley.niopowerswapassist.core.network.StationLiveResponse
import com.shuto.happyvalley.niopowerswapassist.core.network.StraightLineEnergyEstimate
import com.shuto.happyvalley.niopowerswapassist.core.network.StraightLineEnergyRequest
import com.shuto.happyvalley.niopowerswapassist.core.network.SwapEvent
import com.shuto.happyvalley.niopowerswapassist.core.network.SwapStation
import com.shuto.happyvalley.niopowerswapassist.core.network.SwapStationSearchResult
import com.shuto.happyvalley.niopowerswapassist.core.network.UpstreamVehicleStatusResponse
import com.shuto.happyvalley.niopowerswapassist.core.network.UpstreamWidgetInfoResponse
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleChargingSamplePage
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleChargingSession
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleProfile
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleSnapshot
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleStatusPayload
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleTripPage
import com.shuto.happyvalley.niopowerswapassist.core.network.VehicleTripTrack
import com.shuto.happyvalley.niopowerswapassist.core.security.BackendConfig
import com.shuto.happyvalley.niopowerswapassist.core.security.BackendConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

fun interface LiveTelemetryObserver {
    suspend fun onTelemetryUpdated(
        dashboard: VehicleDashboardUi?,
        activeOrders: List<ActiveServiceOrder>,
        station: StationSnapshotUi?
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class AppRepository(
    private val context: Context,
    val configStore: BackendConfigStore,
    val apiClient: BackendApiClient,
    private val streamClient: BackendEventStreamClient,
    private val cacheDao: CachedPayloadDao,
    private val savedPoiDao: SavedPoiDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _dashboard = MutableStateFlow<VehicleDashboardUi?>(null)
    val dashboard: StateFlow<VehicleDashboardUi?> = _dashboard.asStateFlow()

    private val _activeOrders = MutableStateFlow<List<ActiveServiceOrder>>(emptyList())
    val activeOrders: StateFlow<List<ActiveServiceOrder>> = _activeOrders.asStateFlow()

    private val _vehicleImageBytes = MutableStateFlow<ByteArray?>(null)
    val vehicleImageBytes: StateFlow<ByteArray?> = _vehicleImageBytes.asStateFlow()

    private val _activeStation = MutableStateFlow<StationSnapshotUi?>(null)
    val activeStation: StateFlow<StationSnapshotUi?> = _activeStation.asStateFlow()

    private val _savedStations = MutableStateFlow<List<SwapStation>>(emptyList())
    val savedStations: StateFlow<List<SwapStation>> = _savedStations.asStateFlow()

    private val _energyStats = MutableStateFlow<EnergyStats?>(null)
    val energyStats: StateFlow<EnergyStats?> = _energyStats.asStateFlow()

    private val _chargingCurrent = MutableStateFlow<VehicleChargingSamplePage?>(null)
    val chargingCurrent: StateFlow<VehicleChargingSamplePage?> = _chargingCurrent.asStateFlow()

    private val _vehicleHistory = MutableStateFlow<List<VehicleSnapshot>>(emptyList())
    val vehicleHistory: StateFlow<List<VehicleSnapshot>> = _vehicleHistory.asStateFlow()

    private val _serviceStatus = MutableStateFlow<ServiceStatus?>(null)
    val serviceStatus: StateFlow<ServiceStatus?> = _serviceStatus.asStateFlow()

    private val _sseStatus = MutableStateFlow(BackendEventStreamStatus.IDLE)
    val sseStatus: StateFlow<BackendEventStreamStatus> = _sseStatus.asStateFlow()

    private val _sseLastEventId = MutableStateFlow<String?>(null)
    val sseLastEventId: StateFlow<String?> = _sseLastEventId.asStateFlow()

    private val _sseLastEventName = MutableStateFlow<String?>(null)
    val sseLastEventName: StateFlow<String?> = _sseLastEventName.asStateFlow()

    private val _sseLastError = MutableStateFlow<String?>(null)
    val sseLastError: StateFlow<String?> = _sseLastError.asStateFlow()

    private val _lastSyncAtMs = MutableStateFlow<Long?>(null)
    val lastSyncAtMs: StateFlow<Long?> = _lastSyncAtMs.asStateFlow()

    private val _lastStationSyncAtMs = MutableStateFlow<Long?>(null)
    val lastStationSyncAtMs = _lastStationSyncAtMs.asStateFlow()
    private val _dataRevision = MutableStateFlow(0L)
    val dataRevision = _dataRevision.asStateFlow()
    private var activeOwner: String? = null
    private var vehicleId: String? = null
    private val notificationLock = Mutex()
    private val vehicleRequests = AtomicLong()
    private var lastAppliedRequest = 0L

    private var telemetryObserver: LiveTelemetryObserver? = null

    fun setLiveTelemetryObserver(observer: LiveTelemetryObserver) {
        telemetryObserver = observer
    }

    val savedPoisFlow: Flow<List<SavedPoiEntity>> = savedPoiDao.observeAll()

    // A random owner is persisted with the credentials. A missing/mismatched marker
    // also invalidates pre-upgrade rows and interrupted configuration switches.
    private suspend fun syncSourceLocked() {
        val config = configStore.currentConfig()
        val owner = if (config.isConfigured) "configured:" + config.sourceId else "unconfigured"
        if (activeOwner == owner) return
        if (decodeCache<String>(KEY_OWNER) != owner || !config.isConfigured) {
            invalidateLocked(owner)
        } else {
            vehicleId = decodeCache(KEY_VEHICLE_ID)
        }
        activeOwner = owner
    }

    private suspend fun invalidateLocked(owner: String) = withContext(NonCancellable) {
        vehicleId = null
        _dashboard.value = null
        _vehicleImageBytes.value = null
        _activeOrders.value = emptyList()
        _vehicleHistory.value = emptyList()
        _energyStats.value = null
        _chargingCurrent.value = null
        _activeStation.value = null
        _savedStations.value = emptyList()
        _serviceStatus.value = null
        _lastSyncAtMs.value = null
        _lastStationSyncAtMs.value = null
        _sseLastEventId.value = null
        _sseLastEventName.value = null
        _sseLastError.value = null
        if (owner != activeOwner) _sseStatus.value = BackendEventStreamStatus.IDLE
        if (activeOwner != null) _dataRevision.value++
        cacheDao.clearAll()
        withContext(Dispatchers.IO) {
            context.filesDir.listFiles { f -> f.name.startsWith("vehicle_img_") && f.name.endsWith(".bin") }
                ?.forEach { it.delete() }
        }
        saveCache(KEY_OWNER, owner)
        if (telemetryObserver != null) scope.launch { notifyTelemetry() }
        Unit
    }

    private suspend fun notifyTelemetry() = notificationLock.withLock {
        telemetryObserver?.onTelemetryUpdated(_dashboard.value, _activeOrders.value, _activeStation.value)
    }

    private suspend fun revision(): Long = configStore.sourceLock.withLock {
        syncSourceLocked()
        _dataRevision.value
    }

    // Keep network waits outside the lock. Recheck ownership before any state or disk write.
    private suspend fun <T> commit(expected: Long, block: suspend () -> T): T =
        configStore.sourceLock.withLock {
            syncSourceLocked()
            if (_dataRevision.value != expected) throw CancellationException("数据来源已切换")
            // A vehicle change can dispose the calling page during this commit.
            withContext(NonCancellable) { block() }
        }

    suspend fun loadCachedState() = withContext(Dispatchers.IO) {
        configStore.sourceLock.withLock {
            syncSourceLocked()
            val row = cacheDao.getByKey(KEY_VEHICLE_STATUS)
            val statusRes = row?.let {
                runCatching { BackendJson.decodeFromString<UpstreamVehicleStatusResponse>(it.jsonBody) }.getOrNull()
            }
            val widgetRes = decodeCache<UpstreamWidgetInfoResponse>(KEY_WIDGET_INFO)
            val profile = decodeCache<VehicleProfile>(KEY_VEHICLE_PROFILE)
            _dashboard.value = VehicleDashboardMapper.map(statusRes, widgetRes, profile)
            _lastSyncAtMs.value = row?.updatedAtMs?.takeIf { _dashboard.value != null }
            if (profile?.imageAvailable == true && !profile.imageSha256.isNullOrBlank()) {
                loadDiskCachedImage(profile.imageSha256)
            }
            decodeCache<List<ActiveServiceOrder>>(KEY_ACTIVE_ORDERS)?.let { _activeOrders.value = it }
            decodeCache<StationLiveResponse>(KEY_ACTIVE_STATION)?.let {
                _activeStation.value = BatteryReadinessMapper.toSnapshotUi(it)
                _lastStationSyncAtMs.value = cacheDao.getByKey(KEY_ACTIVE_STATION)?.updatedAtMs
            }
            decodeCache<List<SwapStation>>(KEY_SAVED_STATIONS)?.let { _savedStations.value = it }
            decodeCache<EnergyStats>(KEY_ENERGY_STATS)?.let { _energyStats.value = it }
            decodeCache<List<VehicleSnapshot>>(KEY_VEHICLE_HISTORY)?.let { _vehicleHistory.value = it }
        }
    }

    fun startRealtimeCoordinator(isForegroundFlow: StateFlow<Boolean>) {
        // Watch credential changes independently of a potentially blocked SSE reader.
        scope.launch { configStore.configFlow.collect { revision() } }
        scope.launch {
            loadCachedState()
            combine(configStore.configFlow, isForegroundFlow) { config, fg ->
                config to fg
            }.distinctUntilChanged().collectLatest { (config, isForeground) ->
                if (!config.isConfigured) {
                    _sseStatus.value = BackendEventStreamStatus.IDLE
                    _sseLastError.value = null
                    return@collectLatest
                }
                if (!isForeground) {
                    _sseStatus.value = BackendEventStreamStatus.PAUSED_BACKGROUND
                    return@collectLatest
                }
                // Warm refresh immediately on foreground / config activation
                runCatching { refreshVehicleAndOrders() }
                if (config == configStore.currentConfig()) runSseLoop(config)
            }
        }
    }

    private suspend fun runSseLoop(config: BackendConfig) {
        var attempt = 0
        var lastRetryMs: Int? = null
        while (currentCoroutineContext().isActive) {
            if (attempt == 0) {
                _sseStatus.value = BackendEventStreamStatus.CONNECTING
                _sseLastError.value = null
            } else {
                _sseStatus.value = BackendEventStreamStatus.RECONNECTING
            }
            try {
                streamClient.streamEvents(config, _sseLastEventId.value).collect { event ->
                    if (config != configStore.currentConfig()) return@collect
                    attempt = 0
                    _sseStatus.value = BackendEventStreamStatus.CONNECTED
                    _sseLastError.value = null
                    lastRetryMs = event.retryMilliseconds ?: lastRetryMs
                    if (!event.id.isNullOrBlank()) _sseLastEventId.value = event.id
                    _sseLastEventName.value = event.name
                    when (event.name) {
                        "ready", "resync" -> {
                            runCatching { refreshVehicleAndOrders() }
                            runCatching { refreshCurrentStation() }
                        }
                        "vehicle_changed" -> {
                            runCatching { refreshVehicleAndOrders() }
                            if (_dashboard.value?.isCharging == true) {
                                runCatching { refreshCurrentCharging() }
                            }
                        }
                        "active_orders_changed" -> {
                            runCatching { refreshActiveOrdersOnly() }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendEventStreamException.Unauthorized) {
                _sseStatus.value = BackendEventStreamStatus.AUTHENTICATION_FAILED
                _sseLastError.value = e.message
                return
            } catch (e: Throwable) {
                _sseStatus.value = BackendEventStreamStatus.RECONNECTING
                _sseLastError.value = e.message ?: "实时流断开"
                val delayMs = BackendEventReconnectPolicy.delayMillis(
                    attempt = attempt,
                    serverRetryMilliseconds = lastRetryMs,
                    jitter = Random.nextDouble(0.8, 1.2)
                )
                attempt++
                delay(delayMs)
            }
        }
    }

    suspend fun testConnection(): Pair<String, ServiceStatus> = coroutineScope {
        val expected = revision()
        val health = apiClient.getHealth()
        val status = apiClient.getServiceStatus()
        commit(expected) { _serviceStatus.value = status }
        health.status to status
    }

    suspend fun triggerPoll(): PollOutcome {
        val outcome = apiClient.triggerPoll()
        runCatching { refreshVehicleAndOrders() }
        return outcome
    }

    suspend fun sendSmsChallenge(mobile: String): NioSmsChallenge =
        apiClient.sendSmsChallenge(mobile)

    suspend fun loginWithCode(challengeId: String, verificationCode: String): NioLoginResult {
        val result = apiClient.loginWithCode(challengeId, verificationCode)
        runCatching { refreshVehicleAndOrders() }
        return result
    }

    // Empty status sections and sampling timestamps alone are not vehicle readings.
    private fun VehicleStatusPayload.hasTelemetry() =
        connectionStatus?.connected != null || doorStatus?.vehicleLockStatus != null ||
            exteriorStatus?.run { mileage != null || vehicleState != null } == true ||
            positionStatus?.run { latitude != null && longitude != null } == true ||
            hvacStatus?.run { temperature != null || outsideTemperature != null } == true ||
            socStatus?.run {
                soc != null || remainingRange != null || remainingActualRange != null ||
                    chargeState != null || chargingCurrent != null || chargingPower != null ||
                    chargingVoltage != null || maxSoc != null || maxSocEnabled != null
            } == true || specialStatus?.run {
                swapping != null || repairing != null || repaired != null || vehlRepaired != null ||
                    fotaStatus != null || fota != null || svt != null || vehlSvt != null ||
                    preparingCountdownSeconds != null
            } == true

    suspend fun refreshVehicleAndOrders(): VehicleDashboardUi? = coroutineScope {
        val request = vehicleRequests.incrementAndGet()
        val expected = revision()
        val statusDeferred = async { apiClient.getVehicleStatus() }
        val widgetDeferred = async { runCatching { apiClient.getWidgetInfoOrNull() }.getOrNull() }
        val profileDeferred = async { runCatching { apiClient.getVehicleProfile() }.getOrNull() }
        val ordersDeferred = async { runCatching { apiClient.getActiveOrders().items }.getOrNull() }
        val historyDeferred = async { runCatching { apiClient.getVehicleHistory(limit = 160).items }.getOrNull() }

        val statusRes = statusDeferred.await()
        val widget = widgetDeferred.await()
        val fetchedProfile = profileDeferred.await()
        val fetchedOrders = ordersDeferred.await()
        val history = historyDeferred.await()
        val primary = statusRes.data
        val fallback = widget?.data?.status
        val id = primary?.vehicleId?.takeIf { it.isNotBlank() }
            ?: fallback?.vehicleId?.takeIf { it.isNotBlank() }
            ?: fetchedProfile?.vehicleId?.takeIf { it.isNotBlank() }
        val widgetRes = widget?.takeIf { fallback?.vehicleId.isNullOrBlank() || fallback?.vehicleId == id }
        val valid = primary?.hasTelemetry() == true || widgetRes?.data?.status?.hasTelemetry() == true
        val (ui, current) = commit(expected) {
            if (request < lastAppliedRequest) return@commit null
            if (vehicleId != null && id != vehicleId) {
                if (id == null) return@commit null
                configStore.setSelectedStationId("")
                invalidateLocked(checkNotNull(activeOwner))
            }
            if (!valid) return@commit null
            if (id != null && vehicleId != id) {
                saveCache(KEY_VEHICLE_ID, id)
                vehicleId = id
            }
            val profile = (fetchedProfile ?: decodeCache<VehicleProfile>(KEY_VEHICLE_PROFILE))
                ?.takeIf { id != null && it.vehicleId == id }
            val orders = fetchedOrders ?: _activeOrders.value
            val mapped = checkNotNull(VehicleDashboardMapper.map(statusRes, widgetRes, profile))
            val now = System.currentTimeMillis()
            saveCache(KEY_VEHICLE_STATUS, statusRes, now)
            saveCache(KEY_WIDGET_INFO, widgetRes)
            saveCache(KEY_VEHICLE_PROFILE, profile)
            saveCache(KEY_ACTIVE_ORDERS, orders)
            if (history != null) {
                val matching = history.filter { it.vehicleId == id }
                saveCache(KEY_VEHICLE_HISTORY, matching)
                _vehicleHistory.value = matching
            }
            if (!mapped.imageAvailable || mapped.imageSha256 != _dashboard.value?.imageSha256) {
                _vehicleImageBytes.value = null
            }
            lastAppliedRequest = request
            _dashboard.value = mapped
            _activeOrders.value = orders
            _lastSyncAtMs.value = now
            mapped to _dataRevision.value
        } ?: return@coroutineScope null
        if (ui.imageAvailable) ensureVehicleImageCached(ui.imageSha256, current)
        if (ui.isCharging && current == _dataRevision.value) runCatching { refreshCurrentCharging() }
        notifyTelemetry()
        ui
    }

    private suspend fun refreshActiveOrdersOnly() {
        val expected = revision()
        val orders = apiClient.getActiveOrders().items
        commit(expected) {
            _activeOrders.value = orders
            saveCache(KEY_ACTIVE_ORDERS, orders)
        }
        notifyTelemetry()
    }

    suspend fun refreshCurrentStation(): StationSnapshotUi = loadStation(null)

    suspend fun selectNearestStation(): StationSnapshotUi = loadStation("")

    suspend fun selectStationById(stationId: String): StationSnapshotUi = loadStation(stationId)

    private suspend fun loadStation(selection: String?): StationSnapshotUi {
        val expected = revision()
        val selectedId = selection ?: configStore.currentPreferences().selectedStationId
        val response = if (selectedId.isBlank()) {
            apiClient.getNearestStationLive()
        } else {
            apiClient.getStationLive(selectedId)
        }
        val ui = BatteryReadinessMapper.toSnapshotUi(response)
        commit(expected) {
            if (selection != null) configStore.setSelectedStationId(selection)
            val now = System.currentTimeMillis()
            saveCache(KEY_ACTIVE_STATION, response, now)
            _activeStation.value = ui
            _lastStationSyncAtMs.value = now
        }
        notifyTelemetry()
        return ui
    }

    suspend fun loadSavedStations(query: String? = null): List<SwapStation> {
        val expected = revision()
        val list = apiClient.getStations(limit = 100, offset = 0, query = query).items
        if (query.isNullOrBlank()) commit(expected) {
            _savedStations.value = list
            saveCache(KEY_SAVED_STATIONS, list)
        }
        return list
    }

    suspend fun searchStations(name: String): SwapStationSearchResult = apiClient.searchStations(name)

    suspend fun loadNearbyStations(latitude: Double, longitude: Double): NearbyStationResult =
        apiClient.getNearbyStations(latitude, longitude)

    suspend fun estimateStraightLineEnergy(
        stationId: String,
        vehicleLat: Double,
        vehicleLon: Double,
        stationLat: Double? = null,
        stationLon: Double? = null
    ): StraightLineEnergyEstimate = apiClient.getStraightLineEnergy(
        stationId = stationId,
        input = StraightLineEnergyRequest(
            latitude = vehicleLat,
            longitude = vehicleLon,
            stationLatitude = stationLat,
            stationLongitude = stationLon
        )
    )

    suspend fun refreshEnergyStats(fromIso: String, toIso: String): EnergyStats {
        val expected = revision()
        val stats = apiClient.getEnergyStats(fromIso, toIso)
        commit(expected) {
            _energyStats.value = stats
            saveCache(KEY_ENERGY_STATS, stats)
        }
        return stats
    }

    suspend fun refreshCurrentCharging(): VehicleChargingSamplePage {
        val expected = revision()
        val page = apiClient.getCurrentCharging()
        return commit(expected) {
            val matching = page.copy(items = page.items.filter { it.vehicleId.isBlank() || it.vehicleId == vehicleId })
            _chargingCurrent.value = matching
            matching
        }
    }

    suspend fun getChargingSessions(limit: Int = 50): List<VehicleChargingSession> =
        apiClient.getChargingSessions(limit).items

    suspend fun getChargingSessionSamples(sessionId: String): VehicleChargingSamplePage =
        apiClient.getChargingSessionSamples(sessionId)

    suspend fun getTrips(count: Int = 20, queryTime: Long? = null): VehicleTripPage =
        apiClient.getTrips(count, queryTime)

    suspend fun getTripTrack(journeyId: String): VehicleTripTrack =
        apiClient.getTripTrack(journeyId)

    suspend fun getSwaps(limit: Int = 100, offset: Int = 0): List<SwapEvent> =
        apiClient.getSwaps(limit, offset).items

    suspend fun getSwapDetail(id: String): SwapEvent =
        apiClient.getSwapDetail(id)

    suspend fun getAvailableCoupons(): AvailableCouponsPage =
        apiClient.getAvailableCoupons(limit = 50, offset = 0)

    suspend fun checkInOnce(): CheckInOutcome = apiClient.checkInOnce()

    suspend fun executeVehicleAction(
        action: VehicleControlAction,
        expandMirrors: Boolean = false,
        temperatureCelsius: Double? = null,
        recirculation: Int? = null
    ): ActionOutcome {
        val input = VehicleControlAction.buildActionInput(
            action = action,
            expandMirrors = expandMirrors,
            acTemperatureCelsius = temperatureCelsius,
            acRecirculation = recirculation
        )
        val outcome = apiClient.executeVehicleAction(input)
        runCatching { refreshVehicleAndOrders() }
        return outcome
    }

    suspend fun createSwapOrder(stationId: String): CreateSwapOrderOutcome {
        val outcome = apiClient.createSwapOrder(stationId)
        runCatching { refreshActiveOrdersOnly() }
        return outcome
    }

    suspend fun getSendRouteSwitch(): SendRouteSwitchOutcome = apiClient.getSendRouteSwitch()

    suspend fun planRoute(pois: List<SendRoutePoiInput>, includeChargeStops: Boolean): PlanRouteOutcome =
        apiClient.planRoute(PlanRouteInput(poiList = pois, includeChargeStops = includeChargeStops))

    suspend fun sendRoute(input: SendRouteInput): SendRouteOutcome = apiClient.sendRouteToVehicle(input)

    suspend fun confirmSendRoute(token: String, btnAction: Int): SendRouteOutcome =
        apiClient.confirmSendRoute(token, btnAction)

    suspend fun saveFavoritePoi(entity: SavedPoiEntity) = savedPoiDao.upsert(entity)

    suspend fun deleteFavoritePoi(id: String) = savedPoiDao.deleteById(id)

    private fun imageCacheFile(sha256: String?): File {
        val safeKey = sha256?.filter { it.isLetterOrDigit() }?.take(32)?.ifBlank { null } ?: "default"
        return File(context.filesDir, "vehicle_img_$safeKey.bin")
    }

    private fun loadDiskCachedImage(sha256: String?) {
        val file = imageCacheFile(sha256)
        if (file.exists() && file.length() > 0) {
            runCatching { file.readBytes() }.getOrNull()?.let { _vehicleImageBytes.value = it }
        }
    }

    private suspend fun ensureVehicleImageCached(sha256: String?, expected: Long) = withContext(Dispatchers.IO) {
        val target = imageCacheFile(sha256)
        val cached = if (sha256.isNullOrBlank()) null else runCatching { target.readBytes() }.getOrNull()
        val bytes = cached?.takeIf { it.isNotEmpty() }
            ?: runCatching { apiClient.getVehicleImageBytes() }.getOrNull() ?: return@withContext
        if (bytes.isEmpty()) return@withContext
        commit(expected) {
            if (_dashboard.value?.imageSha256 != sha256 || _dashboard.value?.imageAvailable != true) return@commit
            if (cached !== bytes && !sha256.isNullOrBlank()) {
                context.filesDir.listFiles { f -> f.name.startsWith("vehicle_img_") && f.name.endsWith(".bin") }
                    ?.forEach { if (it.name != target.name) it.delete() }
                runCatching { target.writeBytes(bytes) }
            }
            _vehicleImageBytes.value = bytes
        }
    }

    private suspend inline fun <reified T> saveCache(key: String, value: T, at: Long = System.currentTimeMillis()) {
        val json = runCatching { BackendJson.encodeToString(value) }.getOrNull() ?: return
        cacheDao.upsert(CachedPayloadEntity(key, json, at))
    }

    private suspend inline fun <reified T> decodeCache(key: String): T? {
        val raw = cacheDao.getByKey(key)?.jsonBody ?: return null
        return runCatching { BackendJson.decodeFromString<T>(raw) }.getOrNull()
    }

    companion object {
        private const val KEY_OWNER = "cache_owner"
        private const val KEY_VEHICLE_ID = "cache_vehicle"
        private const val KEY_VEHICLE_STATUS = "vehicle_status"
        private const val KEY_WIDGET_INFO = "widget_info"
        private const val KEY_VEHICLE_PROFILE = "vehicle_profile"
        private const val KEY_ACTIVE_ORDERS = "active_orders"
        private const val KEY_ACTIVE_STATION = "active_station"
        private const val KEY_SAVED_STATIONS = "saved_stations"
        private const val KEY_ENERGY_STATS = "energy_stats"
        private const val KEY_VEHICLE_HISTORY = "vehicle_history"
    }
}
