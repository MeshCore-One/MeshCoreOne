package one.meshcore.tools.livemap.ui

import kotlinx.coroutines.flow.update
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.MapCameraFit
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.PinStyle
import one.meshcore.map.ui.MapOutlierNotice
import one.meshcore.model.Uuid
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.livemap.LiveMapIndexKey
import one.meshcore.tools.livemap.LiveMapMode
import one.meshcore.tools.livemap.LiveMapNodeIndex
import one.meshcore.tools.livemap.LiveMapReplaySpeed
import one.meshcore.tools.livemap.LiveMapRoute
import one.meshcore.tools.livemap.LiveMapRouteResolver
import one.meshcore.tools.livemap.LiveMapRouteSignature
import one.meshcore.tools.livemap.ReplayClock

private const val SELECTED_TRAIL_OPACITY = 0.35
private const val DIMMED_TRAIL_OPACITY = 0.10
private const val FIT_PADDING_MULTIPLIER = 1.5

suspend fun LiveMapScreenViewModel.rebuildIndex(radioId: Uuid?, contactsVersion: Int) {
    val key = LiveMapIndexKey(radioID = radioId, contactsVersion = contactsVersion)
    requestedIndexKey = key
    if (radioId == null) {
        installedIndexRadioId = null
        routeCache.clear()
        mutableState.update {
            it.copy(nodeIndex = LiveMapNodeIndex.EMPTY, indexVersion = it.indexVersion + 1)
        }
        return
    }
    val directory = meshNodeDirectoryStore().fetchMeshNodeDirectory(radioId)
    val contacts = contactStore().fetchContacts(radioId)
    val discovered = discoveredNodeStore().list(radioId)
    if (requestedIndexKey != key) return
    installedIndexRadioId = radioId
    val rebuilt = LiveMapNodeIndex.build(
        directory = directory,
        contacts = contacts,
        discoveredNodes = discovered,
    )
    routeCache.clear()
    mutableState.update {
        it.copy(nodeIndex = rebuilt, indexVersion = it.indexVersion + 1)
    }
    frameRepeatersIfNeeded()
}

fun LiveMapScreenViewModel.route(entry: RxLogEntry): LiveMapRoute {
    val state = mutableState.value
    val nextKey = routeCacheKey.updated(indexVersion = state.indexVersion, location = state.radioLocation)
    if (nextKey != routeCacheKey) {
        routeCacheKey = nextKey
        routeCache.clear()
    }
    return routeCache.getOrPut(entry.id) {
        LiveMapRouteResolver.resolve(entry, index = state.nodeIndex, radioLocation = nextKey.anchor)
    }
}

fun LiveMapScreenViewModel.selectedRoutes(): List<LiveMapRoute> {
    val seen = mutableSetOf<LiveMapRouteSignature>()
    val result = mutableListOf<LiveMapRoute>()
    for (entry in mutableState.value.selectedArrivals) {
        val resolved = route(entry)
        if (seen.add(resolved.signature)) {
            result += resolved
        }
    }
    return result
}

fun LiveMapScreenViewModel.displayRadioLocation(): LatLng? {
    val state = mutableState.value
    return routeCacheKey.updated(indexVersion = state.indexVersion, location = state.radioLocation).anchor
}

fun LiveMapScreenViewModel.mapPoints(): List<MapPoint> {
    val state = mutableState.value
    val selectedId = state.selectedRepeaterId
    val repeaters = state.nodeIndex.repeaterPins.map { pin ->
        MapPoint(
            id = pin.id,
            coordinate = pin.coordinate,
            pinStyle = if (pin.id == selectedId) PinStyle.REPEATER_DOT_SELECTED else PinStyle.REPEATER_DOT,
            label = null,
            isClusterable = false,
        )
    }
    val radioPoint = displayRadioLocation()?.let { coord ->
        MapPoint(
            id = "live-map-radio",
            coordinate = coord,
            pinStyle = PinStyle.RADIO_DOT,
            label = null,
            isClusterable = false,
        )
    }
    return if (radioPoint != null) repeaters + radioPoint else repeaters
}

