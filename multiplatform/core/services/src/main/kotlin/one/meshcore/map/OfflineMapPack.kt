package one.meshcore.map

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.prefs.PreferencesStore
import one.meshcore.runExceptionFallback
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class OfflineMapPack(
    val id: String,
    val name: String,
    val layer: OfflineMapLayer,
    val createdAtEpochSeconds: Long,
    val completed: Boolean = false,
    val progress: Double = 0.0,
    val sizeBytes: Long = 0L,

    val downloadSpeedBytesPerSec: Long? = null,

    val downloadActivity: OfflineDownloadActivity = OfflineDownloadActivity.ACTIVE,

    val paused: Boolean = false,

    val bounds: CoordinateBounds? = null,

    val maximumZoom: Int? = null,
)

enum class OfflineDownloadActivity { UNKNOWN, ACTIVE, INACTIVE }

fun OfflineMapPack.displayNameOrUnknown(unknownRegion: String): String = name.trim().ifEmpty { unknownRegion }

@Inject
@SingleIn(AppScope::class)
class OfflineMapPackRegistry {
    private val packs = MutableStateFlow<Map<String, OfflineMapPack>>(emptyMap())
    private val _sortedPacks = MutableStateFlow<List<OfflineMapPack>>(emptyList())
    private val deletionSnapshots = MutableStateFlow<Map<String, List<OfflineMapPack>>>(emptyMap())

    val sortedPacks: StateFlow<List<OfflineMapPack>> = _sortedPacks.asStateFlow()

    fun list(): List<OfflineMapPack> = packs.value.values.sortedByDescending { it.createdAtEpochSeconds }

    fun upsert(pack: OfflineMapPack) {
        packs.update { it + (pack.id to pack) }
        bump()
    }

    fun remove(id: String) {
        packs.update { it - id }
        bump()
    }

    fun get(id: String): OfflineMapPack? = packs.value[id]

    fun hasCompletedPack(layer: OfflineMapLayer, viewport: CoordinateBounds? = null): Boolean =
        packs.value.values.any { pack ->
            pack.layer == layer && pack.completed && (viewport == null || pack.bounds?.overlaps(viewport) == true)
        }

    fun clear() {
        packs.value = emptyMap()
        bump()
    }

    internal fun loadSnapshot(): Map<String, OfflineMapPack> = packs.value

    internal fun applyLoaded(loaded: List<OfflineMapPack>, beforeLoad: Map<String, OfflineMapPack>) {
        packs.update { current ->
            val merged = loaded.associateByTo(linkedMapOf(), OfflineMapPack::id)
            (beforeLoad.keys + current.keys).forEach { id ->
                val currentPack = current[id]
                if (currentPack != beforeLoad[id]) {
                    if (currentPack == null) merged.remove(id) else merged[id] = currentPack
                }
            }
            merged
        }
        bump()
    }

    internal fun beginDeletion(id: String) {
        val snapshot = list()
        deletionSnapshots.update { current ->
            if (current.containsKey(id)) current else current + (id to snapshot)
        }
        remove(id)
    }

    internal fun takeDeletionSnapshot(id: String): List<OfflineMapPack>? {
        var taken: List<OfflineMapPack>? = null
        deletionSnapshots.update { current ->
            taken = current[id]
            if (taken == null) current else current - id
        }
        return taken
    }

    private fun bump() {
        _sortedPacks.value = list()
    }

    companion object {
        fun newPackId(name: String, createdAtEpochSeconds: Long): String = "${name.trim()}_$createdAtEpochSeconds"
    }
}

fun offlinePackShowsPaused(pack: OfflineMapPack): Boolean {
    val nativeInactive = pack.downloadActivity == OfflineDownloadActivity.INACTIVE
    return !pack.completed && (pack.paused || nativeInactive)
}

fun offlinePackAfterForegroundResume(pack: OfflineMapPack): OfflineMapPack =
    pack.copy(paused = false, downloadActivity = OfflineDownloadActivity.ACTIVE)

fun resumeOfflinePackIfAllowed(
    pack: OfflineMapPack,
    onError: (String) -> Unit,
    onResume: (OfflineMapPack) -> Unit,
): Boolean {
    if (pack.layer == OfflineMapLayer.TOPO) return false
    val bounds = pack.bounds
    val limit = if (bounds == null) {
        null
    } else {
        offlineDownloadStartLimit(bounds, offlineOptionsForPack(pack))
    }
    if (limit != null) {
        onError(limit)
        return false
    }
    onResume(pack)
    return true
}

