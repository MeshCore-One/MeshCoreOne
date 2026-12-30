package one.meshcore.tools.livemap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.backup.ContactDto
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.BleScanController
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.ScannedDevice
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.ListInvalidationBus
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.model.ContactType
import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.notification.PlatformNotificationPoster
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.generationOrNull
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.rust.stores.RustRxLogStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.testing.testContactDto
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.RxLogStore
import one.meshcore.tools.livemap.ui.LiveMapScreenViewModel
import one.meshcore.tools.livemap.ui.insertArrivalIntoBuffer
import one.meshcore.transport.MeshLink
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveMapCoreTest {
    private val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
    private val radioLocation = LatLng(37.7749, -122.4194)

    @Test
    fun indexGivesContactPrecedenceAndTracksPrefixCollisions() {
        val sharedKey = keyWithPrefix(0xAA, 0xBB, 0xCC, 0x01)
        val collidingRepeaterKey = keyWithPrefix(0xAA, 0xBB, 0xCD, 0x02)
        val contact = repeaterContact(
            id = "C0000000-0000-0000-0000-000000000001",
            name = "ContactRelay",
            publicKey = sharedKey,
            coord = LatLng(37.78, -122.41),
        )
        val duplicateDiscovered = discoveredRepeater(
            id = "D0000000-0000-0000-0000-000000000001",
            name = "StaleDiscovered",
            publicKey = sharedKey,
            coord = LatLng(37.70, -122.40),
        )
        val secondDiscovered = discoveredRepeater(
            id = "D0000000-0000-0000-0000-000000000002",
            name = "RidgeRelay",
            publicKey = collidingRepeaterKey,
            coord = LatLng(37.80, -122.45),
        )

        val index = LiveMapNodeIndex.build(
            contacts = listOf(contact),
            discoveredNodes = listOf(duplicateDiscovered, secondDiscovered),
        )

        assertEquals("ContactRelay", index.node(sharedKey)?.name)
        assertEquals(2, index.repeaterPins.size)
        assertNotNull(index.repeaterPin("contact:${contact.id.value}"))
        assertNull(index.repeaterPin("discovered:${duplicateDiscovered.id.value}"))
        assertNotNull(index.repeaterPin("discovered:${secondDiscovered.id.value}"))

        val sharedPrefixMatch = index.repeaters(byteArrayOf(0xAA.toByte(), 0xBB.toByte()))
        assertFalse(sharedPrefixMatch.isUnique)
        assertEquals(2, sharedPrefixMatch.located.size)

        val uniqueThreeByteMatch = index.repeaters(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCD.toByte()))
        assertTrue(uniqueThreeByteMatch.isUnique)
        assertEquals("RidgeRelay", uniqueThreeByteMatch.located.single().name)
    }

    @Test
    fun routeResolverHandlesRemainingTraversedAndTraceFraming() {
        val originKey = keyWithPrefix(0x10, 0x11, 0x12)
        val hopOneKey = keyWithPrefix(0x21, 0x01, 0x02)
        val hopTwoKey = keyWithPrefix(0x22, 0x01, 0x02)
        val farHopKey = keyWithPrefix(0x33, 0x01, 0x02)

        val index = LiveMapNodeIndex.build(
            contacts = listOf(
                chatContact(
                    id = "C0000000-0000-0000-0000-000000000010",
                    name = "SenderNode",
                    publicKey = originKey,
                    coord = LatLng(37.75, -122.44),
                ),
                repeaterContact(
                    id = "C0000000-0000-0000-0000-000000000021",
                    name = "Hop1",
                    publicKey = hopOneKey,
                    coord = LatLng(37.76, -122.43),
                ),
                repeaterContact(
                    id = "C0000000-0000-0000-0000-000000000022",
                    name = "Hop2",
                    publicKey = hopTwoKey,
                    coord = LatLng(37.77, -122.42),
                ),
                repeaterContact(
                    id = "C0000000-0000-0000-0000-000000000033",
                    name = "ImplausibleHop",
                    publicKey = farHopKey,
                    coord = LatLng(45.0, -90.0),
                ),
            ),
            discoveredNodes = emptyList(),
        )

        val directRemaining = rxEntry(
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TEXT_MESSAGE,
            pathLen = PathEncoding.encodePathLen(hashSize = 1, hopCount = 1),
            pathNodes = byteArrayOf(0x21),
            packetPayload = byteArrayOf(0x99.toByte(), 0x10),
        )
        val remainingRoute = LiveMapRouteResolver.resolve(directRemaining, index, radioLocation)
        assertNull(remainingRoute.origin)
        assertTrue(remainingRoute.hops.isEmpty())
        assertTrue(remainingRoute.segments.isEmpty())
        assertEquals(radioLocation, remainingRoute.arrival)

        val floodAdvert = rxEntry(
            routeType = RouteType.FLOOD.raw,
            payloadType = RxLogPayloadType.ADVERT,
            pathLen = PathEncoding.encodePathLen(hashSize = 1, hopCount = 1),
            pathNodes = byteArrayOf(0x21),
            packetPayload = originKey,
        )
        val traversedRoute = LiveMapRouteResolver.resolve(floodAdvert, index, radioLocation)
        assertEquals("SenderNode", traversedRoute.origin?.name)
        assertEquals(listOf("Hop1"), traversedRoute.hops.map { it.name })
        assertEquals(
            listOf(LiveMapRoute.Segment.Kind.TRAVELLED, LiveMapRoute.Segment.Kind.HEARD),
            traversedRoute.segments.map { it.kind },
        )

        val tracePayload = ByteArray(9 + 2)
        tracePayload[8] = 0x00
        tracePayload[9] = 0x21
        tracePayload[10] = 0x22
        val traceEntry = rxEntry(
            routeType = RouteType.DIRECT.raw,
            payloadType = RxLogPayloadType.TRACE,
            pathLen = PathEncoding.encodePathLen(hashSize = 1, hopCount = 1),
            packetPayload = tracePayload,
        )
        val traceRoute = LiveMapRouteResolver.resolve(traceEntry, index, radioLocation)
        assertEquals(listOf(false, true), traceRoute.hops.map { it.isAhead })
        assertEquals(
            listOf(LiveMapRoute.Segment.Kind.HEARD, LiveMapRoute.Segment.Kind.AHEAD),
            traceRoute.segments.map { it.kind },
        )

        val implausibleAdvert = rxEntry(
            routeType = RouteType.FLOOD.raw,
            payloadType = RxLogPayloadType.ADVERT,
            pathLen = PathEncoding.encodePathLen(hashSize = 1, hopCount = 1),
            pathNodes = byteArrayOf(0x33),
            packetPayload = originKey,
        )
        val implausibleRoute = LiveMapRouteResolver.resolve(implausibleAdvert, index, radioLocation)
        assertEquals(LiveMapConfidence.IMPLAUSIBLE, implausibleRoute.hops.single().confidence)
        assertTrue(implausibleRoute.segments.all { it.isUncertain })

        val singleHopUnanchoredOutlier = rxEntry(
            routeType = RouteType.FLOOD.raw,
            payloadType = RxLogPayloadType.GROUP_TEXT,
            pathLen = PathEncoding.encodePathLen(hashSize = 1, hopCount = 1),
            pathNodes = byteArrayOf(0x33),
            packetPayload = ByteArray(0),
        )
        val singleHopRoute = LiveMapRouteResolver.resolve(singleHopUnanchoredOutlier, index, radioLocation)
        assertNull(singleHopRoute.origin)
        assertEquals(LiveMapConfidence.IMPLAUSIBLE, singleHopRoute.hops.single().confidence)
        assertTrue(singleHopRoute.segments.all { it.isUncertain })
    }

    @Test
    fun arrivalBufferBoundsCapacityEvictsOldestAndPreservesDescendingOrder() {
        val buffer = LiveMapArrivalBuffer(maxCapacity = 5)
        val timestamps = listOf(100L, 500L, 300L, 200L, 400L, 600L, 150L, 700L)
        val evicted = mutableListOf<Long>()

        timestamps.forEachIndexed { idx, ts ->
            val id = "E0000000-0000-0000-0000-${(idx + 1).toString().padStart(12, '0')}"
            buffer.insert(rxEntry(id = id, hash = "P$idx", timeMs = ts))?.let { evicted += it.receivedAtEpochMs }
        }

        assertEquals(5, buffer.size)
        assertEquals(3, evicted.size)
        assertEquals(listOf(700L, 600L, 500L, 400L, 300L), buffer.snapshot().map { it.receivedAtEpochMs })
    }

    @Test
    fun rejectedStaleArrivalDoesNotMutateBufferOrRouteCache() {
        val buffer = LiveMapArrivalBuffer(maxCapacity = 2)
        val routeCache = mutableMapOf<Uuid, LiveMapRoute>()
        val dummyRoute = LiveMapRoute(
            origin = null,
            hops = emptyList(),
            arrival = radioLocation,
            segments = emptyList(),
        )
        val newer = rxEntry(id = "E0000000-0000-0000-0000-000000000002", hash = "P2", timeMs = 300L)
        val older = rxEntry(id = "E0000000-0000-0000-0000-000000000001", hash = "P1", timeMs = 200L)
        val stale = rxEntry(id = "E0000000-0000-0000-0000-000000000003", hash = "P0", timeMs = 100L)
        val newest = rxEntry(id = "E0000000-0000-0000-0000-000000000004", hash = "P3", timeMs = 400L)

        assertTrue(insertArrivalIntoBuffer(older, buffer, routeCache, selectedPacketHash = null))
        routeCache[older.id] = dummyRoute
        assertTrue(insertArrivalIntoBuffer(newer, buffer, routeCache, selectedPacketHash = null))
        routeCache[newer.id] = dummyRoute

        assertFalse(insertArrivalIntoBuffer(stale, buffer, routeCache, selectedPacketHash = null))
        assertEquals(listOf(300L, 200L), buffer.snapshot().map { it.receivedAtEpochMs })
        assertFalse(stale.id in routeCache)
        assertTrue(older.id in routeCache)
        assertTrue(newer.id in routeCache)

        assertTrue(insertArrivalIntoBuffer(newest, buffer, routeCache, selectedPacketHash = null))
        assertFalse(older.id in routeCache)
        assertTrue(newer.id in routeCache)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun timelineCoalescerCollapses500PacketBurstIntoBoundedRebuilds() = runTest {
        val buffer = LiveMapArrivalBuffer(maxCapacity = 1000)
        var rebuilds = 0
        var lastSnapshotSize = 0
        val coalescer = LiveMapTimelineCoalescer(
            scope = this,
            windowMs = LiveMapTimelineCoalescer.DEFAULT_COALESCE_WINDOW_MS,
            onFlush = {
                rebuilds += 1
                val snap = buffer.snapshot()
                lastSnapshotSize = snap.size
                LiveMapTimelineModel.build(snap)
            },
        )

        repeat(500) { idx ->
            val id = "F0000000-0000-0000-0000-${(idx + 1).toString().padStart(12, '0')}"
            val ts = 1_000_000L + idx * 2L - if (idx % 7 == 0) 5L else 0L
            buffer.insert(rxEntry(id = id, hash = "H$idx", timeMs = ts))
            coalescer.schedule()
            advanceTimeBy(2L)
        }
        advanceUntilIdle()

        val times = buffer.snapshot().map { it.receivedAtEpochMs }
        assertEquals(500, times.size)
        assertEquals(500, lastSnapshotSize)
        assertTrue(times.zipWithNext().all { (newer, older) -> newer >= older })
        assertTrue(rebuilds in 5..15, "Expected coalesced rebuilds in 5..15, got $rebuilds")
    }

    @Test
    fun timelineGroupingClockAndCoordinateRoundtripAcrossGaps() {
        val t0 = 1_000_000L
        val t1 = t0 + 30_000L
        val t2 = t1 + LiveMapTimelineModel.RULER_GAP_COMPRESSION_MS + 60_000L

        val newestFirst = listOf(
            rxEntry(id = "E0000000-0000-0000-0000-000000000003", hash = "P2", timeMs = t2),
            rxEntry(id = "E0000000-0000-0000-0000-000000000002", hash = "P1", timeMs = t1),
            rxEntry(id = "E0000000-0000-0000-0000-000000000001", hash = "P1", timeMs = t0),
        )
        val grouped = LiveMapPacket.group(newestFirst)
        assertEquals(listOf("P2", "P1"), grouped.map { it.packetHash })
        assertEquals(listOf(t0, t1), grouped[1].arrivals.map { it.receivedAtEpochMs })

        val model = LiveMapTimelineModel.build(newestFirst)
        assertEquals(2, model.spans.size)
        assertEquals(1, model.gaps.size)
        assertEquals(t0, model.oldestTimeMs)
        assertEquals(t2, model.newestTimeMs)
        assertEquals(t1, model.timeMsAtX(model.xOf(t1)))
        assertEquals(t2, model.timeMsAtX(model.xOf(t2)))

        val clock = ReplayClock(anchorDataMs = t0, anchorWallMs = 10_000L, rate = 2.0)
        assertEquals(t0 + 2_000L, clock.timeMs(11_000L))
        assertEquals(11_500L, clock.wallMs(t0 + 3_000L))
        val doubled = clock.setRate(4.0, atWallMs = 11_000L)
        assertEquals(t0 + 2_000L, doubled.timeMs(11_000L))
        assertEquals(t0 + 6_000L, doubled.timeMs(12_000L))
        assertEquals(t1, doubled.seek(t1, atWallMs = 12_000L).timeMs(12_000L))
    }

    @Test
    fun soundPolicyEnforcesPriorityRateLimitAndSpatialPan() {
        val policy = LiveMapSoundPolicy()
        val arrivalCrossing = LiveMapAnimationScheduler.Crossing(
            timeMs = 1_000L,
            coordinate = LatLng(37.7749, -122.3194),
            origin = radioLocation,
            payloadType = RxLogPayloadType.GROUP_TEXT,
            kind = LiveMapAnimationScheduler.CrossingKind.Arrival,
            isFirstOfPacket = true,
        )
        val hopCrossings = List(10) { idx ->
            LiveMapAnimationScheduler.Crossing(
                timeMs = 1_000L + idx,
                coordinate = LatLng(37.7749, -122.5194),
                origin = radioLocation,
                payloadType = RxLogPayloadType.GROUP_TEXT,
                kind = LiveMapAnimationScheduler.CrossingKind.Hop(idx, LiveMapConfidence.EXACT),
                isFirstOfPacket = false,
            )
        }

        val throttled = policy.select(
            crossings = hopCrossings + arrivalCrossing,
            packetsInFlight = LiveMapSoundPolicy.MAX_SOUNDING_PACKETS + 1,
            atMs = 1_000L,
        )
        assertEquals(listOf(arrivalCrossing), throttled)

        val capped = policy.select(
            crossings = hopCrossings,
            packetsInFlight = 1,
            atMs = 1_100L,
        )
        assertEquals(LiveMapSoundPolicy.MAX_SOUNDS_PER_SECOND - 1, capped.size)
        assertTrue(policy.select(listOf(arrivalCrossing), packetsInFlight = 1, atMs = 1_200L).isEmpty())

        val afterWindow = policy.select(
            crossings = listOf(arrivalCrossing),
            packetsInFlight = 1,
            atMs = 1_200L + LiveMapSoundPolicy.RATE_WINDOW_MS,
        )
        assertEquals(listOf(arrivalCrossing), afterWindow)

        val eastOfOrigin = LatLng(37.7749, -122.30)
        assertEquals(0f, LiveMapSpatialAudio.pan(eastOfOrigin, origin = null, mapHeadingDegrees = 0.0))
        assertTrue(LiveMapSpatialAudio.pan(eastOfOrigin, origin = radioLocation, mapHeadingDegrees = 0.0) > 0f)
        assertTrue(LiveMapSpatialAudio.pan(eastOfOrigin, origin = radioLocation, mapHeadingDegrees = 180.0) < 0f)
    }

    @Test
    fun animationSchedulerTrailExpiresAtSixtySeconds() {
        val scheduler = LiveMapAnimationScheduler()
        val arrival = LatLng(37.78, -122.41)
        val route = LiveMapRoute(
            origin = LiveMapRoute.Origin(
                name = "Sender",
                coordinate = radioLocation,
                confidence = LiveMapConfidence.EXACT,
            ),
            hops = emptyList(),
            arrival = arrival,
            segments = listOf(
                LiveMapRoute.Segment(
                    kind = LiveMapRoute.Segment.Kind.TRAVELLED,
                    from = radioLocation,
                    to = arrival,
                    isUncertain = false,
                    fromHopIndex = null,
                    toHopIndex = null,
                ),
            ),
        )
        assertTrue(scheduler.schedule(route = route, packetHash = "P1", payloadType = 0, atMs = 1_000L))
        assertEquals(1, scheduler.trails(atMs = 31_000L).size)
        assertEquals(0.5, scheduler.trails(atMs = 31_000L).single().opacity(atMs = 31_000L))
        assertTrue(scheduler.trails(atMs = 61_000L).isEmpty())
    }

    private fun keyWithPrefix(vararg bytes: Int): ByteArray = ByteArray(32).apply {
        bytes.forEachIndexed { index, value -> this[index] = value.toByte() }
    }

    private fun chatContact(id: String, name: String, publicKey: ByteArray, coord: LatLng): ContactDto =
        contact(id, name, publicKey, ContactType.CHAT.raw, coord)

    private fun repeaterContact(id: String, name: String, publicKey: ByteArray, coord: LatLng): ContactDto =
        contact(id, name, publicKey, ContactType.REPEATER.raw, coord)

    private fun contact(id: String, name: String, publicKey: ByteArray, typeRaw: Int, coord: LatLng): ContactDto =
        testContactDto(
            id = Uuid.normalized(id),
            radioID = radioId,
            publicKey = publicKey,
            name = name,
            typeRawValue = typeRaw,
            lastAdvertTimestamp = 1_700_000_000L,
            latitude = coord.latitude,
            longitude = coord.longitude,
            lastModified = 1_700_000_000L,
        )

    private fun discoveredRepeater(
        id: String,
        name: String,
        publicKey: ByteArray,
        coord: LatLng,
    ): DiscoveredNodeRecord = DiscoveredNodeRecord(
        id = Uuid.normalized(id),
        radioID = radioId,
        publicKey = publicKey,
        name = name,
        typeRawValue = ContactType.REPEATER.raw,
        lastHeardEpochSeconds = 1_700_000_000L,
        lastAdvertTimestamp = 1_700_000_000L,
        latitude = coord.latitude,
        longitude = coord.longitude,
    )

    private fun rxEntry(
        id: String = "E0000000-0000-0000-0000-000000000099",
        hash: String = "HASH",
        timeMs: Long = 1_000_000L,
        routeType: Int,
        payloadType: Int,
        pathLen: Int,
        pathNodes: ByteArray = ByteArray(0),
        packetPayload: ByteArray = ByteArray(0),
    ): RxLogEntry = RxLogEntry(
        id = Uuid.normalized(id),
        radioID = radioId,
        receivedAtEpochMs = timeMs,
        snr = 8.0,
        rssi = -70,
        routeType = routeType,
        payloadType = payloadType,
        pathLength = pathLen,
        packetHash = hash,
        packetPayloadSize = packetPayload.size,
        pathNodes = pathNodes,
        packetPayload = packetPayload,
        summary = testSummary(payloadType, pathLen, packetPayload),
    )

    private fun testSummary(payloadType: Int, pathLen: Int, payload: ByteArray): one.meshcore.tools.RxLogPacketSummary {
        val decoded = one.meshcore.chat.pathdetail.PathEncoding.decodePathLen(pathLen)
        val sender = if (payloadType == RxLogPayloadType.TEXT_MESSAGE &&
            payload.size >= 2
        ) {
            byteArrayOf(payload[1])
        } else {
            null
        }
        val recipient = if (payloadType == RxLogPayloadType.TEXT_MESSAGE &&
            payload.size >= 2
        ) {
            byteArrayOf(payload[0])
        } else {
            null
        }
        val advert = if (payloadType == RxLogPayloadType.ADVERT && payload.size >= 32) payload.copyOf(32) else null
        val traceTargets = if (payloadType == RxLogPayloadType.TRACE && payload.size > 9) {
            val hashSize = 1 shl (payload[8].toInt() and 0x03)
            val bytes = payload.copyOfRange(9, payload.size)
            if (bytes.isNotEmpty() && bytes.size % hashSize == 0) {
                (0 until bytes.size / hashSize).map { i -> bytes.copyOfRange(i * hashSize, (i + 1) * hashSize) }
            } else {
                null
            }
        } else {
            null
        }
        return one.meshcore.tools.RxLogPacketSummary(
            pathHashSize = decoded?.hashSize ?: 1,
            hopCount = decoded?.hopCount ?: 0,
            senderPrefix = sender,
            recipientPrefix = recipient,
            advertPublicKey = advert,
            traceTargetHashes = traceTargets,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncSubscriptionAcquiresLeaseBeforeListAndDeduplicatesBufferedEntries() {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            runTest(mainDispatcher) {
                TestRustRuntime("mc1-livemap-order-").use { rt ->
                    val linkKey = ByteArray(32) { 0x55 }
                    val link = TestMeshLink(publicKey = linkKey, nodeName = "LiveMapNode")
                    val radioId = rt.connectLink(link)
                    val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
                    val rxLogStore = RustRxLogStore(
                        hostProvider = RustRuntimeHostProvider { rt.host },
                        scope = backgroundScope,
                        activeRadioId = MutableStateFlow<Uuid?>(radioId).asStateFlow(),
                    )
                    val services = RustHostServices(
                        host = rt.host,
                        runtime = HostServicesRuntime(
                            scope = backgroundScope,
                            nowEpochSeconds = { rt.host.nowUnixSecs().toDouble() },
                        ),
                    )
                    try {
                        services.activateSession(
                            ConnectedRadioIdentity(
                                radioId = radioId,
                                selfPublicKey = linkKey,
                                selfNodeName = "LiveMapNode",
                            ),
                        )
                        val activeSession = MutableActiveSessionProvider().apply {
                            mutableConnectionState.value = RadioConnectionState.Ready("LiveMapNode")
                            mutableServices.value = services
                            mutableActiveRadioId.value = radioId
                        }
                        val prefs = InMemoryPreferencesStore()
                        val hostProvider = RustRuntimeHostProvider { rt.host }
                        val activePartition = ActivePartitionTracker(
                            rustHostProvider = hostProvider,
                            scope = backgroundScope,
                            preferences = prefs,
                            liveRadioId = { radioId },
                            activeRadioIdFlow = activeSession.activeRadioId,
                        )

                        val listStarted = CompletableDeferred<Unit>()
                        val listGate = CompletableDeferred<List<RxLogEntry>>()
                        var streamingEnabledAtListStart = false
                        val gatedStore = object : RxLogStore {
                            override val snapshot: StateFlow<List<RxLogEntry>> =
                                MutableStateFlow<List<RxLogEntry>>(emptyList()).asStateFlow()

                            override suspend fun list(radioID: Uuid): List<RxLogEntry> {
                                streamingEnabledAtListStart = rt.host.isRxLogStreamingEnabled.value
                                listStarted.complete(Unit)
                                return listGate.await()
                            }

                            override suspend fun clear(radioID: Uuid) = Unit
                        }

                        val vm = LiveMapScreenViewModel(
                            activeSession = activeSession,
                            activePartition = activePartition,
                            contactStore = rt.contactStore,
                            rxLogStore = gatedStore,
                            discoveredNodeStore = rt.discoveredNodeStore,
                            meshNodeDirectoryStore = RustMeshNodeDirectoryStore(hostProvider),
                            runtimeChannels = AppRuntimeChannels(),
                            activeDeviceSettings = ActiveDeviceSettings(
                                scope = backgroundScope,
                                deviceStore = RustDeviceStore(hostProvider),
                                activeSession = activeSession,
                                preferences = prefs,
                            ),
                            platformPorts = StubHostTransportCapabilities,
                            preferences = prefs,
                            mapDisplayPreferences = MapDisplayPreferencesStore(prefs, backgroundScope),
                            listInvalidationBus = ListInvalidationBus(),
                        )

                        rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x10), rt.host.currentClock()) }
                        val seedEntry = awaitCondition {
                            rxLogStore.list(radioId).singleOrNull()
                        }

                        vm.activate()
                        pollUntil { listStarted.isCompleted }

                        assertTrue(streamingEnabledAtListStart, "streaming must be enabled before store.list runs")

                        rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x20), rt.host.currentClock()) }
                        val overlapEntry = awaitCondition {
                            rxLogStore.list(radioId).firstOrNull { it.id != seedEntry.id }
                        }

                        rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x25), rt.host.currentClock()) }
                        val liveOnlyDuringLoadEntry = awaitCondition {
                            rxLogStore.list(radioId).firstOrNull { it.id != seedEntry.id && it.id != overlapEntry.id }
                        }

                        listGate.complete(listOf(overlapEntry, seedEntry))
                        advanceTimeBy(LiveMapScreenViewModel.TIMELINE_COALESCE_WINDOW_MS)
                        runCurrent()

                        rt.host.runBlockingWrite { it.inboundFrame(gen, rxFrame(0x30), rt.host.currentClock()) }
                        val afterLoadEntry = awaitCondition {
                            rxLogStore.list(radioId).firstOrNull {
                                it.id != seedEntry.id &&
                                    it.id != overlapEntry.id &&
                                    it.id != liveOnlyDuringLoadEntry.id
                            }
                        }
                        pollUntil {
                            advanceTimeBy(LiveMapScreenViewModel.TIMELINE_COALESCE_WINDOW_MS)
                            vm.state.value.arrivals.any { it.id == afterLoadEntry.id }
                        }

                        val arrivals = vm.state.value.arrivals
                        val arrivalIds = arrivals.map { it.id }
                        assertEquals(
                            setOf(seedEntry.id, overlapEntry.id, liveOnlyDuringLoadEntry.id, afterLoadEntry.id),
                            arrivalIds.toSet(),
                        )
                        assertEquals(4, arrivals.size, "expected 0 dropped and 0 duplicated arrivals")

                        vm.deactivate()
                        runCurrent()
                        assertFalse(rt.host.isRxLogStreamingEnabled.value)
                    } finally {
                        services.close()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun rxFrame(tag: Byte): ByteArray =
        byteArrayOf(0x88.toByte(), 24, (-70).toByte(), 0x15, 0, 0x11, 0x22, 0x33, tag)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.pollUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            runCurrent()
            if (condition()) return
            if (System.nanoTime() >= deadline) error("Timed out after ${timeoutMs}ms waiting for condition")
            Thread.sleep(2L)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T : Any> TestScope.awaitCondition(timeoutMs: Long = 5_000L, probe: suspend () -> T?): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            runCurrent()
            probe()?.let { return it }
            if (System.nanoTime() >= deadline) error("Timed out after ${timeoutMs}ms waiting for value")
            Thread.sleep(2L)
        }
    }

    private fun rxEntry(id: String, hash: String, timeMs: Long): RxLogEntry = rxEntry(
        id = id,
        hash = hash,
        timeMs = timeMs,
        routeType = RouteType.FLOOD.raw,
        payloadType = RxLogPayloadType.GROUP_TEXT,
        pathLen = 0,
    )
}

private object StubHostTransportCapabilities : HostTransportCapabilities {
    override val locationService: LocationService? = null
    override val isOfflineFlow: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override val bleScanController: BleScanController = object : BleScanController {
        override val availability: StateFlow<BleAvailability> =
            MutableStateFlow(BleAvailability.READY).asStateFlow()
        override val devices: StateFlow<List<ScannedDevice>> = MutableStateFlow<List<ScannedDevice>>(emptyList())
        override fun startScan() = Unit
        override fun stopScan() = Unit
    }
    override val notificationPoster: PlatformNotificationPoster? = null
    override val companionDeviceRegistry: CompanionDeviceRegistry? = null
    override val isBillingEnabled: Boolean = false
    override val wakefulScheduler: WakefulScheduler = WakefulScheduler.CoroutineDelay
    override val wakeLockGuard: WakeLockGuard? = null

    override fun createBleLink(deviceId: String, reconnect: Boolean): MeshLink = error("unused")
    override fun isDarkAppearancePreferred(): Boolean = false
    override fun isNetworkOffline(): Boolean = false
    override fun isNotificationsAuthorized(): Boolean = false
    override fun logNotificationDiagnostic(message: String) = Unit
}