fun LiveMapScreenViewModel.trailLines(colorForPayloadType: (Int) -> String): List<MapLine> {
    val state = mutableState.value
    val now = state.trailDisplayMs.takeIf { it > 0L } ?: nowMs()
    val highlightedHash = state.selectedPacketHash
    val hidden = state.hiddenPayloadTypes
    val trails = scheduler.trails(now)

    val dimmed = mutableListOf<MapLine>()
    val emphasized = mutableListOf<MapLine>()

    for ((trailIdx, trail) in trails.withIndex()) {
        if (trail.payloadType in hidden) continue
        val opacity = if (highlightedHash == null) {
            trail.opacity(now)
        } else if (trail.packetHash == highlightedHash) {
            SELECTED_TRAIL_OPACITY
        } else {
            DIMMED_TRAIL_OPACITY
        }
        val colorHex = colorForPayloadType(trail.payloadType)
        val bucket = if (highlightedHash != null && trail.packetHash == highlightedHash) emphasized else dimmed
        for ((segIdx, segment) in trail.route.segments.withIndex()) {
            bucket += MapLine(
                id = "${trail.packetHash}${LiveMapScreenViewModel.LINE_ID_SEPARATOR}$trailIdx#$segIdx",
                coordinates = listOf(segment.from, segment.to),
                style = if (segment.isDashed) LineStyle.LIVE_TRAIL_DASHED else LineStyle.LIVE_TRAIL_SOLID,
                opacity = opacity,
                pathIndex = bucket.size,
                colorHex = colorHex,
            )
        }
    }
    return dimmed + emphasized
}

fun LiveMapScreenViewModel.acceptUserCameraRegion() {
    isCameraUserMoved = true
    dismissOutlierNotice()
}

fun LiveMapScreenViewModel.setCameraRegion(region: MapCameraRegion) {
    mutableState.update {
        it.copy(
            cameraRegion = region,
            cameraRegionVersion = it.cameraRegionVersion + 1,
            outlierNotice = null,
        )
    }
}

fun LiveMapScreenViewModel.dismissOutlierNotice() {
    if (mutableState.value.outlierNotice == null) return
    mutableState.update { it.copy(outlierNotice = null) }
}

fun LiveMapScreenViewModel.showAllFromOutlierNotice() {
    val notice = mutableState.value.outlierNotice ?: return
    setCameraRegion(notice.fullRegion)
}

fun LiveMapScreenViewModel.reapplyCameraIfUntouched() {
    if (isCameraUserMoved) return
    val current = mutableState.value.cameraRegion ?: return
    setCameraRegion(current)
}

fun LiveMapScreenViewModel.frameRadioIfNeeded() {
    if (hasFramedRadio || hasFramedRepeaters || isCameraUserMoved) return
    val radio = deviceLocation() ?: return
    hasFramedRadio = true
    setCameraRegion(
        MapCameraRegion(
            center = radio,
            spanLatDeg = LiveMapScreenViewModel.RADIO_SPAN_DEG,
            spanLonDeg = LiveMapScreenViewModel.RADIO_SPAN_DEG,
        ),
    )
}

fun LiveMapScreenViewModel.frameRepeatersIfNeeded() {
    val pins = mutableState.value.nodeIndex.repeaterPins
    if (hasFramedRepeaters || isCameraUserMoved || pins.isEmpty()) return
    hasFramedRepeaters = true
    val coords = pins.map { it.coordinate } + listOfNotNull(deviceLocation())
    fitCoordinates(coords)
}

fun LiveMapScreenViewModel.frameSelection() {
    val coords = selectedRoutes().flatMap { it.coordinates }
    if (coords.isEmpty()) return
    fitCoordinates(coords)
}

fun LiveMapScreenViewModel.frameTraffic() {
    val hidden = mutableState.value.hiddenPayloadTypes
    val coords = buildList {
        for (entry in mutableState.value.arrivals) {
            if (entry.payloadType in hidden) continue
            addAll(route(entry).coordinates)
        }
        deviceLocation()?.let { add(it) }
    }
    if (coords.isEmpty()) return
    fitCoordinates(coords)
}