const val OFFLINE_MAP_PACKS_PREFS_KEY = "offlineMapPacksJson"

@Serializable
private data class OfflineMapPackWire(
    val id: String,
    val name: String,
    val layer: String? = null,
    val createdAtEpochSeconds: Long,
    val completed: Boolean = false,
    val progress: Double = 0.0,
    val sizeBytes: Long = 0L,
    val paused: Boolean = false,
    val maximumZoom: Int? = null,
    val swLatitude: Double? = null,
    val swLongitude: Double? = null,
    val neLatitude: Double? = null,
    val neLongitude: Double? = null,
)

private fun OfflineMapPackWire.bounds(): CoordinateBounds? {
    val sw = cornerOrNull(swLatitude, swLongitude)
    val ne = cornerOrNull(neLatitude, neLongitude)
    return if (sw == null || ne == null) null else CoordinateBounds(sw = sw, ne = ne)
}

private fun cornerOrNull(latitude: Double?, longitude: Double?): LatLng? =
    if (latitude == null || longitude == null) null else LatLng(latitude, longitude)

private val json = Json { ignoreUnknownKeys = true }

suspend fun OfflineMapPackRegistry.loadFromPrefs(prefs: PreferencesStore) {
    val beforeLoad = loadSnapshot()
    val raw = prefs.getString(OFFLINE_MAP_PACKS_PREFS_KEY) ?: return
    val wires = runCatching {
        json.decodeFromString(ListSerializer(OfflineMapPackWire.serializer()), raw)
    }.getOrNull() ?: return
    val loaded = wires.map { wire ->
        val layer = OfflineMapLayer.entries.firstOrNull { it.rawValue == wire.layer } ?: OfflineMapLayer.BASE
        OfflineMapPack(
            id = wire.id,
            name = wire.name,
            layer = layer,
            createdAtEpochSeconds = wire.createdAtEpochSeconds,
            completed = wire.completed,
            progress = wire.progress,
            sizeBytes = wire.sizeBytes,
            paused = wire.paused,
            bounds = wire.bounds(),
            maximumZoom = wire.maximumZoom ?: layer.historicalMaximumZoom(),
            downloadActivity = if (wire.completed || wire.paused) {
                OfflineDownloadActivity.INACTIVE
            } else {
                OfflineDownloadActivity.UNKNOWN
            },
        )
    }
    applyLoaded(loaded, beforeLoad)
}

