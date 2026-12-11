package com.shuto.happyvalley.niolocalbackend.server

import com.shuto.happyvalley.niolocalbackend.model.DownloadedImage
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import com.shuto.happyvalley.niolocalbackend.model.NearbyStation
import com.shuto.happyvalley.niolocalbackend.model.PollRunSummary
import com.shuto.happyvalley.niolocalbackend.model.StationLiveBundle
import com.shuto.happyvalley.niolocalbackend.model.SwapStation
import com.shuto.happyvalley.niolocalbackend.model.SwapStationSearchItem
import com.shuto.happyvalley.niolocalbackend.model.TripEnergyCacheStateDto
import com.shuto.happyvalley.niolocalbackend.model.TripEnergySummaryDto
import com.shuto.happyvalley.niolocalbackend.model.VehicleProfile
import com.shuto.happyvalley.niolocalbackend.model.VehicleSnapshot
import com.shuto.happyvalley.niolocalbackend.model.VehicleTrip
import com.shuto.happyvalley.niolocalbackend.model.VehicleTripTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

@Serializable
private data class PersistedLocalState(
    val stations: List<SwapStation> = emptyList(),
    val selectedStationId: String? = null,
    val lastPoll: PollRunSummary? = null,
    val vehicleProfile: VehicleProfile? = null,
    val vehicleImageContentType: String? = null,
    val vehicleImageSha256: String? = null,
    val vehicleImageFetchedAt: String? = null
)

data class CachedVehicleImageMeta(
    val imageUrl: String?,
    val hasImageBytes: Boolean,
    val contentType: String?,
    val sha256: String?,
    val fetchedAt: String?
)

/**
 * Thread-safe in-memory and disk-backed store for non-secret local runtime state.
 * Never persists tokens, API keys, PINs, signing salts, or PEM credentials.
 */
