package one.meshcore.tools.livemap.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import androidx.annotation.RawRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.feature.tools.R
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.bestAvailableLocation
import one.meshcore.map.ui.MapOutlierNotice
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.livemap.LiveMapAnimationScheduler
import one.meshcore.tools.livemap.LiveMapArrivalBuffer
import one.meshcore.tools.livemap.LiveMapIndexKey
import one.meshcore.tools.livemap.LiveMapMode
import one.meshcore.tools.livemap.LiveMapNodeIndex
import one.meshcore.tools.livemap.LiveMapPacket
import one.meshcore.tools.livemap.LiveMapReplaySpeed
import one.meshcore.tools.livemap.LiveMapRoute
import one.meshcore.tools.livemap.LiveMapRouteCacheKey
import one.meshcore.tools.livemap.LiveMapSound
import one.meshcore.tools.livemap.LiveMapSoundPolicy
import one.meshcore.tools.livemap.LiveMapSpatialAudio
import one.meshcore.tools.livemap.LiveMapTimelineCoalescer
import one.meshcore.tools.livemap.LiveMapTimelineModel
import one.meshcore.tools.rxLogGroupCounts
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@Immutable
data class LiveMapUiState(
    val arrivals: List<RxLogEntry> = emptyList(),
    val pendingCount: Int = 0,
    val mode: LiveMapMode = LiveMapMode.Live,
    val replaySpeed: LiveMapReplaySpeed = LiveMapReplaySpeed.NORMAL,
    val hiddenPayloadTypes: Set<Int> = emptySet(),
    val selectedPacketHash: String? = null,
    val selectedArrivals: List<RxLogEntry> = emptyList(),
    val selectedRepeaterId: String? = null,
    val timeline: LiveMapTimelineModel = LiveMapTimelineModel.build(emptyList()),
    val nodeIndex: LiveMapNodeIndex = LiveMapNodeIndex.EMPTY,
    val indexVersion: Int = 0,
    val radioLocation: LatLng? = null,
    val trailDisplayMs: Long = 0L,
    val cameraRegion: MapCameraRegion? = null,
    val cameraRegionVersion: Int = 0,
    val outlierNotice: MapOutlierNotice? = null,
    val isConnected: Boolean = false,
) {
    val activeArrivals: List<RxLogEntry>
        get() = arrivals.filter { it.payloadType !in hiddenPayloadTypes }

    val latestPacket: LiveMapPacket?
        get() = timeline.packets.firstOrNull()

    val selectedRepeater: LiveMapNodeIndex.RepeaterPin?
        get() = selectedRepeaterId?.let { nodeIndex.repeaterPin(it) }

    fun packetCountWithin(windowMs: Long, atMs: Long): Int {
        val cutoff = atMs - windowMs
        return arrivals
            .asSequence()
            .takeWhile { it.receivedAtEpochMs >= cutoff }
            .filter { it.payloadType !in hiddenPayloadTypes }
            .mapTo(mutableSetOf()) { it.packetHash }
            .size
    }

    fun groupCounts(): Map<String, Int> = rxLogGroupCounts(arrivals)
}