suspend fun OfflineMapPackRegistry.saveToPrefs(prefs: PreferencesStore) {
    val wires =
        list().map { pack ->
            OfflineMapPackWire(
                id = pack.id,
                name = pack.name,
                layer = pack.layer.rawValue,
                createdAtEpochSeconds = pack.createdAtEpochSeconds,
                completed = pack.completed,
                progress = pack.progress,
                sizeBytes = pack.sizeBytes,
                paused = pack.paused,
                maximumZoom = pack.maximumZoom,
                swLatitude = pack.bounds?.sw?.latitude,
                swLongitude = pack.bounds?.sw?.longitude,
                neLatitude = pack.bounds?.ne?.latitude,
                neLongitude = pack.bounds?.ne?.longitude,
            )
        }
    try {
        prefs.putString(
            OFFLINE_MAP_PACKS_PREFS_KEY,
            json.encodeToString(ListSerializer(OfflineMapPackWire.serializer()), wires),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}

data class FailedOfflineDeletion(val suspendIds: List<String>, val resumeIds: List<String>)

fun beginOfflineMapPackDeletion(registry: OfflineMapPackRegistry, id: String) {
    registry.beginDeletion(id)
}

fun discardOfflineMapPackDeletion(registry: OfflineMapPackRegistry, id: String) {
    registry.takeDeletionSnapshot(id)
}

fun failedOfflineDeletion(packs: List<OfflineMapPack>, deletedId: String): FailedOfflineDeletion {
    val activeSiblingIds = packs
        .filter { pack -> pack.id != deletedId && pack.isInProgressDownload }
        .map { pack -> pack.id }
    val deletedWasDownloading = packs.any { pack -> pack.id == deletedId && pack.isInProgressDownload }
    val resumeIds = if (deletedWasDownloading) activeSiblingIds + deletedId else activeSiblingIds
    return FailedOfflineDeletion(suspendIds = activeSiblingIds, resumeIds = resumeIds)
}

fun applyFailedOfflineMapDeletion(
    registry: OfflineMapPackRegistry,
    downloader: OfflineMapTileDownloader,
    deletedId: String,
    onError: (String) -> Unit,
    onResumeUpdate: (OfflineMapPack) -> Unit = { updated -> registry.upsert(updated) },
) {
    val packs = registry.takeDeletionSnapshot(deletedId) ?: registry.list()
    val recovery = failedOfflineDeletion(packs, deletedId)
    recovery.suspendIds.forEach { id -> downloader.pauseDownload(id) }
    packs.filter { pack -> registry.get(pack.id) == null }.forEach { pack -> registry.upsert(pack) }
    recovery.resumeIds.forEach { id ->
        val pack = registry.get(id) ?: return@forEach
        downloader.resumeDownload(pack = pack, onUpdate = onResumeUpdate, onError = onError)
    }
}

private val OfflineMapPack.isInProgressDownload: Boolean
    get() = !completed && !paused

interface LocationService {
    val authorizationStatus: StateFlow<LocationAuthorizationStatus>
    val currentLocation: StateFlow<LatLng?>
    val currentAltitudeMeters: StateFlow<Double?>
    val isRequestingLocation: StateFlow<Boolean>

    fun refreshAuthorization() {}

    fun requestPermissionIfNeeded()

    fun requestLocation()

    suspend fun requestCurrentLocation(timeout: Duration = DEFAULT_LOCATION_TIMEOUT): LatLng
}

val LocationService.isAuthorized: Boolean
    get() = authorizationStatus.value.isAuthorized

val DEFAULT_LOCATION_TIMEOUT: Duration = 10.seconds

fun bestAvailableLocation(phoneLocation: LatLng?, nodeLocation: LatLng?): LatLng? = phoneLocation ?: nodeLocation

suspend fun locateTapCoordinate(known: LatLng?, locationService: LocationService?, freshFixOnly: Boolean): LatLng? {
    if (!freshFixOnly && known != null) return known
    val service = locationService ?: return if (freshFixOnly) null else known
    return runExceptionFallback({ if (freshFixOnly) null else known }) {
        service.requestCurrentLocation()
    }
}

enum class LocationAuthorizationStatus {
    NOT_DETERMINED,
    RESTRICTED,
    DENIED,
    AUTHORIZED_WHEN_IN_USE,
    AUTHORIZED_ALWAYS,
}

val LocationAuthorizationStatus.isAuthorized: Boolean
    get() = this == LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE ||
        this == LocationAuthorizationStatus.AUTHORIZED_ALWAYS

val LocationAuthorizationStatus.hasBeenRequested: Boolean
    get() = this != LocationAuthorizationStatus.NOT_DETERMINED

val LocationAuthorizationStatus.isDenied: Boolean
    get() = this == LocationAuthorizationStatus.DENIED || this == LocationAuthorizationStatus.RESTRICTED

fun shouldPromptForLocation(status: LocationAuthorizationStatus, hasPrompted: Boolean): Boolean =
    status == LocationAuthorizationStatus.NOT_DETERMINED && !hasPrompted

sealed class LocationServiceError : Exception() {
    data class NotAuthorized(val status: LocationAuthorizationStatus) : LocationServiceError()

    data object RequestInProgress : LocationServiceError()

    data object PermissionTimeout : LocationServiceError()

    data object LocationTimeout : LocationServiceError()

    data class RequestFailed(val reason: String) : LocationServiceError()
}

fun mapAddDiscoveredWriteService(service: ContactService?, isRadioConnected: Boolean): ContactService? =
    service.takeIf { isRadioConnected }

fun mapAddDiscoveredNodeError(error: Throwable, maxContacts: Int?, errorText: (Throwable) -> String): AddContactError =
    when (error) {
        is ContactServiceError.ContactTableFull -> AddContactError.NodeListFull(maxContacts)
        is ContactServiceError.NotConnected -> AddContactError.NotConnected
        else -> AddContactError.ServiceMessage(errorText(error))
    }

@Suppress("TooGenericExceptionCaught")
suspend fun runDiscoveredNodeAdd(
    maxContacts: () -> Int?,
    errorText: (Throwable) -> String,
    onError: (AddContactError) -> Unit,
    block: suspend () -> Unit,
) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onError(mapAddDiscoveredNodeError(error, maxContacts(), errorText))
    }
}

sealed interface MapLoadError {
    data object NotConnected : MapLoadError

    data class ServiceMessage(val message: String) : MapLoadError
}

fun mapContactLoadError(error: Throwable, errorText: (Throwable) -> String): MapLoadError = when (error) {
    is ContactServiceError.NotConnected -> MapLoadError.NotConnected
    else -> MapLoadError.ServiceMessage(errorText(error))
}