private fun LiveMapScreenViewModel.fitCoordinates(coordinates: List<LatLng>) {
    val anchorLocation = displayRadioLocation() ?: deviceLocation()
    val unique = MapCameraFit.deduplicated(coordinates, excluding = anchorLocation)
    val anchor = anchorLocation?.let { MapCameraFit.AnchorMode.Soft(it, includeInRegion = true) }
        ?: MapCameraFit.AnchorMode.None
    val fit = MapCameraFit.fit(
        coordinates = unique,
        anchor = anchor,
        paddingMultiplier = FIT_PADDING_MULTIPLIER,
    ) ?: return

    val inliers = fit.inlierCoordinates
    if (LiveMapRoute.coordinatesDistinctSpread(inliers)) {
        setCameraRegion(fit.region)
    } else {
        val spot = inliers.firstOrNull() ?: anchorLocation ?: return
        setCameraRegion(
            MapCameraRegion(
                center = spot,
                spanLatDeg = LiveMapScreenViewModel.RADIO_SPAN_DEG,
                spanLonDeg = LiveMapScreenViewModel.RADIO_SPAN_DEG,
            ),
        )
    }

    if (fit.hasExcludedOutliers && isWorkspaceActive) {
        mutableState.update { it.copy(outlierNotice = MapOutlierNotice.fromFit(fit)) }
    }
}

fun LiveMapScreenViewModel.replayRangeMs(): ClosedRange<Long>? {
    val arrivals = mutableState.value.arrivals
    val newest = arrivals.firstOrNull()?.receivedAtEpochMs ?: return null
    val oldest = arrivals.lastOrNull()?.receivedAtEpochMs ?: return null
    return oldest..newest
}

fun LiveMapScreenViewModel.enterReplay(atMs: Long? = null, returningTo: LiveMapMode = LiveMapMode.Live) {
    flushPending()
    val range = replayRangeMs() ?: return
    val target = (atMs ?: range.start).coerceIn(range.start, range.endInclusive)
    modeBeforeReplay = if (returningTo is LiveMapMode.Paused) LiveMapMode.Paused else LiveMapMode.Live
    replayFedThroughMs = null
    rateBeforeScrub = null
    rateBeforeDeactivation = null
    animationPass += 1
    val clock = ReplayClock(anchorDataMs = target, anchorWallMs = nowMs(), rate = 0.0)
    mutableState.update { it.copy(mode = LiveMapMode.Replay(clock)) }
}

fun LiveMapScreenViewModel.beginScrubFromLive() {
    if (mutableState.value.mode.isReplay) return
    val timeline = mutableState.value.timeline
    enterReplay(
        atMs = timeline.packetTimesMs.lastOrNull() ?: timeline.newestTimeMs,
        returningTo = mutableState.value.mode,
    )
}

fun LiveMapScreenViewModel.toggleReplayPlayback() {
    val replay = mutableState.value.mode as? LiveMapMode.Replay ?: return
    val range = replayRangeMs() ?: return
    val now = nowMs()
    val nextClock = if (replay.clock.isPlaying) {
        replay.clock.setRate(0.0, now)
    } else {
        var clock = replay.clock
        if (clock.timeMs(now) >= range.endInclusive) {
            clock = clock.seek(range.start, now)
            replayFedThroughMs = null
            animationPass += 1
        }
        clock.setRate(mutableState.value.replaySpeed.multiplier, now)
    }
    mutableState.update { it.copy(mode = LiveMapMode.Replay(nextClock)) }
}

fun LiveMapScreenViewModel.setReplaySpeed(speed: LiveMapReplaySpeed) {
    val current = mutableState.value
    val replay = current.mode as? LiveMapMode.Replay
    val nextMode = if (replay != null && replay.clock.isPlaying) {
        LiveMapMode.Replay(replay.clock.setRate(speed.multiplier, nowMs()))
    } else {
        current.mode
    }
    mutableState.update { it.copy(replaySpeed = speed, mode = nextMode) }
}

fun LiveMapScreenViewModel.suspendPlaybackForScrub() {
    val replay = mutableState.value.mode as? LiveMapMode.Replay ?: return
    if (!replay.clock.isPlaying) return
    rateBeforeScrub = replay.clock.rate
    mutableState.update { it.copy(mode = LiveMapMode.Replay(replay.clock.setRate(0.0, nowMs()))) }
}