@OptIn(ExperimentalTime::class)
@Suppress("LongParameterList", "TooManyFunctions")
@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Inject
class LiveMapScreenViewModel(
    private val activeSession: ActiveSessionProvider,
    private val activePartition: ActivePartitionTracker,
    private val contactStore: ContactStore,
    val rxLogStore: RxLogStore,
    private val discoveredNodeStore: DiscoveredNodeStore,
    private val meshNodeDirectoryStore: RustMeshNodeDirectoryStore,
    private val runtimeChannels: AppRuntimeChannels,
    private val activeDeviceSettings: ActiveDeviceSettings,
    private val platformPorts: HostTransportCapabilities,
    val preferences: PreferencesStore,
    val mapDisplayPreferences: MapDisplayPreferencesStore,
    listInvalidationBus: ListInvalidationBus,
) : ViewModel() {
    val isOffline: StateFlow<Boolean> = platformPorts.isOfflineFlow
    val contactListInvalidations: Flow<Unit> = listInvalidationBus.invalidations

    val scheduler = LiveMapAnimationScheduler()

    internal val mutableState = MutableStateFlow(LiveMapUiState())
    val state: StateFlow<LiveMapUiState> = mutableState.asStateFlow()

    var crossingHandler: (
        (
            crossings: List<LiveMapAnimationScheduler.Crossing>,
            packetsInFlight: Int,
            radioLocation: LatLng?,
        ) -> Unit
    )? = null

    internal val arrivalBuffer = LiveMapArrivalBuffer(MAX_ARRIVALS)
    internal val pendingArrivals = ArrayDeque<RxLogEntry>(MAX_ARRIVALS)
    private val timelineCoalescer by lazy {
        LiveMapTimelineCoalescer(
            scope = viewModelScope,
            windowMs = TIMELINE_COALESCE_WINDOW_MS,
            onFlush = { publishArrivalsSnapshot() },
        )
    }
    internal val routeCache = mutableMapOf<Uuid, LiveMapRoute>()
    internal var routeCacheKey = LiveMapRouteCacheKey(indexVersion = 0, anchor = null)
    internal var requestedIndexKey = LiveMapIndexKey(radioID = null, contactsVersion = -1)
    internal var installedIndexRadioId: Uuid? = null
    internal var animationPass = 0
    internal var isWorkspaceActive = false
    internal var lastTickMs: Long? = null
    internal var lastPruneMs: Long = Long.MIN_VALUE
    internal var lastTrailRefreshMs: Long = 0L

    internal var modeBeforeReplay: LiveMapMode = LiveMapMode.Live
    internal var rateBeforeScrub: Double? = null
    internal var rateBeforeDeactivation: Double? = null
    internal var replayFedThroughMs: Long? = null

    internal var isCameraUserMoved = false
    internal var hasFramedRadio = false
    internal var hasFramedRepeaters = false

    private var subscribedStream: SharedFlow<RxLogEntry>? = null
    private var subscribedRadioId: Uuid? = null
    private var subscriptionJob: Job? = null
    private var subscriptionGeneration = 0L
    private var driverJob: Job? = null

    fun radioId(): Uuid? = activePartition.currentRadioId()

    fun contactService(): ContactService? = activeSession.services?.contactService

    fun contactStore(): ContactStore = contactStore

    fun discoveredNodeStore(): DiscoveredNodeStore = discoveredNodeStore

    fun meshNodeDirectoryStore(): RustMeshNodeDirectoryStore = meshNodeDirectoryStore

    fun rxLogEvents(): SharedFlow<RxLogEntry>? = activeSession.services?.rxLogEvents

    fun deviceLocation(): LatLng? = bestAvailableLocation(
        phoneLocation = platformPorts.locationService?.currentLocation?.value,
        nodeLocation = activeDeviceSettings.location
            ?.takeIf { it.hasLocation }
            ?.let { LatLng(it.latitude, it.longitude) },
    )

    fun selfPublicKey(): ByteArray? = runtimeChannels.selfPublicKeyBytes.value

    fun isRadioConnected(): Boolean = activeSession.services != null

    fun maxContacts(): Int? = activeDeviceSettings.radio?.maxContacts

    fun activate() {
        isWorkspaceActive = true
        val mode = mutableState.value.mode
        val resumedRate = rateBeforeDeactivation
        if (mode is LiveMapMode.Replay && resumedRate != null) {
            rateBeforeDeactivation = null
            mutableState.update { it.copy(mode = LiveMapMode.Replay(mode.clock.setRate(resumedRate, nowMs()))) }
        }
        if (driverJob?.isActive != true) {
            driverJob = viewModelScope.launch { runCrossingDriver() }
        }
        syncSubscription()
    }

    fun deactivate() {
        isWorkspaceActive = false
        dismissOutlierNotice()
        val mode = mutableState.value.mode
        if (mode is LiveMapMode.Replay && mode.clock.isPlaying) {
            rateBeforeDeactivation = mode.clock.rate
            mutableState.update { it.copy(mode = LiveMapMode.Replay(mode.clock.setRate(0.0, nowMs()))) }
        }
        unsubscribe()
        timelineCoalescer.flushNow()
        driverJob?.cancel()
        driverJob = null
    }

    fun syncSubscription() {
        val store = rxLogStore
        val stream = rxLogEvents()
        val radioId = radioId()
        val connected = stream != null && radioId != null

        if (stream !== subscribedStream || radioId != subscribedRadioId) {
            resetForNewService(stream, radioId, connected)
        } else {
            mutableState.update { it.copy(isConnected = connected) }
        }
        val canSubscribe = isWorkspaceActive && stream != null && radioId != null
        if (!canSubscribe || subscriptionJob?.isActive == true) return

        val gen = ++subscriptionGeneration
        val radioLoc = deviceLocation()
        mutableState.update { it.copy(radioLocation = radioLoc) }
        frameRadioIfNeeded()

        subscriptionJob = viewModelScope.launch {
            val liveBuffer = Channel<RxLogEntry>(Channel.UNLIMITED)
            val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                stream.collect { entry ->
                    if (gen == subscriptionGeneration && entry.radioID == radioId) {
                        liveBuffer.trySend(entry)
                    }
                }
            }
            try {
                val loaded = store.list(radioId)
                if (gen != subscriptionGeneration) return@launch
                val buffered = ArrayList<RxLogEntry>()
                while (true) {
                    buffered.add(liveBuffer.tryReceive().getOrNull() ?: break)
                }
                val loadedIds = loaded.mapTo(HashSet(loaded.size)) { it.id }
                installLoaded(loaded)
                for (entry in buffered) {
                    if (gen == subscriptionGeneration && loadedIds.add(entry.id)) {
                        receive(entry)
                    }
                }
                for (entry in liveBuffer) {
                    if (gen == subscriptionGeneration && entry.radioID == radioId) {
                        receive(entry)
                    }
                }
            } finally {
                collectorJob.cancel()
                liveBuffer.cancel()
            }
        }
    }

    fun unsubscribe() {
        subscriptionGeneration += 1L
        subscriptionJob?.cancel()
        subscriptionJob = null
    }

    private fun resetForNewService(stream: SharedFlow<RxLogEntry>?, radioId: Uuid?, connected: Boolean) {
        unsubscribe()
        timelineCoalescer.cancel()
        subscribedStream = stream
        subscribedRadioId = radioId
        arrivalBuffer.clear()
        pendingArrivals.clear()
        routeCache.clear()
        scheduler.clear()
        modeBeforeReplay = LiveMapMode.Live
        rateBeforeScrub = null
        rateBeforeDeactivation = null
        replayFedThroughMs = null
        lastTickMs = null
        lastTrailRefreshMs = 0L
        hasFramedRadio = false
        hasFramedRepeaters = false
        isCameraUserMoved = false

        val dropIndex = installedIndexRadioId != radioId
        if (dropIndex) installedIndexRadioId = radioId

        mutableState.update { current ->
            current.copy(
                arrivals = emptyList(),
                pendingCount = 0,
                mode = LiveMapMode.Live,
                selectedPacketHash = null,
                selectedArrivals = emptyList(),
                selectedRepeaterId = null,
                timeline = LiveMapTimelineModel.build(emptyList(), current.hiddenPayloadTypes),
                nodeIndex = if (dropIndex) LiveMapNodeIndex.EMPTY else current.nodeIndex,
                indexVersion = if (dropIndex) current.indexVersion + 1 else current.indexVersion,
                radioLocation = deviceLocation(),
                trailDisplayMs = nowMs(),
                outlierNotice = null,
                isConnected = connected,
            )
        }
    }

    internal fun installLoaded(loaded: List<RxLogEntry>) {
        timelineCoalescer.cancel()
        val existingArrivals = arrivalBuffer.snapshot()
        val existingIds = buildSet(existingArrivals.size + pendingArrivals.size) {
            existingArrivals.forEach { add(it.id) }
            pendingArrivals.forEach { add(it.id) }
        }
        arrivalBuffer.replaceAll(existingArrivals + loaded.filter { it.id !in existingIds })
        publishArrivalsSnapshot()
    }

    internal fun receive(entry: RxLogEntry) {
        val now = nowMs()
        mutableState.update { it.copy(radioLocation = deviceLocation()) }
        if (mutableState.value.mode is LiveMapMode.Paused) {
            pendingArrivals.addLast(entry)
            while (pendingArrivals.size > MAX_ARRIVALS) {
                pendingArrivals.removeFirst()
            }
            mutableState.update { it.copy(pendingCount = pendingArrivals.size) }
            return
        }

        val current = mutableState.value
        val accepted = insertArrivalIntoBuffer(
            entry = entry,
            arrivalBuffer = arrivalBuffer,
            routeCache = routeCache,
            selectedPacketHash = current.selectedPacketHash,
        )
        if (!accepted) return
        timelineCoalescer.schedule()
        if (current.mode is LiveMapMode.Live && isWorkspaceActive) {
            animate(entry, atMs = now, speed = 1.0, pass = 0)
        }
    }

    private fun publishArrivalsSnapshot() {
        val snapshot = arrivalBuffer.snapshot()
        mutableState.update { current ->
            val selected = current.selectedPacketHash?.let { hash ->
                snapshot.filter { it.packetHash == hash }.asReversed()
            }.orEmpty()
            current.copy(
                arrivals = snapshot,
                selectedArrivals = selected,
                timeline = LiveMapTimelineModel.build(snapshot, current.hiddenPayloadTypes),
            )
        }
    }

    fun togglePause() {
        when (mutableState.value.mode) {
            is LiveMapMode.Live -> {
                timelineCoalescer.flushNow()
                mutableState.update { it.copy(mode = LiveMapMode.Paused) }
            }
            is LiveMapMode.Paused -> {
                flushPending()
                mutableState.update { it.copy(mode = LiveMapMode.Live, pendingCount = 0) }
            }
            is LiveMapMode.Replay -> Unit
        }
    }

    internal fun flushPending() {
        timelineCoalescer.flushNow()
        if (pendingArrivals.isEmpty()) return
        val current = mutableState.value
        for (entry in pendingArrivals) {
            insertArrivalIntoBuffer(
                entry = entry,
                arrivalBuffer = arrivalBuffer,
                routeCache = routeCache,
                selectedPacketHash = current.selectedPacketHash,
            )
        }
        pendingArrivals.clear()
        val merged = arrivalBuffer.snapshot()
        val selected = current.selectedPacketHash?.let { hash ->
            merged.filter { it.packetHash == hash }.asReversed()
        }.orEmpty()
        mutableState.update {
            it.copy(
                arrivals = merged,
                pendingCount = 0,
                selectedArrivals = selected,
                timeline = LiveMapTimelineModel.build(merged, current.hiddenPayloadTypes),
            )
        }
    }

    fun togglePayloadType(payloadType: Int) {
        timelineCoalescer.flushNow()
        val current = mutableState.value
        val next = current.hiddenPayloadTypes.toMutableSet()
        if (!next.add(payloadType)) next.remove(payloadType)
        mutableState.update {
            it.copy(
                hiddenPayloadTypes = next,
                outlierNotice = null,
                timeline = LiveMapTimelineModel.build(current.arrivals, next),
            )
        }
    }

    fun selectPacket(packetHash: String?) {
        timelineCoalescer.flushNow()
        val current = mutableState.value
        if (current.selectedPacketHash == packetHash) return
        val arrivals = if (packetHash != null) {
            current.arrivals.filter { it.packetHash == packetHash }.asReversed()
        } else {
            emptyList()
        }
        mutableState.update {
            it.copy(
                selectedPacketHash = packetHash,
                selectedArrivals = arrivals,
            )
        }
        if (packetHash != null) {
            highlightSelection()
        }
    }

    fun selectLineId(lineId: String) {
        val hash = lineId.substringBefore(LINE_ID_SEPARATOR)
        if (hash.isNotEmpty()) selectPacket(hash)
    }

    fun selectRepeater(id: String?) {
        mutableState.update { it.copy(selectedRepeaterId = id) }
    }

    internal fun highlightSelection() {
        val arrivals = mutableState.value.selectedArrivals
        if (!isWorkspaceActive || arrivals.isEmpty()) return
        val now = nowMs()
        animationPass += 1
        val pass = animationPass
        for (entry in arrivals) {
            animate(entry, atMs = now, speed = 1.0, pass = pass)
        }
    }

    internal fun animate(entry: RxLogEntry, atMs: Long, speed: Double, pass: Int) {
        if (entry.payloadType in mutableState.value.hiddenPayloadTypes) return
        val resolvedRoute = route(entry)
        scheduler.schedule(
            route = resolvedRoute,
            packetHash = entry.packetHash,
            payloadType = entry.payloadType,
            atMs = atMs,
            speed = speed,
            replay = pass,
        )
        lastTrailRefreshMs = atMs
        mutableState.update { it.copy(trailDisplayMs = atMs) }
    }

    private suspend fun runCrossingDriver() {
        while (viewModelScope.isActive) {
            val now = nowMs()
            tick(now)
            val mode = mutableState.value.mode
            val busy = scheduler.animations.isNotEmpty() || mode.replayClock?.isPlaying == true
            delay(if (busy) DRIVER_INTERVAL_MS else IDLE_DRIVER_INTERVAL_MS)
        }
    }

    fun tick(atMs: Long) {
        feedReplay(atMs)
        val previous = lastTickMs
        lastTickMs = atMs
        if (previous != null) {
            val window = atMs - previous
            if (window in 1..MAX_CROSSING_WINDOW_MS) {
                val crossings = scheduler.crossings(afterMs = previous, throughMs = atMs)
                if (crossings.isNotEmpty()) {
                    crossingHandler?.invoke(crossings, packetsInFlightCount(atMs), mutableState.value.radioLocation)
                }
            }
        }
        if (atMs - lastPruneMs >= PRUNE_INTERVAL_MS && scheduler.needsPrune(atMs)) {
            scheduler.prune(atMs)
            lastPruneMs = atMs
            lastTrailRefreshMs = atMs
            mutableState.update { it.copy(trailDisplayMs = atMs) }
        } else if (mutableState.value.mode !is LiveMapMode.Paused &&
            scheduler.hasTrails &&
            atMs - lastTrailRefreshMs >= TRAIL_REFRESH_INTERVAL_MS
        ) {
            lastTrailRefreshMs = atMs
            mutableState.update { it.copy(trailDisplayMs = atMs) }
        }
    }

    internal fun packetsInFlightCount(atMs: Long): Int =
        scheduler.activeAnimations(atMs).mapTo(mutableSetOf()) { it.packetHash }.size

    internal fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    internal fun refreshRadioLocation() {
        mutableState.update { it.copy(radioLocation = deviceLocation()) }
    }

    override fun onCleared() {
        deactivate()
        crossingHandler = null
        super.onCleared()
    }

    companion object {
        const val MAX_ARRIVALS = LiveMapArrivalBuffer.DEFAULT_MAX_CAPACITY
        const val TIMELINE_COALESCE_WINDOW_MS = LiveMapTimelineCoalescer.DEFAULT_COALESCE_WINDOW_MS
        const val STATUS_WINDOW_MS = 300_000L
        const val DRIVER_INTERVAL_MS = 33L
        const val IDLE_DRIVER_INTERVAL_MS = 250L
        const val PRUNE_INTERVAL_MS = 1_000L
        const val TRAIL_REFRESH_INTERVAL_MS = 2_000L
        const val MAX_CROSSING_WINDOW_MS = 1_000L
        const val RADIO_SPAN_DEG = 0.2
        const val LINE_ID_SEPARATOR = "#"
    }
}