class LocalStateStore(
    private val stateDir: File? = null,
    private val maxSnapshots: Int = 500
) {
    private val lock = Any()
    private val snapshots = ArrayDeque<VehicleSnapshot>(maxSnapshots.coerceAtLeast(1))
    private var lastVehicleData: JsonElement? = null

    private val stations = LinkedHashMap<String, SwapStation>()
    private var selectedStationId: String? = null
    private var lastPollSummary: PollRunSummary? = null

    private var cachedProfile: VehicleProfile? = null
    private var cachedImageBytes: ByteArray? = null
    private var cachedImageContentType: String? = null
    private var cachedImageSha256: String? = null
    private var cachedImageFetchedAt: String? = null

    private val cachedTrips = LinkedHashMap<String, VehicleTrip>()
    private val cachedTracks = LinkedHashMap<String, VehicleTripTrack>()

    private val _cachedStationCount = MutableStateFlow(0)
    val cachedStationCount: StateFlow<Int> = _cachedStationCount.asStateFlow()

    init {
        loadFromDisk()
    }

    fun recordVehicleStatus(rawStatus: JsonObject, snapshot: VehicleSnapshot?): Boolean {
        val newData = rawStatus["data"]
        synchronized(lock) {
            val changed = lastVehicleData == null || (newData != null && newData != lastVehicleData)
            if (newData != null) {
                lastVehicleData = newData
            }
            if (snapshot != null) {
                val previous = snapshots.lastOrNull()
                if (previous == null || previous != snapshot) {
                    if (previous != null &&
                        previous.vehicleId == snapshot.vehicleId &&
                        previous.sampledAt == snapshot.sampledAt
                    ) {
                        snapshots.removeLast()
                    }
                    snapshots.addLast(snapshot)
                    while (snapshots.size > maxSnapshots.coerceAtLeast(1)) {
                        snapshots.removeFirst()
                    }
                }
            }
            return changed
        }
    }

    fun listVehicleSnapshots(limit: Int): List<VehicleSnapshot> {
        val safeLimit = limit.coerceIn(1, 2000)
        synchronized(lock) {
            return snapshots.asReversed().take(safeLimit)
        }
    }

    fun latestVehicleSnapshot(): VehicleSnapshot? = synchronized(lock) {
        snapshots.lastOrNull()
    }

    fun snapshotCount(): Int = synchronized(lock) { snapshots.size }

    fun getVehicleProfile(vehicleId: String): VehicleProfile? = synchronized(lock) {
        val profile = cachedProfile ?: return@synchronized null
        if (profile.vehicleId != vehicleId.trim()) return@synchronized null
        val bytesAvailable = cachedImageBytes?.isNotEmpty() == true
        profile.copy(
            imageAvailable = bytesAvailable && profile.imageAvailable,
            imageSha256 = profile.imageSha256 ?: cachedImageSha256,
            imageFetchedAt = profile.imageFetchedAt ?: cachedImageFetchedAt
        )
    }

    fun getCachedVehicleImageMeta(vehicleId: String): CachedVehicleImageMeta = synchronized(lock) {
        val profile = cachedProfile?.takeIf { it.vehicleId == vehicleId.trim() }
        if (profile == null) {
            CachedVehicleImageMeta(
                imageUrl = null,
                hasImageBytes = false,
                contentType = null,
                sha256 = null,
                fetchedAt = null
            )
        } else {
            CachedVehicleImageMeta(
                imageUrl = profile.imageUrl,
                hasImageBytes = cachedImageBytes?.isNotEmpty() == true,
                contentType = cachedImageContentType,
                sha256 = cachedImageSha256 ?: profile.imageSha256,
                fetchedAt = cachedImageFetchedAt ?: profile.imageFetchedAt
            )
        }
    }

    fun saveVehicleProfile(profile: VehicleProfile, downloadedImage: DownloadedImage?): VehicleProfile {
        val savedProfile: VehicleProfile
        synchronized(lock) {
            if (downloadedImage != null) {
                cachedImageBytes = downloadedImage.bytes.copyOf()
                cachedImageContentType = downloadedImage.contentType
                cachedImageSha256 = downloadedImage.sha256
                cachedImageFetchedAt = profile.imageFetchedAt ?: Instant.now().toString()
                writeImageToDiskLocked(cachedImageBytes)
                savedProfile = profile.copy(
                    imageAvailable = cachedImageBytes?.isNotEmpty() == true,
                    imageSha256 = cachedImageSha256,
                    imageFetchedAt = cachedImageFetchedAt
                )
            } else if (profile.imageAvailable && cachedImageBytes?.isNotEmpty() == true) {
                savedProfile = profile.copy(
                    imageAvailable = true,
                    imageSha256 = profile.imageSha256 ?: cachedImageSha256,
                    imageFetchedAt = profile.imageFetchedAt ?: cachedImageFetchedAt
                )
            } else {
                cachedImageBytes = null
                cachedImageContentType = null
                cachedImageSha256 = null
                cachedImageFetchedAt = null
                writeImageToDiskLocked(null)
                savedProfile = profile.copy(imageAvailable = false)
            }
            cachedProfile = savedProfile
            saveToDiskLocked()
        }
        return savedProfile
    }

    fun getVehicleImage(vehicleId: String): DownloadedImage? = synchronized(lock) {
        val profile = cachedProfile ?: return@synchronized null
        if (profile.vehicleId != vehicleId.trim()) return@synchronized null
        val bytes = cachedImageBytes?.takeIf { it.isNotEmpty() } ?: return@synchronized null
        DownloadedImage(
            bytes = bytes.copyOf(),
            contentType = cachedImageContentType ?: "image/png",
            sha256 = cachedImageSha256 ?: profile.imageSha256.orEmpty()
        )
    }

    fun upsertNearbyStations(items: List<NearbyStation>, nowIso: String = Instant.now().toString()) {
        if (items.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (item in items) {
                val id = item.stationId.trim()
                if (id.isEmpty()) continue
                val existing = stations[id]
                val resolvedName = item.name?.trim()?.ifEmpty { null }
                    ?: existing?.stationName?.ifEmpty { null }
                    ?: id
                stations[id] = SwapStation(
                    stationId = id,
                    stationName = resolvedName,
                    stationAddress = existing?.stationAddress,
                    latitude = item.latitude.takeIf { isValidCoordinate(item.latitude, item.longitude) }
                        ?: existing?.latitude,
                    longitude = item.longitude.takeIf { isValidCoordinate(item.latitude, item.longitude) }
                        ?: existing?.longitude,
                    operatorId = existing?.operatorId,
                    operatorName = existing?.operatorName,
                    sourceOrderNo = existing?.sourceOrderNo,
                    firstSeenAt = existing?.firstSeenAt?.ifEmpty { null } ?: nowIso,
                    lastSeenAt = nowIso,
                    updatedAt = nowIso
                )
                changed = true
            }
            if (changed) {
                _cachedStationCount.value = stations.size
                saveToDiskLocked()
            }
        }
    }

    fun upsertSearchedStations(
        items: List<SwapStationSearchItem>,
        nowIso: String = Instant.now().toString()
    ) {
        if (items.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (item in items) {
                val id = item.stationId.trim()
                if (id.isEmpty()) continue
                val existing = stations[id]
                val coordsValid = item.latitude != null && item.longitude != null &&
                    isValidCoordinate(item.latitude, item.longitude)
                val resolvedName = item.name.trim().ifEmpty { null }
                    ?: existing?.stationName?.ifEmpty { null }
                    ?: id
                stations[id] = SwapStation(
                    stationId = id,
                    stationName = resolvedName,
                    stationAddress = item.address?.trim()?.ifEmpty { null } ?: existing?.stationAddress,
                    latitude = if (coordsValid) item.latitude else existing?.latitude,
                    longitude = if (coordsValid) item.longitude else existing?.longitude,
                    operatorId = existing?.operatorId,
                    operatorName = existing?.operatorName,
                    sourceOrderNo = existing?.sourceOrderNo,
                    firstSeenAt = existing?.firstSeenAt?.ifEmpty { null } ?: nowIso,
                    lastSeenAt = nowIso,
                    updatedAt = nowIso
                )
                changed = true
            }
            if (changed) {
                _cachedStationCount.value = stations.size
                saveToDiskLocked()
            }
        }
    }

    fun upsertLiveStation(
        bundle: StationLiveBundle,
        nowIso: String = Instant.now().toString(),
        markSelected: Boolean = true
    ) {
        val id = bundle.response.stationId.trim()
        if (id.isEmpty()) return
        synchronized(lock) {
            val existing = stations[id]
            val coordsValid = bundle.latitude != null && bundle.longitude != null &&
                isValidCoordinate(bundle.latitude, bundle.longitude)
            val resolvedName = bundle.response.stationName.trim().ifEmpty { null }
                ?: existing?.stationName?.ifEmpty { null }
                ?: id
            stations[id] = SwapStation(
                stationId = id,
                stationName = resolvedName,
                stationAddress = bundle.address?.trim()?.ifEmpty { null } ?: existing?.stationAddress,
                latitude = if (coordsValid) bundle.latitude else existing?.latitude,
                longitude = if (coordsValid) bundle.longitude else existing?.longitude,
                operatorId = existing?.operatorId,
                operatorName = existing?.operatorName,
                sourceOrderNo = existing?.sourceOrderNo,
                firstSeenAt = existing?.firstSeenAt?.ifEmpty { null } ?: nowIso,
                lastSeenAt = nowIso,
                updatedAt = nowIso
            )
            if (markSelected) {
                selectedStationId = id
            }
            _cachedStationCount.value = stations.size
            saveToDiskLocked()
        }
    }

    fun listStations(limit: Int, offset: Int, query: String?): List<SwapStation> {
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val trimmedQuery = query?.trim()?.lowercase()?.ifEmpty { null }
        synchronized(lock) {
            val filtered = stations.values.asSequence().filter { station ->
                if (trimmedQuery == null) {
                    true
                } else {
                    station.stationId.lowercase().contains(trimmedQuery) ||
                        station.stationName.lowercase().contains(trimmedQuery) ||
                        (station.stationAddress?.lowercase()?.contains(trimmedQuery) == true)
                }
            }.sortedWith(
                compareByDescending<SwapStation> { it.lastSeenAt }
                    .thenBy { it.stationId }
            ).toList()
            if (safeOffset >= filtered.size) return emptyList()
            return filtered.subList(safeOffset, (safeOffset + safeLimit).coerceAtMost(filtered.size))
        }
    }

    fun getStation(stationId: String): SwapStation? = synchronized(lock) {
        stations[stationId.trim()]
    }

    fun stationCount(): Int = synchronized(lock) { stations.size }

    fun nearestCachedStation(latitude: Double, longitude: Double): Pair<SwapStation, Double>? {
        if (!isValidCoordinate(latitude, longitude)) return null
        synchronized(lock) {
            return stations.values.mapNotNull { station ->
                val lat = station.latitude ?: return@mapNotNull null
                val lon = station.longitude ?: return@mapNotNull null
                if (!isValidCoordinate(lat, lon)) return@mapNotNull null
                val distKm = roundToDecimals(haversineKm(latitude, longitude, lat, lon), 1)
                station to distKm
            }.minByOrNull { it.second }
        }
    }

    fun mostRecentStation(): SwapStation? = synchronized(lock) {
        selectedStationId?.let { stations[it] }
            ?: stations.values.maxByOrNull { it.lastSeenAt }
    }

    fun recordTripsAndTracks(trips: List<VehicleTrip>, tracks: List<VehicleTripTrack>) {
        synchronized(lock) {
            for (trip in trips) {
                if (trip.id.isNotBlank()) {
                    cachedTrips[trip.id] = trip
                }
            }
            while (cachedTrips.size > 100) {
                val oldestKey = cachedTrips.keys.firstOrNull() ?: break
                cachedTrips.remove(oldestKey)
            }
            for (track in tracks) {
                if (track.journeyId.isNotBlank()) {
                    cachedTracks[track.journeyId] = track
                }
            }
            while (cachedTracks.size > 50) {
                val oldestKey = cachedTracks.keys.firstOrNull() ?: break
                cachedTracks.remove(oldestKey)
            }
        }
    }

    fun recordTripTrack(track: VehicleTripTrack) {
        if (track.journeyId.isBlank()) return
        synchronized(lock) {
            cachedTracks[track.journeyId] = track
            while (cachedTracks.size > 50) {
                val oldestKey = cachedTracks.keys.firstOrNull() ?: break
                cachedTracks.remove(oldestKey)
            }
        }
    }

    fun getTripTrack(journeyId: String): VehicleTripTrack? = synchronized(lock) {
        cachedTracks[journeyId.trim()]
    }

    fun computeTripEnergyCache(): TripEnergyCacheStateDto = synchronized(lock) {
        val sortedTrips = cachedTrips.values
            .filter { it.distanceKilometers.isFinite() && it.distanceKilometers > 0.0 }
            .sortedByDescending { it.endedAt }
        if (sortedTrips.isEmpty()) {
            return@synchronized TripEnergyCacheStateDto(
                status = "unavailable",
                stale = false,
                summary = null
            )
        }
        var totalDistance = 0.0
        var totalEnergy = 0.0
        var knownDistance = 0.0
        var includedCount = 0
        for (trip in sortedTrips) {
            val energy = trip.energyConsumedKwh?.takeIf { it.isFinite() && it >= 0.0 }
            totalDistance += trip.distanceKilometers
            if (energy != null) {
                totalEnergy += energy
                knownDistance += trip.distanceKilometers
            }
            includedCount++
            if (totalDistance >= 100.0) break
        }
        val consumptionRate = if (knownDistance > 0.0) {
            roundToDecimals((totalEnergy / knownDistance) * 100.0, 2)
        } else {
            null
        }
        val complete = knownDistance >= totalDistance && consumptionRate != null
        TripEnergyCacheStateDto(
            status = if (consumptionRate != null) "fresh" else "unavailable",
            stale = false,
            summary = TripEnergySummaryDto(
                actualDistanceKm = roundToDecimals(totalDistance, 1),
                consumptionKwhPer100km = consumptionRate,
                coverageComplete = complete,
                coverageStatus = if (complete) "complete" else "partial",
                includedTripCount = includedCount
            )
        )
    }

    fun recordLastPoll(summary: PollRunSummary) {
        synchronized(lock) {
            lastPollSummary = summary
            saveToDiskLocked()
        }
    }

    fun lastPoll(): PollRunSummary? = synchronized(lock) { lastPollSummary }

    private fun stateFile(): File? = stateDir?.let { File(it, STATE_FILE_NAME) }

    private fun imageFile(): File? = stateDir?.let { File(it, IMAGE_FILE_NAME) }

    private fun loadFromDisk() {
        val dir = stateDir ?: return
        val file = stateFile() ?: return
        synchronized(lock) {
            if (file.exists() && file.isFile) {
                runCatching {
                    val raw = file.readText(Charsets.UTF_8)
                    val parsed = LocalBackendJson.decodeFromString<PersistedLocalState>(raw)
                    stations.clear()
                    parsed.stations.forEach { station ->
                        if (station.stationId.isNotBlank()) {
                            stations[station.stationId] = station
                        }
                    }
                    selectedStationId = parsed.selectedStationId
                    lastPollSummary = parsed.lastPoll
                    cachedProfile = parsed.vehicleProfile
                    cachedImageContentType = parsed.vehicleImageContentType
                    cachedImageSha256 = parsed.vehicleImageSha256
                    cachedImageFetchedAt = parsed.vehicleImageFetchedAt
                }
            }
            val imgFile = imageFile()
            if (imgFile != null && imgFile.exists() && imgFile.isFile && imgFile.length() <= MAX_IMAGE_BYTES) {
                runCatching {
                    cachedImageBytes = imgFile.readBytes()
                }
            }
            _cachedStationCount.value = stations.size
        }
    }

    private fun saveToDiskLocked() {
        val dir = stateDir ?: return
        val target = stateFile() ?: return
        runCatching {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val payload = PersistedLocalState(
                stations = stations.values.toList(),
                selectedStationId = selectedStationId,
                lastPoll = lastPollSummary,
                vehicleProfile = cachedProfile,
                vehicleImageContentType = cachedImageContentType,
                vehicleImageSha256 = cachedImageSha256,
                vehicleImageFetchedAt = cachedImageFetchedAt
            )
            val json = LocalBackendJson.encodeToString(payload)
            val tmp = File(dir, "$STATE_FILE_NAME.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            runCatching {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            }.getOrElse {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        }
    }

    private fun writeImageToDiskLocked(bytes: ByteArray?) {
        val dir = stateDir ?: return
        val target = imageFile() ?: return
        runCatching {
            if (bytes == null || bytes.isEmpty()) {
                if (target.exists()) target.delete()
                return
            }
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val tmp = File(dir, "$IMAGE_FILE_NAME.tmp")
            tmp.writeBytes(bytes)
            runCatching {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            }.getOrElse {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        }
    }

    companion object {
        private const val STATE_FILE_NAME = "local_state.json"
        private const val IMAGE_FILE_NAME = "vehicle_image.bin"
        private const val MAX_IMAGE_BYTES = 4L * 1024L * 1024L
        private const val EARTH_RADIUS_KM = 6371.0088

        fun isValidCoordinate(latitude: Double, longitude: Double): Boolean =
            latitude.isFinite() &&
                longitude.isFinite() &&
                latitude in -90.0..90.0 &&
                longitude in -180.0..180.0

        fun haversineKm(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Double {
            val latDelta = Math.toRadians(toLat - fromLat)
            val lonDelta = Math.toRadians(toLon - fromLon)
            val fromRad = Math.toRadians(fromLat)
            val toRad = Math.toRadians(toLat)
            val a = sin(latDelta / 2.0).pow(2) +
                cos(fromRad) * cos(toRad) * sin(lonDelta / 2.0).pow(2)
            return 2.0 * EARTH_RADIUS_KM * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        }

        fun roundToDecimals(value: Double, decimals: Int): Double {
            val factor = 10.0.pow(decimals)
            return round(value * factor) / factor
        }
    }
}