fun LiveMapScreenViewModel.resumePlaybackAfterScrub() {
    val savedRate = rateBeforeScrub ?: return
    rateBeforeScrub = null
    val replay = mutableState.value.mode as? LiveMapMode.Replay ?: return
    replayFedThroughMs = null
    mutableState.update { it.copy(mode = LiveMapMode.Replay(replay.clock.setRate(savedRate, nowMs()))) }
}

fun LiveMapScreenViewModel.scrub(toMs: Long) {
    val replay = mutableState.value.mode as? LiveMapMode.Replay ?: return
    val range = replayRangeMs() ?: return
    val clamped = toMs.coerceIn(range.start, range.endInclusive)
    replayFedThroughMs = null
    animationPass += 1
    mutableState.update { it.copy(mode = LiveMapMode.Replay(replay.clock.seek(clamped, nowMs()))) }
}

fun LiveMapScreenViewModel.returnToLive() {
    modeBeforeReplay = LiveMapMode.Live
    clearReplayState(LiveMapMode.Live)
}

fun LiveMapScreenViewModel.returnFromReplay() {
    val target = if (modeBeforeReplay is LiveMapMode.Paused) LiveMapMode.Paused else LiveMapMode.Live
    modeBeforeReplay = LiveMapMode.Live
    clearReplayState(target)
}

private fun LiveMapScreenViewModel.clearReplayState(targetMode: LiveMapMode) {
    replayFedThroughMs = null
    rateBeforeScrub = null
    rateBeforeDeactivation = null
    val now = nowMs()
    lastTrailRefreshMs = now
    mutableState.update { it.copy(mode = targetMode, trailDisplayMs = now) }
}

fun LiveMapScreenViewModel.stepReplay(forward: Boolean) {
    val current = mutableState.value
    val packetTimes = current.timeline.packetTimesMs
    if (packetTimes.isEmpty()) return
    val replay = current.mode as? LiveMapMode.Replay
    if (replay == null) {
        if (!forward) {
            enterReplay(atMs = packetTimes.last(), returningTo = current.mode)
        }
        return
    }
    val playhead = replay.clock.timeMs(nowMs())
    val index = current.timeline.packetIndexAtOrBefore(playhead)
    val nextTime = if (forward) {
        val nextIdx = (index ?: -1) + 1
        if (nextIdx >= packetTimes.size) {
            returnFromReplay()
            return
        }
        packetTimes[nextIdx]
    } else {
        val prevIdx = ((index ?: 0) - 1).coerceAtLeast(0)
        packetTimes[prevIdx]
    }
    scrub(nextTime)
}

internal fun LiveMapScreenViewModel.feedReplay(atMs: Long) {
    val replay = mutableState.value.mode as? LiveMapMode.Replay ?: return
    if (!replay.clock.isPlaying) return
    val range = replayRangeMs() ?: return
    val currentDataTime = replay.clock.timeMs(atMs)
    val through = minOf(currentDataTime, range.endInclusive)
    val previousFed = replayFedThroughMs
    val from = previousFed ?: replay.clock.anchorDataMs

    val arrivalsOldestFirst: List<RxLogEntry> = mutableState.value.arrivals.asReversed()
    val pass = animationPass
    val rate = replay.clock.rate
    arrivalsOldestFirst.asSequence()
        .takeWhile { it.receivedAtEpochMs <= through }
        .filter { entry ->
            val ts = entry.receivedAtEpochMs
            if (previousFed == null) ts >= from else ts > previousFed
        }
        .forEach { entry ->
            val startWall = replay.clock.wallMs(entry.receivedAtEpochMs) ?: atMs
            animate(entry, atMs = startWall, speed = rate, pass = pass)
        }
    replayFedThroughMs = through

    if (currentDataTime >= range.endInclusive) {
        val stopped = replay.clock.setRate(0.0, atMs).seek(range.endInclusive, atMs)
        mutableState.update { it.copy(mode = LiveMapMode.Replay(stopped)) }
    }
}