internal fun insertArrivalIntoBuffer(
    entry: RxLogEntry,
    arrivalBuffer: LiveMapArrivalBuffer,
    routeCache: MutableMap<Uuid, LiveMapRoute>,
    selectedPacketHash: String?,
): Boolean {
    val evicted = arrivalBuffer.insert(entry)
    if (evicted === entry) return false
    if (evicted != null && evicted.packetHash != selectedPacketHash) {
        routeCache.remove(evicted.id)
    }
    return true
}

internal class LiveMapSoundEngine(context: Context) {
    private val appContext = context.applicationContext
    private val policy = LiveMapSoundPolicy()
    private val soundIds = mutableMapOf<LiveMapSound, Int>()
    private var pool: SoundPool? = null
    private var isActive = true

    var isEnabled: Boolean = false
        private set

    fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        policy.reset()
        if (enabled && isActive) {
            ensureLoaded()
        }
    }

    fun setActive(active: Boolean) {
        isActive = active
        if (!active) {
            pool?.autoPause()
            policy.reset()
        } else {
            if (isEnabled) ensureLoaded()
            pool?.autoResume()
        }
    }

    fun play(
        crossings: List<LiveMapAnimationScheduler.Crossing>,
        packetsInFlight: Int,
        radioLocation: LatLng?,
        mapHeadingDegrees: Double,
        nowMs: Long,
    ) {
        if (!isEnabled || !isActive || crossings.isEmpty()) return
        val soundPool = ensureLoaded()
        val chosen = policy.select(crossings, packetsInFlight, nowMs)
        if (chosen.isEmpty()) return
        for (crossing in chosen) {
            val sound = LiveMapSound.forCrossing(crossing)
            val soundId = soundIds[sound] ?: continue
            val pan = LiveMapSpatialAudio.pan(
                target = crossing.coordinate,
                origin = radioLocation,
                mapHeadingDegrees = mapHeadingDegrees,
            )
            val left = (1f - pan.coerceAtLeast(0f)).coerceIn(0f, 1f)
            val right = (1f + pan.coerceAtMost(0f)).coerceIn(0f, 1f)
            soundPool.play(soundId, left, right, PLAY_PRIORITY, LOOP_NONE, PLAYBACK_RATE)
        }
    }

    fun release() {
        soundIds.clear()
        pool?.release()
        pool = null
    }

    private fun ensureLoaded(): SoundPool {
        pool?.let { return it }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val created = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(attributes)
            .build()
        for (sound in LiveMapSound.entries) {
            soundIds[sound] = created.load(appContext, rawResourceFor(sound), LOAD_PRIORITY)
        }
        pool = created
        return created
    }

    companion object {
        private const val MAX_STREAMS = 8
        private const val LOAD_PRIORITY = 1
        private const val PLAY_PRIORITY = 1
        private const val LOOP_NONE = 0
        private const val PLAYBACK_RATE = 1f

        @RawRes
        private fun rawResourceFor(sound: LiveMapSound): Int = when (sound) {
            LiveMapSound.HOP -> R.raw.live_map_hop
            LiveMapSound.HOP_UNCERTAIN -> R.raw.live_map_hop_uncertain
            LiveMapSound.ARRIVAL_ADVERT -> R.raw.live_map_arrival_advert
            LiveMapSound.ARRIVAL_GROUP_TEXT -> R.raw.live_map_arrival_group_text
            LiveMapSound.ARRIVAL_DIRECT_MESSAGE -> R.raw.live_map_arrival_direct_message
            LiveMapSound.ARRIVAL_TRACE -> R.raw.live_map_arrival_trace
            LiveMapSound.ARRIVAL_ACK -> R.raw.live_map_arrival_ack
            LiveMapSound.ARRIVAL_REQUEST -> R.raw.live_map_arrival_request
            LiveMapSound.ARRIVAL_RESPONSE -> R.raw.live_map_arrival_response
            LiveMapSound.ARRIVAL_GROUP_DATA -> R.raw.live_map_arrival_group_data
            LiveMapSound.ARRIVAL_ANON_REQUEST -> R.raw.live_map_arrival_anon_request
            LiveMapSound.ARRIVAL_PATH -> R.raw.live_map_arrival_path
            LiveMapSound.ARRIVAL_MULTIPART -> R.raw.live_map_arrival_multipart
            LiveMapSound.ARRIVAL_CONTROL -> R.raw.live_map_arrival_control
            LiveMapSound.ARRIVAL_RAW_CUSTOM -> R.raw.live_map_arrival_raw_custom
            LiveMapSound.ARRIVAL_UNKNOWN -> R.raw.live_map_arrival_unknown
        }
    }
}
